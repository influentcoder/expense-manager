package com.influentcoder.expenses.data

import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A transaction to save, with its payee by name: null leaves the transaction's payee as it is, empty means none.
 * [offsets] are the expenses a reimbursement is for, and [splits] the parts of an expense; null leaves them as they are.
 */
class Draft(val txn: Txn, val payee: String? = null, val offsets: List<Offset>? = null, val splits: List<Split>? = null)

/** The one place that reads and writes the ledger, shared by the UI and the AI tools. */
class Repo(private val dao: ExpenseDao, val prefs: Prefs, scope: CoroutineScope) {
    private val fresh: Flow<Book> = flow {
        dao.seed(Seed.accounts(prefs.home.value), Seed.categories)
        class Others(val payees: List<PayeeInfo>, val people: List<Person>, val cards: List<Card>, val rules: List<Rule>, val trips: List<Trip>)
        val others = combine(dao.payees(), dao.people(), dao.cards(), dao.rules(), dao.trips(), ::Others)
        emitAll(
            combine(prefs.home, dao.accounts(), dao.categories(), dao.rates(), others) { home, accounts, categories, rates, o ->
                Book(home, accounts, categories, rates, o.payees, o.people, o.cards, o.rules, o.trips)
            },
        )
    }.flowOn(Dispatchers.Default)

    /** Held from reading the book to writing, so that two writers can't both create the same payee or account. */
    private val writing = Mutex()

    /** Runs [block] while nothing else can write, for copying or replacing the whole ledger. */
    suspend fun <T> exclusively(block: suspend () -> T): T = writing.withLock { block() }

    /** Null until the first load. Kept hot for the life of the process, so screens open with data. */
    val book = fresh.stateIn(scope, SharingStarted.Eagerly, null)

    /** Reads through to the database: unlike [book], sure to include a write that just finished. */
    suspend fun currentBook(): Book = fresh.first()

    fun between(from: LocalDate, to: LocalDate): Flow<List<Txn>> = dao.between(from, to)
    fun frequentCategories(): Flow<List<Long>> = dao.frequentCategories(LocalDate.now().minusDays(60), 6)
    suspend fun txns(ids: List<Long>): List<Txn> = dao.txns(ids)

    /** Inserts or updates all or nothing, creating payees that don't exist yet. Returns the ids in order. */
    suspend fun save(drafts: List<Draft>): List<Long> = writing.withLock {
        val c = prepare(drafts, currentBook())
        dao.save(c.txns, c.newPayees, c.offsets, c.splits).ids
    }

    private class Changes(val txns: List<Txn>, val newPayees: List<String?>, val offsets: List<List<Offset>?>, val splits: List<List<Split>?>)

    /** Checks the drafts, together with what they are linked to. */
    private suspend fun prepare(drafts: List<Draft>, book: Book): Changes {
        val (resolved, newPayees) = resolve(drafts, book)
        checkRefs(resolved, book)
        val fees = if (resolved.any { it.fee != null && it.categoryId == null }) resolved.lastOrNull { it.fee != null && it.categoryId != null }?.categoryId ?: dao.feeCategory() else null
        val (txns, splits) = split(drafts, resolved.map { if (it.fee != null && it.categoryId == null) it.copy(categoryId = fees) else it }, book).unzip()
        val given = drafts.map { it.offsets }
        val stored = dao.offsets().first()
        if (stored.isEmpty() && given.all { it.isNullOrEmpty() }) return Changes(txns, newPayees, given, splits)

        val keys = txns.mapIndexed { i, t -> if (t.id != 0L) t.id else -1L - i } // New ones have no id yet.
        val relinked = keys.filterIndexedTo(HashSet()) { i, _ -> given[i] != null }
        val after = stored.filter { it.reimbursementId !in relinked } + given.flatMapIndexed { i, list -> list.orEmpty().map { it.copy(reimbursementId = keys[i]) } }
        val touched = keys.toSet() + given.flatMap { list -> list.orEmpty().map { it.expenseId } }
        val relevant = after.filter { it.reimbursementId in touched || it.expenseId in touched }
        val old = find(relevant.flatMap { listOf(it.reimbursementId, it.expenseId) } + keys)
        val new = old + keys.zip(txns)
        relevant.filter { it.reimbursementId !in relinked }.flatMap { listOf(it.reimbursementId, it.expenseId) }.forEach { id ->
            require(book.account(old[id]?.accountId)?.currency == book.account(new[id]?.accountId)?.currency) {
                "Transaction $id is linked to a reimbursement; unlink it before moving it to an account in another currency"
            }
        }
        check(relevant, new, book)
        val categorised = txns.mapIndexed { i, t ->
            if (t.kind == Kind.REIMBURSEMENT && t.categoryId == null) t.copy(categoryId = given[i]?.firstOrNull()?.let { new[it.expenseId]?.categoryId }, autoCategory = true) else t
        }
        return Changes(categorised, newPayees, given, splits)
    }

    /**
     * Checks the parts that were given. Those that are stored are kept in line with their transaction: they still add up
     * when the amount changes, and follow it to another person if they were all for the same one.
     */
    private suspend fun split(drafts: List<Draft>, txns: List<Txn>, book: Book): List<Pair<Txn, List<Split>?>> {
        val ids = txns.filter { it.id != 0L }.map { it.id }
        val stored = ids.chunked(500).flatMap { dao.splitsOf(it) }.groupBy { it.txnId }
        val old = if (stored.isEmpty()) emptyMap() else find(stored.keys.toList())
        return txns.mapIndexed { i, t ->
            val given = drafts[i].splits
            val kept = stored[t.id]
            if (given.isNullOrEmpty() && (kept == null || given != null || t.kind != Kind.EXPENSE)) return@mapIndexed t to if (kept == null) null else emptyList()
            if (given != null) {
                require(t.kind == Kind.EXPENSE) { "Only an expense can be split" }
                require(given.size >= 2) { "A split needs at least two parts" }
                require(given.all { it.amount > 0 }) { "Each part of a split must be greater than zero, and together they can't be more than the total" }
                given.forEach { s ->
                    require(s.personId == null || book.person(s.personId) != null) { "No person with id ${s.personId}" }
                    s.categoryId?.let { c -> require(requireNotNull(book.category(c)) { "No category with id $c" }.let { !it.income }) { "${book.category(c)?.name} is an income category" } }
                }
                val sum = given.sumOf { it.amount }
                require(sum == t.paid) {
                    val currency = t.origCurrency ?: book.account(t.accountId)!!.currency
                    "The parts add up to ${Money.toDecimal(sum, currency).toPlainString()}, not to the total of ${Money.toDecimal(t.paid, currency).toPlainString()} $currency"
                }
                return@mapIndexed t.copy(categoryId = given[0].categoryId, autoCategory = false) to given
            }
            val before = old.getValue(t.id)
            val main = kept!![0].categoryId
            require(t.categoryId == main || t.categoryId == null || t.categoryId == before.categoryId || t.autoCategory) { "Transaction ${t.id} is split, so change the category of its parts" }
            val moved = before.personId != t.personId && kept.all { it.personId == before.personId }
            val amounts = if (kept.sumOf { it.amount } == t.paid) kept.map { it.amount } else allocate(t.paid, kept.map { it.amount })
            val parts = kept.zip(amounts) { s, amount -> s.copy(amount = amount, personId = if (moved) t.personId else s.personId) }.filter { it.amount > 0 }
            t.copy(categoryId = main, autoCategory = false) to parts.takeIf { it.size >= 2 }.orEmpty()
        }
    }

    private suspend fun checkRefs(txns: List<Txn>, book: Book) {
        fun refs(t: Txn) = listOfNotNull(t.externalRef?.let { t.accountId to it }, t.toExternalRef?.let { t.toAccountId to it })
        val new = txns.flatMap(::refs)
        if (new.isEmpty()) return
        fun fail(ref: Pair<Long?, String>, where: String): Nothing = throw IllegalArgumentException("The reference ${ref.second} is already used in ${book.account(ref.first)?.name}$where")
        new.groupingBy { it }.eachCount().entries.find { it.value > 1 }?.let { fail(it.key, " by another of these transactions") }
        val changed = txns.mapTo(HashSet()) { it.id }
        val used = new.toSet()
        new.map { it.second }.distinct().chunked(400).flatMap { dao.withRefs(it) }.filter { it.id !in changed }
            .forEach { t -> refs(t).find { it in used }?.let { fail(it, " by transaction ${t.id}") } }
    }

    private suspend fun find(ids: List<Long>): Map<Long, Txn> = ids.filter { it > 0 }.distinct().chunked(500).flatMap { dao.txns(it) }.associateBy { it.id }

    /** Neither side of a link can give more than it has. */
    private fun check(offsets: List<Offset>, txns: Map<Long, Txn>, book: Book) {
        fun currency(t: Txn) = book.account(t.accountId)!!.currency
        fun money(minor: Long, t: Txn) = "${Money.toDecimal(minor, currency(t)).toPlainString()} ${currency(t)}"
        offsets.groupBy { it.expenseId }.forEach { (id, list) ->
            val e = requireNotNull(txns[id]) { "No transaction with id $id" }
            require(e.kind == Kind.EXPENSE) { "Transaction $id has a reimbursement linked to it, which only an expense can have" }
            require(list.distinctBy { it.reimbursementId }.size == list.size) { "Expense $id is linked twice to the same reimbursement" }
            require(list.all { it.amount > 0 && it.received > 0 }) { "Nothing would be reimbursed on expense $id: it is paid back in full already, or nothing is left of the money received" }
            val total = list.sumOf { it.amount }
            require(total <= e.amount) { "Expense $id is ${money(e.amount, e)}, less than the ${money(total, e)} reimbursed" }
        }
        offsets.groupBy { it.reimbursementId }.forEach { (id, list) ->
            val r = txns.getValue(id)
            require(r.kind == Kind.REIMBURSEMENT) { "Only a reimbursement can be linked to expenses; unlink them before changing its type" }
            list.forEach { o -> require(o.amount == o.received || currency(r) != currency(txns.getValue(o.expenseId))) { "The amount received and the amount reimbursed differ, but the currency is the same" } }
            val total = list.sumOf { it.received }
            require(total <= r.amount) { "The reimbursement is ${money(r.amount, r)}, less than the ${money(total, r)} linked to expenses" }
        }
    }

    /** The parts of every expense that is split. */
    fun splits(): Flow<List<Split>> = dao.splits()

    fun ofTrip(id: Long): Flow<List<Txn>> = dao.ofTrip(id)

    suspend fun save(t: Trip): Long = writing.withLock {
        val book = currentBook()
        val trip = t.copy(name = t.name.trim().replace(Regex("\\s+"), " "))
        require(trip.name.isNotEmpty()) { "Trip name is empty" }
        require(trip.name.length <= 60) { "Trip name is too long" }
        require(book.trips.none { it.id != t.id && it.name.equals(trip.name, true) }) { "A trip named ${trip.name} already exists" }
        require((trip.startDate == null) == (trip.endDate == null)) { "Give both the first and the last day of a trip, or neither" }
        require(trip.startDate == null || trip.startDate <= trip.endDate) { "The trip ends before it starts" }
        if (t.id == 0L) return@withLock dao.insert(trip)
        requireNotNull(book.trip(t.id)) { "No trip with id ${t.id}" }
        dao.update(trip)
        t.id
    }

    /** Its transactions stay, without the trip. */
    suspend fun deleteTrip(id: Long): Unit = writing.withLock {
        requireNotNull(currentBook().trip(id)) { "No trip with id $id" }
        dao.deleteTrip(id)
    }

    /** What is charged regularly, by when it is next due. */
    fun recurring(): Flow<List<Recurring>> = combine(dao.between(LocalDate.of(1, 1, 1), LocalDate.of(9999, 12, 31)), book.filterNotNull(), prefs.notRecurring.values) { txns, book, hidden ->
        RecurringFinder.find(book, txns, LocalDate.now()).filter { it.key !in hidden }
    }.flowOn(Dispatchers.Default)

    /** Those with a new price that the user hasn't seen. */
    fun newPrices(): Flow<List<Recurring>> = combine(recurring(), prefs.seenPrices.values) { all, seen -> all.filter { it.change != null && it.changeKey !in seen } }

    /** Which expenses were paid back by what, for all time. */
    fun offsets(): Flow<List<Offset>> = dao.offsets()

    /** Expenses marked as awaiting reimbursement that aren't paid back in full. */
    fun awaiting(): Flow<List<Txn>> = dao.awaiting()

    fun income(category: Long): Flow<List<Txn>> = dao.income(category)

    /** Checks the drafts and finds their payees, returning the names of those to create by position. */
    private fun resolve(drafts: List<Draft>, book: Book): Pair<List<Txn>, List<String?>> {
        val newPayees = arrayOfNulls<String>(drafts.size)
        val txns = drafts.mapIndexed { i, d ->
            val name = d.payee?.let(::payeeName)?.takeIf { d.txn.kind != Kind.TRANSFER }
            val known = name?.let(book::payee)
            if (known == null && !name.isNullOrEmpty()) newPayees[i] = name
            validate(if (name == null) d.txn else d.txn.copy(payeeId = known?.payee?.id), book)
        }
        return txns to newPayees.asList()
    }

    /** Ids of the transactions that a bank statement confirmed. */
    fun onStatement(from: LocalDate, to: LocalDate): Flow<List<Long>> = dao.onStatement(from, to)

    /**
     * Matches a statement with the ledger and, if [apply], saves the result. Rows that need a decision are left out;
     * importing the statement again adds just what is missing.
     */
    suspend fun importStatement(accountId: Long, given: List<StatementRow>, closing: LocalDate?, apply: Boolean): StatementResult = writing.withLock {
        val book = currentBook()
        val account = requireNotNull(book.account(accountId)) { "No account with id $accountId" }
        require(given.isNotEmpty()) { "The statement has no rows" }
        given.forEachIndexed { i, r ->
            require(r.amount != 0L) { "rows[$i]: amount is zero. Nothing was saved." }
            require(r.text.isNotBlank()) { "rows[$i]: text is empty. Nothing was saved." }
            require(r.externalRef == null || given.indexOfFirst { it.externalRef == r.externalRef } == i) { "rows[$i]: external_ref ${r.externalRef} is on more than one row, so it isn't unique; leave it out. Nothing was saved." }
            require(r.otherAccountId != accountId) { "rows[$i]: other_account is the statement's own account. Nothing was saved." }
        }
        val rules = Rules(book)
        val rows = given.map { rules.fill(it, accountId) }
        val all = everything()
        val lines = dao.bankLines(accountId)
        val learned = dao.payeesOnStatements().associate { StatementMatcher.key(it.text) to it.payeeId }
        val offsets = dao.offsets().first()
        val tied = offsets.groupBy({ it.expenseId }, { it.amount }).mapValues { it.value.sum() } + offsets.groupBy({ it.reimbursementId }, { it.received }).mapValues { it.value.sum() }
        val plans = StatementMatcher(book, account, all, lines, learned, tied).plan(rows)

        val changed = plans.indices.filter { plans[it].draft != null }
        val changes = prepare(changed.map { plans[it].draft!! }, book)
        val txns = changes.txns
        val before = all.associateBy { it.id }
        val newLines = changed.mapIndexed { n, i ->
            val r = rows[i]
            BankLine(accountId = accountId, txnId = 0, date = r.date, amount = r.amount, text = r.text.trim(), externalRef = r.externalRef, pending = r.pending, oldTxn = before[txns[n].id]?.let(Snapshot::of))
        }
        val saved = if (apply && txns.isNotEmpty()) dao.save(txns, changes.newPayees, changes.offsets, changes.splits, newLines, ImportBatch(accountId = accountId)) else null

        // The bank's dates count here, so that a purchase near the end of the period falls on the same side for both.
        val end = closing ?: rows.maxOf { it.date }
        val booked = lines.filter { !it.pending }.associate { it.txnId to it.date }
        val onStatement = plans.filter { it.status == RowStatus.EXACT_DUPLICATE }.flatMapTo(HashSet()) { p -> p.candidates.map { it.id } }
        val replaced = txns.mapTo(HashSet()) { it.id }
        val rest = all.filter { it.id !in replaced && it.effectOn(accountId) != null }
        val ledger = Ledger(
            account, rest.map { LedgerEntry(it, booked[it.id] ?: it.date, it.effectOn(accountId)!!) } + txns.zip(newLines) { t, l -> LedgerEntry(t, l.date, l.amount) },
        )
        val period = rows.minOf { it.date }..end
        StatementResult(
            plans, saved?.let { changed.zip(it.ids).toMap() } ?: emptyMap(), ledger.balanceOn(end), ledger.pendingOn(end),
            rest.filter { it.id !in booked && it.id !in onStatement && it.date in period }, saved?.batchId,
        )
    }

    private suspend fun everything() = dao.between(LocalDate.of(1, 1, 1), LocalDate.of(9999, 12, 31)).first()

    /** Checks a rule and finds its payee, returning the name of one to create. */
    private fun resolve(d: RuleDraft, book: Book): Pair<Rule, String?> {
        val name = d.payee?.let(::payeeName)
        val known = name?.let(book::payee)?.payee
        val kind = d.rule.kind
        // An expense only ever goes out, and so on; that needs no saying.
        val moneyIn = if (kind == null || kind == Kind.TRANSFER) d.rule.moneyIn else (kind != Kind.EXPENSE).also {
            require(d.rule.moneyIn != !it) { "${kind.name.lowercase().replaceFirstChar(Char::uppercase)} is money ${if (it) "in" else "out"}, so the rule would never apply" }
        }
        val r = d.rule.copy(
            text = d.rule.text.trim().replace(Regex("\\s+"), " "), moneyIn = moneyIn, payeeId = if (name == null) d.rule.payeeId else known?.id,
            otherAccountId = d.rule.otherAccountId.takeIf { kind == Kind.TRANSFER }, personId = d.rule.personId.takeIf { d.rule.setsPerson },
        )
        val new = name?.takeIf { it.isNotEmpty() && known == null }
        require(r.id == 0L || book.rules.any { it.id == r.id }) { "No rule with id ${r.id}" }
        require(r.text.length <= 200) { "The text is too long" }
        require(Rules.words(r.text).sumOf { it.length } >= 2) { "Give at least one word of the bank's text" }
        require(r.accountId == null || book.account(r.accountId) != null) { "No account with id ${r.accountId}" }
        require(r.payeeId == null || book.payee(r.payeeId) != null) { "No payee with id ${r.payeeId}" }
        require(!r.setsPerson || r.personId == null || book.person(r.personId) != null) { "No person with id ${r.personId}" }
        require(new != null || r.payeeId != null || r.categoryId != null || kind != null || r.setsPerson) { "The rule doesn't set anything yet" }
        if (kind == Kind.TRANSFER) {
            require(new == null && r.payeeId == null && r.categoryId == null) { "A transfer has no payee or category" }
            requireNotNull(book.account(r.otherAccountId)) { "A transfer needs the account at the other end" }
            require(r.otherAccountId != r.accountId) { "A transfer needs two different accounts" }
        }
        r.categoryId?.let {
            val c = requireNotNull(book.category(it)) { "No category with id $it" }
            require(!c.income || (moneyIn != false && kind != Kind.REIMBURSEMENT)) { "${c.name} is an income category" }
            require(c.income || moneyIn != true || kind == Kind.REIMBURSEMENT) { "${c.name} is an expense category; for money in, that needs the type to be a reimbursement" }
        }
        book.rules.find { it.id != r.id && Rules.sameScope(it, r) }?.let { throw IllegalArgumentException("Rule ${it.id} is for \"${it.text}\" already; change that one") }
        return r to new
    }

    private suspend fun effect(r: Rule, newPayee: String?, book: Book): RuleEffect {
        val tied = dao.offsets().first().flatMapTo(HashSet()) { listOf(it.reimbursementId, it.expenseId) }
        val printed = dao.printed().groupBy({ it.txnId }, { it.text })
        return Rules(book, book.rules.filter { it.id != r.id } + r).effect(r, newPayee ?: book.payee(r.payeeId)?.name, everything(), printed, tied)
    }

    /** Shows what [save] would do to past transactions. */
    suspend fun preview(d: RuleDraft): RuleEffect = withContext(Dispatchers.Default) {
        val book = currentBook()
        val (r, new) = resolve(d, book)
        effect(r, new, book)
    }

    /** Saves a rule, and applies it to those of [past] that [preview] showed. */
    suspend fun save(d: RuleDraft, past: Set<Long> = emptySet()): RuleSaved = writing.withLock {
        val book = currentBook()
        val (r, new) = resolve(d, book)
        val changes = if (past.isEmpty()) emptyList() else effect(r, new, book).changes.filter { it.old.id in past }
        val missing = past - changes.mapTo(HashSet()) { it.old.id }
        require(missing.isEmpty()) { "The rule doesn't change ${if (missing.size == 1) "transaction" else "transactions"} ${missing.take(20).joinToString()}; look at the preview again" }
        val prepared = prepare(changes.map { Draft(it.new) }, book)
        val (id, payee) = dao.save(r, new, prepared.txns, prepared.splits)
        RuleSaved(id, book.rules.find { it.id == r.id }, changes.map { it.old }, payee)
    }

    /** Takes back a [save]. */
    suspend fun undo(saved: RuleSaved): Unit = writing.withLock { prepare(saved.before.map { Draft(it) }, currentBook()).let { dao.undo(saved, it.txns, it.splits) } }

    suspend fun deleteRule(id: Long): Rule = writing.withLock {
        val rule = requireNotNull(currentBook().rules.find { it.id == id }) { "No rule with id $id" }
        dao.deleteRule(id)
        rule
    }

    /** The rule that would have made a transaction what someone just made of it; null if there is nothing to learn from it. */
    suspend fun suggestRule(old: Txn, id: Long): Rule? {
        val new = dao.txns(listOf(id)).firstOrNull() ?: return null
        if (listOf(old.payeeId, old.categoryId, old.personId, old.kind) == listOf(new.payeeId, new.categoryId, new.personId, new.kind)) return null
        val book = currentBook()
        val line = dao.bankLinesOf(listOf(id)).maxByOrNull { it.id }
        // Before statements could be imported, their text ended up as the payee or the note.
        val printed = line?.text ?: if (old.viaAi) book.payee(old.payeeId)?.name ?: old.note else return null
        val text = Rules.textFor(printed).ifEmpty { return null }
        val account = line?.accountId ?: old.accountId
        val moneyIn = line?.let { it.amount > 0 } ?: (old.kind != Kind.EXPENSE)
        val current = Rules(book).find(listOf(printed), account, moneyIn)
        val base = current?.takeIf { Rules.words(it.text) == Rules.words(text) } ?: Rule(text = text, accountId = current?.accountId, moneyIn = current?.moneyIn)
        val rule = if (new.kind == Kind.TRANSFER) base.copy(kind = Kind.TRANSFER, moneyIn = moneyIn, otherAccountId = if (new.accountId == account) new.toAccountId else new.accountId, payeeId = null, categoryId = null)
        else base.copy(
            kind = Kind.REIMBURSEMENT.takeIf { new.kind == it }, moneyIn = if (new.kind == Kind.REIMBURSEMENT) true else base.moneyIn, otherAccountId = null,
            payeeId = new.payeeId, categoryId = new.categoryId,
            setsPerson = base.setsPerson || new.personId != old.personId, personId = if (base.setsPerson || new.personId != old.personId) new.personId else null,
        )
        if (rule == current || rule.copy(text = "", id = 0) == current?.copy(text = "", id = 0)) return null
        return rule.takeIf { runCatching { resolve(RuleDraft(it), book) }.isSuccess }
    }

    /** The account as the bank would see it. */
    fun ledger(accountId: Long): Flow<Ledger> = combine(dao.accounts(), dao.ofAccount(accountId), dao.booked(accountId)) { accounts, txns, booked ->
        val account = requireNotNull(accounts.find { it.account.id == accountId }) { "No account with id $accountId" }.account
        Ledger.of(account, txns, booked.associate { it.txnId to it.date })
    }.flowOn(Dispatchers.Default)

    /** Statement balances that were recorded for an account, compared with the ledger, the latest first. */
    fun checks(accountId: Long): Flow<List<BalanceCheck>> = combine(ledger(accountId), dao.checkpoints()) { l, c -> l.check(c.filter { it.accountId == accountId }) }.flowOn(Dispatchers.Default)

    /** The latest check of each account that has one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun latestChecks(): Flow<Map<Long, BalanceCheck>> = dao.checkpoints().map { all -> all.map { it.accountId }.distinct() }.distinctUntilChanged().flatMapLatest { ids ->
        if (ids.isEmpty()) flowOf(emptyMap()) else combine(ids.map(::checks)) { lists -> lists.mapNotNull { it.firstOrNull() }.associateBy { it.checkpoint.accountId } }
    }

    /** The latest statement of each credit card. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun bills(): Flow<Map<Long, CardBill>> = dao.accounts().map { all -> all.filter { it.account.statementDay != null }.map { it.account.id } }.distinctUntilChanged().flatMapLatest { ids ->
        if (ids.isEmpty()) flowOf(emptyMap())
        else combine(combine(ids.map(::ledger)) { it.toList() }, dao.checkpoints()) { ledgers, checks -> ledgers.mapNotNull { l -> l.bill(checks, LocalDate.now())?.let { l.account.id to it } }.toMap() }
    }

    /** Records what the bank says; one per account and day, so that a second one corrects the first. */
    suspend fun record(c: Checkpoint): Unit = writing.withLock {
        requireNotNull(currentBook().account(c.accountId)) { "No account with id ${c.accountId}" }
        require(c.date <= LocalDate.now().plusDays(1)) { "${c.date} is in the future" }
        dao.upsert(c.copy(id = dao.checkpointOn(c.accountId, c.date) ?: 0))
    }

    suspend fun deleteCheckpoint(id: Long): Unit = writing.withLock { dao.deleteCheckpoint(id) }

    /** Imports that can be undone, the latest first. */
    fun imports(): Flow<List<ImportInfo>> = dao.imports()

    /** The latest import behind each imported transaction. */
    suspend fun importOf(): Map<Long, Long> = dao.batches().associate { it.txnId to it.batchId }

    /** Shows what [undoImport] would do. */
    suspend fun undoPlan(batch: Long): UndoPlan {
        val lines = dao.linesOf(batch)
        require(lines.isNotEmpty()) { "No import with id $batch" }
        dao.linesAfter(batch).firstOrNull()?.let { later ->
            throw IllegalArgumentException("Import ${later.batchId} of ${currentBook().account(later.accountId)?.name} updated some of the same transactions, so undo that one first")
        }
        val now = find(lines.map { it.txnId })
        val (created, matched) = lines.partition { it.oldTxn == null }
        val linked = dao.offsets().first().flatMapTo(HashSet()) { listOf(it.reimbursementId, it.expenseId) } + dao.splitsOf(created.map { it.txnId }.take(900)).map { it.txnId }
        return UndoPlan(
            created.map { now.getValue(it.txnId) },
            matched.map { Snapshot.revert(now.getValue(it.txnId), it.oldTxn!!, it.newTxn!!) },
            lines.filter { Snapshot.differs(now.getValue(it.txnId), it.newTxn!!) || (it.oldTxn == null && it.txnId in linked) }.map { it.txnId },
        )
    }

    /** Takes back a whole import: deletes what it created, and puts what it updated back as it was. */
    suspend fun undoImport(batch: Long): UndoPlan = writing.withLock {
        val plan = undoPlan(batch)
        val prepared = prepare(plan.restored.map { Draft(it) }, currentBook())
        val restored = prepared.txns
        val payees = (plan.deleted + find(restored.map { it.id }).values).mapNotNullTo(HashSet()) { it.payeeId }
        dao.undo(batch, restored, prepared.splits, payees)
        plan
    }

    suspend fun save(d: Draft): Long = save(listOf(d)).single()
    suspend fun save(t: Txn): Long = save(Draft(t))

    /** Deletes transactions; what they were linked to stays. */
    suspend fun delete(ids: List<Long>): Deleted = writing.withLock { dao.delete(ids) }

    suspend fun restore(d: Deleted): Unit = writing.withLock {
        val book = currentBook()
        val back = d.txns.map { validate(it, book) }
        checkRefs(back, book)
        val known = find(d.offsets.flatMap { listOf(it.reimbursementId, it.expenseId) }) + back.associateBy { it.id }
        val offsets = d.offsets.filter { it.reimbursementId in known && it.expenseId in known }
        check((dao.offsets().first() + offsets).filter { it.reimbursementId in known && it.expenseId in known }, known, book)
        dao.restore(Deleted(back, d.lines, offsets, d.splits))
    }

    /** Renames a payee. Given the name of another one, merges into that instead. Returns the id that remains. */
    suspend fun renamePayee(id: Long, newName: String): Long = writing.withLock {
        val book = currentBook()
        requireNotNull(book.payee(id)) { "No payee with id $id" }
        val name = payeeName(newName)
        require(name.isNotEmpty()) { "Payee name is empty" }
        val other = book.payee(name)?.payee
        if (other != null && other.id != id) {
            dao.mergePayee(from = id, into = other.id)
            return other.id
        }
        dao.update(Payee(id, name))
        id
    }

    suspend fun deletePayee(id: Long): Unit = writing.withLock {
        val info = requireNotNull(currentBook().payees.find { it.payee.id == id }) { "No payee with id $id" }
        require(currentBook().rules.none { it.payeeId == id }) { "A rule uses ${info.payee.name}, so it can't be deleted" }
        require(info.uses == 0) { "${info.payee.name} has transactions, so it can't be deleted; rename it to another payee to merge them" }
        dao.deletePayee(id)
    }

    private fun payeeName(raw: String): String = raw.trim().replace(Regex("\\s+"), " ").also {
        require(it.length <= 100) { "Payee name is too long" }
    }

    /** Adds a person, or renames the one with [id]. Given the name of another one, or "Me", merges into that. Returns the id that remains, null for the user. */
    suspend fun savePerson(id: Long?, newName: String): Long? = writing.withLock {
        val book = currentBook()
        require(id == null || book.person(id) != null) { "No person with id $id" }
        val name = personName(newName)
        val me = name.equals(Book.ME, true)
        val other = book.people.find { it.name.equals(name, true) }
        if (id == null) {
            require(!me && other == null) { "${other?.name ?: Book.ME} already exists" }
            return dao.insert(Person(name = name))
        }
        if (me || (other != null && other.id != id)) {
            dao.mergePerson(from = id, into = other?.id)
            return other?.id
        }
        dao.update(Person(id, name))
        id
    }

    suspend fun deletePerson(id: Long): Unit = writing.withLock {
        val person = requireNotNull(currentBook().person(id)) { "No person with id $id" }
        require(!dao.personInUse(id)) { "${person.name} has transactions, cards or rules, so they can't be deleted; rename them to another person to merge them" }
        dao.deletePerson(id)
    }

    private fun personName(raw: String): String = raw.trim().replace(Regex("\\s+"), " ").also {
        require(it.isNotEmpty()) { "Person name is empty" }
        require(it.length <= 60) { "Person name is too long" }
    }

    suspend fun save(c: Card): Long = writing.withLock {
        val book = currentBook()
        val card = c.copy(label = c.label.trim(), last4 = c.last4.trim())
        require(card.label.isNotEmpty()) { "Card label is empty" }
        // Not a word about what was entered: it may well be a whole card number.
        require(card.last4.isEmpty() || (card.last4.length == 4 && card.last4.all { it in '0'..'9' })) { "Give only the last four digits of the card" }
        require(card.label.count(Char::isDigit) <= 6) { "A card number doesn't belong in the label; give the last four digits separately" }
        requireNotNull(book.account(card.accountId)) { "No account with id ${card.accountId}" }
        require(card.personId == null || book.person(card.personId) != null) { "No person with id ${card.personId}" }
        require(book.cards.none { it.id != card.id && it.label.equals(card.label, true) }) { "A card named ${card.label} already exists" }
        if (card.id == 0L) return@withLock dao.insert(card)
        val old = requireNotNull(book.card(card.id)) { "No card with id ${card.id}" }
        require(old.accountId == card.accountId || !dao.cardInUse(card.id)) { "${old.label} has transactions, so it can't move to another account" }
        dao.update(card)
        card.id
    }

    suspend fun deleteCard(id: Long): Unit = writing.withLock {
        val card = requireNotNull(currentBook().card(id)) { "No card with id $id" }
        require(!dao.cardInUse(id)) { "${card.label} has transactions, so it can't be deleted; archive it instead" }
        dao.deleteCard(id)
    }

    /** Transactions whose note ends in a name in brackets, for as long as there are any. */
    fun namesInNotes(): Flow<List<NameInNotes>> = dao.notesInBrackets().map(NameInNotes::find)

    /**
     * Applies what the user picked from [namesInNotes]: transactions as they were shown, and who they become, null being
     * the user. All or nothing; refused if one changed in the meantime. Returns the ids of the people it created.
     */
    suspend fun assignNames(picked: List<Pair<NameInNotes, String?>>): List<Long> = writing.withLock {
        val changes = picked.flatMap { (found, person) -> found.txns.map { it to person?.let(::personName)?.takeIf { p -> !p.equals(Book.ME, true) } } }
        val now = find(changes.map { it.first.id })
        require(changes.all { (t, _) -> now[t.id] == t }) { "Some of these transactions have changed; look at the preview again" }
        dao.assign(changes.map { (t, _) -> t.copy(note = NameInNotes.strip(t.note)) }, changes.map { it.second })
    }

    /** Takes back [assignNames]. */
    suspend fun restoreNames(picked: List<NameInNotes>, created: List<Long>) {
        save(picked.flatMap { it.txns }.map { Draft(it) })
        created.forEach { deletePerson(it) }
    }

    suspend fun save(a: Account): Long = writing.withLock {
        val book = currentBook()
        // Without a date, an opening balance is the one before the first transaction.
        val dated = a.openingDate != null || a.opening == (book.account(a.id)?.opening ?: 0L)
        val card = a.type == AccountType.CREDIT_CARD
        val account = a.copy(statementDay = a.statementDay.takeIf { card }, dueDay = a.dueDay.takeIf { card }, name = a.name.trim(), openingDate = if (dated) a.openingDate else dao.firstDay(a.id) ?: LocalDate.now())
        require(account.name.isNotEmpty()) { "Account name is empty" }
        require(listOfNotNull(account.statementDay, account.dueDay).all { it in 1..31 }) { "The statement and due days are days of the month, from 1 to 31" }
        require(account.dueDay == null || account.statementDay != null) { "A due day needs a statement day too" }
        require(Money.isValid(account.currency)) { "Unknown currency ${account.currency}" }
        require(book.accounts.none { it.id != a.id && it.name.equals(account.name, true) }) { "An account named ${account.name} already exists" }
        if (a.id == 0L) return@withLock dao.insert(account)
        val old = requireNotNull(book.account(a.id)) { "No account with id ${a.id}" }
        require(old.currency == a.currency || !dao.accountInUse(a.id)) { "${old.name} has transactions, so its currency can't change" }
        dao.update(account)
        a.id
    }

    suspend fun save(c: Category): Long = writing.withLock {
        val book = currentBook()
        val parent = c.parentId?.let { requireNotNull(book.category(it)) { "No category with id $it" } }
        require(parent == null || parent.parentId == null) { "Categories have only two levels" }
        require(c.parentId == null || c.id == 0L || book.categories.none { it.parentId == c.id }) { "A category with sub-categories can't become one" }
        val category = c.copy(name = c.name.trim(), emoji = c.emoji.trim().ifEmpty { "🏷️" }, income = parent?.income ?: c.income)
        require(category.name.isNotEmpty() && '/' !in category.name) { "Category names can't be empty or contain /" }
        require(book.categories.none { it.id != c.id && it.parentId == c.parentId && it.income == category.income && it.name.equals(category.name, true) }) {
            "A category named ${category.name} already exists there"
        }
        if (c.id == 0L) return@withLock dao.insert(category)
        requireNotNull(book.category(c.id)) { "No category with id ${c.id}" }
        dao.update(category)
        c.id
    }

    /** Keeps history only for currencies the user holds, so the table stays small and quick to load. */
    suspend fun putRates(rates: List<Rate>) {
        val book = currentBook()
        val held = book.accounts.map { it.currency } + book.home
        dao.putRates(rates, forget = rates.map { it.currency } - held.toSet())
    }

    private fun validate(txn: Txn, book: Book): Txn {
        fun ref(s: String?) = s?.trim()?.ifEmpty { null }?.also { require(it.length <= 200) { "The reference is too long" } }
        val t = txn.copy(externalRef = ref(txn.externalRef), toExternalRef = ref(txn.toExternalRef).takeIf { txn.kind == Kind.TRANSFER })
        val account = requireNotNull(book.account(t.accountId)) { "No account with id ${t.accountId}" }
        require(t.amount > 0) { "Amount must be greater than zero" }
        require(t.personId == null || book.person(t.personId) != null) { "No person with id ${t.personId}" }
        require(t.tripId == null || book.trip(t.tripId) != null) { "No trip with id ${t.tripId}" }
        t.cardId?.let {
            val card = requireNotNull(book.card(it)) { "No card with id $it" }
            require(card.accountId == t.accountId) { "${card.label} is a card of ${book.account(card.accountId)?.name}, not of ${account.name}" }
        }
        if (t.kind == Kind.TRANSFER) {
            val to = requireNotNull(book.account(t.toAccountId)) { "A transfer needs a destination account" }
            require(to.id != account.id) { "A transfer needs two different accounts" }
            val fee = t.fee?.takeIf { it != 0L }
            require(fee == null || (fee > 0 && fee < t.amount)) { "The fee is part of the amount that left the account, so it must be less than that" }
            val category = t.categoryId.takeIf { fee != null }?.let { requireNotNull(book.category(it)) { "No category with id $it" } }
            require(category?.income != true) { "The fee needs an expense category, not ${category?.name}" }
            val toAmount = if (to.currency == account.currency) t.amount - (fee ?: 0) else t.toAmount
            require(toAmount != null && toAmount > 0) { "A transfer between currencies needs the amount received" }
            return t.copy(toAmount = toAmount, fee = fee, categoryId = category?.id, autoCategory = false, payeeId = null, awaiting = false, origAmount = null, origCurrency = null, note = t.note.trim())
        }
        t.categoryId?.let {
            val c = requireNotNull(book.category(it)) { "No category with id $it" }
            require(c.income == (t.kind == Kind.INCOME)) { "${c.name} is an ${if (c.income) "income" else "expense"} category" }
        }
        require(t.payeeId == null || book.payee(t.payeeId) != null) { "No payee with id ${t.payeeId}" }
        val foreign = t.origCurrency != null && t.origCurrency != account.currency
        require(!foreign || (Money.isValid(t.origCurrency) && (t.origAmount ?: 0) > 0)) { "Invalid original amount" }
        return t.copy(
            toAccountId = null, toAmount = null, fee = null, note = t.note.trim(), autoCategory = t.autoCategory && t.categoryId != null, awaiting = t.awaiting && t.kind == Kind.EXPENSE,
            origAmount = t.origAmount.takeIf { foreign }, origCurrency = t.origCurrency.takeIf { foreign },
        )
    }
}
