package com.influentcoder.expenses.data

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** A row of a bank statement. */
data class StatementRow(
    val date: LocalDate,
    /** In minor units of the account's currency; negative when money left the account. */
    val amount: Long,
    val text: String,
    val origAmount: Long? = null,
    val origCurrency: String? = null,
    val payee: String? = null,
    val categoryId: Long? = null,
    /** Set when the money moved to or from another account of the user. */
    val otherAccountId: Long? = null,
    /** What the other account received or paid, if in another currency. */
    val otherAmount: Long? = null,
    /** What the transfer cost, in the currency of the account it left; part of the amount that left. */
    val fee: Long? = null,
    /** The transaction this row is, when that was decided by hand. */
    val txnId: Long? = null,
    /** Decided by hand: this row matches nothing that exists. */
    val isNew: Boolean = false,
    /** Money that came back for something spent, rather than income. */
    val reimbursement: Boolean = false,
    val cardId: Long? = null,
    /** Set when it was said who it was; otherwise it is the card's holder. */
    val person: Who? = null,
    /** The bank's own id for the row, if the statement has one. */
    val externalRef: String? = null,
    /** Announced by the bank, but not booked yet. */
    val pending: Boolean = false,
    /** The rule that filled in what was left open. */
    val rule: Rule? = null,
) {
    /** A person, null being the user. */
    class Who(val id: Long?)
}

enum class RowStatus {
    NEW,

    /** Imported before; skipped. */
    EXACT_DUPLICATE,

    /** The account has the same amount within a few days. Skipped until someone decides. */
    POSSIBLE_DUPLICATE,

    /** A transaction that was entered by hand or is pending, which gets updated instead of adding another one. */
    MATCHED,

    /** Something else has to be decided first. */
    NEEDS_DECISION,
}

/** What importing a row does. [draft] is the transaction to save, if any; [candidates] are those it may be, or for an exact duplicate, is. */
class RowPlan(val row: StatementRow, val status: RowStatus, val draft: Draft? = null, val reason: String? = null, val candidates: List<Txn> = emptyList())

/**
 * Works out what each row of a statement is. Few statements carry usable ids, identical rows on the same day are normal,
 * and a transfer shows up on two statements, so without an id rows are compared by amount first, then by name and date.
 */
class StatementMatcher(
    private val book: Book,
    private val account: Account,
    private val txns: List<Txn>,
    /** Rows of this account that were imported before. */
    lines: List<BankLine>,
    /** Payees by [key] of the text they had on earlier statements. */
    private val learned: Map<String, Long>,
    /** How much of a transaction is linked to reimbursements or expenses, by id. It can't become less than that. */
    private val tied: Map<Long, Long>,
) {
    /** Posted ones first: a row that could be either of two is rather the one that is done with. */
    private val lines = lines.sortedBy { it.pending }
    private val linesOf = lines.groupBy { it.txnId }
    private val posted = lines.filter { !it.pending }.mapTo(HashSet()) { it.txnId }
    private val byId = txns.associateBy { it.id }
    private val payeeByKey = book.payees.associate { key(it.payee.name) to it.payee }

    /** Transactions that a row of this statement turned out to be. */
    private val claimed = HashSet<Long>()

    fun plan(rows: List<StatementRow>): List<RowPlan> {
        val plans = arrayOfNulls<RowPlan>(rows.size)
        val imported = lines.toMutableList()
        fun open() = rows.indices.filter { plans[it] == null }

        for (i in open()) at(i) { plans[i] = byRef(rows[i]) }
        imported.removeAll { it.txnId in claimed }
        for (i in open()) at(i) {
            val r = rows[i]
            val line = imported.find { it.date == r.date && it.amount == r.amount && key(it.text) == key(r.text) && !otherRef(r, it.externalRef, it.pending) } ?: return@at
            imported.removeAll { it.txnId == line.txnId }
            plans[i] = again(r, line)
        }

        for (i in open()) at(i) {
            val r = rows[i]
            if (r.isNew) plans[i] = create(r)
            if (r.txnId == null) return@at
            val t = requireNotNull(byId[r.txnId]) { "No transaction with id ${r.txnId}" }
            require(isFree(r, t)) { "Transaction ${r.txnId} already belongs to another row of this account's statements" }
            require(ownLeg(t)?.let { it.sign() == r.amount.sign() } ?: isOtherSide(r, t)) { "Transaction ${t.id} moves money in the other direction, or in another account" }
            claimed += t.id
            plans[i] = RowPlan(r, RowStatus.MATCHED, merge(unlessByHand(r, t), t))
        }
        for (i in open()) {
            val r = rows[i]
            val line = imported.find { it.date == r.date && it.amount == r.amount && !isFree(r, byId.getValue(it.txnId)) && !otherRef(r, it.externalRef, it.pending) } ?: continue
            imported.remove(line)
            plans[i] = RowPlan(r, RowStatus.POSSIBLE_DUPLICATE, reason = "A row with this date and amount was already imported as \"${line.text}\"", candidates = listOf(byId.getValue(line.txnId)))
        }

        // The best pairs first, so that a transaction goes to the row it fits best.
        open().flatMap { i -> txns.filter { isFree(rows[i], it) }.mapNotNull { t -> fit(rows[i], t)?.takeIf { !it.conflict }?.let { Triple(i, t, it) } } }
            .sortedWith(compareBy({ it.third.score }, { it.first }, { it.second.id }))
            .forEach { (i, t, _) -> if (plans[i] == null && t.id !in claimed) at(i) { plans[i] = match(rows[i], t) } }

        for (i in open()) at(i) {
            val r = rows[i]
            val free = txns.filter { isFree(r, it) }
            val conflicts = free.filter { fit(r, it)?.conflict == true }
            val same = conflicts.ifEmpty { txns.filter { sameAmount(r, it) } }
            val changed = free.filter { mayHaveChanged(r, it) }
            val otherSides = if (r.otherAccountId == null && !r.reimbursement) free.filter { mayBeOtherSide(r, it) } else emptyList()
            plans[i] = when {
                conflicts.isNotEmpty() -> RowPlan(r, RowStatus.POSSIBLE_DUPLICATE, reason = "The amount matches, but the payee or the card is different", candidates = same)
                same.isNotEmpty() -> RowPlan(r, RowStatus.POSSIBLE_DUPLICATE, reason = "The account already has this amount within $NEAR days", candidates = same)
                changed.isNotEmpty() -> RowPlan(r, RowStatus.NEEDS_DECISION, reason = "May be a pending transaction that was posted with another amount", candidates = changed)
                otherSides.isNotEmpty() -> RowPlan(r, RowStatus.NEEDS_DECISION, reason = "May be a transfer: another account has the opposite amount", candidates = otherSides)
                else -> create(r)
            }
        }
        return plans.map { it!! }
    }

    /** The bank's own id settles it, whatever else changed. */
    private fun byRef(r: StatementRow): RowPlan? {
        val ref = r.externalRef ?: return null
        val line = lines.find { it.externalRef == ref }
        if (line == null) {
            val t = txns.find { it.refOn(account.id) == ref } ?: return null
            if (!isFree(r, t)) return again(r, null, t)
            require(ownLeg(t)?.sign() == r.amount.sign()) { "Transaction ${t.id} has the reference $ref, but moves money in the other direction" }
            return match(r, t)
        }
        if (!line.pending && !r.pending && line.amount != r.amount) return RowPlan(
            r, RowStatus.NEEDS_DECISION, reason = "The reference $ref was already imported with another amount; if this is something else, leave out external_ref",
            candidates = listOf(byId.getValue(line.txnId)),
        )
        return again(r, line)
    }

    /** [r] was imported before; at most, what was pending is now posted. */
    private fun again(r: StatementRow, line: BankLine?, t: Txn = byId.getValue(line!!.txnId)): RowPlan {
        if (line?.pending == true && !r.pending && isFree(r, t)) return match(r, t)
        claimed += t.id
        return RowPlan(r, RowStatus.EXACT_DUPLICATE, candidates = listOf(t))
    }

    private fun match(r: StatementRow, t: Txn): RowPlan {
        if (abs(r.amount) < (tied[t.id] ?: 0)) return RowPlan(r, RowStatus.NEEDS_DECISION, reason = "The bank's amount is less than what is linked to this transaction as reimbursed", candidates = listOf(t))
        val row = unlessByHand(r, t)
        if (row.rule?.kind == Kind.TRANSFER && isByHand(t)) return RowPlan(
            r, RowStatus.NEEDS_DECISION, reason = "A rule makes this a transfer, but the other side of it has a category that was set by hand and would lose it", candidates = listOf(t),
        )
        claimed += t.id
        return RowPlan(r, RowStatus.MATCHED, merge(row, t))
    }

    private fun isByHand(t: Txn) = t.kind != Kind.TRANSFER && t.categoryId != null && !t.autoCategory

    /** A transfer has no category, so a rule can't make one of what was categorised by hand. */
    private fun unlessByHand(r: StatementRow, t: Txn) =
        if (r.rule?.kind == Kind.TRANSFER && isByHand(t) && !isOtherSide(r, t)) r.copy(otherAccountId = null, rule = null) else r

    /** Whether [t] can still turn out to be [r]. What is pending waits for its posted row. */
    private fun isFree(r: StatementRow, t: Txn) = t.id !in claimed && if (r.pending) t.id !in linesOf else t.id !in posted

    /** Two different ids are two different things, except that some banks give a new one when posting. */
    private fun otherRef(r: StatementRow, ref: String?, pending: Boolean) = r.externalRef != null && ref != null && r.externalRef != ref && r.pending == pending

    private fun daysApart(r: StatementRow, t: Txn): Int =
        (linesOf[t.id].orEmpty().map { it.date } + t.date).minOf { abs(ChronoUnit.DAYS.between(it, r.date)) }.toInt()

    private fun sameAmount(r: StatementRow, t: Txn) =
        t.id !in claimed && ownLeg(t) == r.amount && daysApart(r, t) <= NEAR && !otherRef(r, t.refOn(account.id), t.pending)

    /** Tips and fuel are often posted with another amount than was announced. */
    private fun mayHaveChanged(r: StatementRow, t: Txn): Boolean {
        val leg = ownLeg(t) ?: return false
        return t.pending && !r.pending && leg.sign() == r.amount.sign() && abs(leg - r.amount) <= abs(r.amount) / 4 && isNamed(r, t) && daysApart(r, t) <= 10
    }

    private fun isNamed(r: StatementRow, t: Txn): Boolean {
        val rowPayee = payeeOf(r)
        val payee = book.payee(t.payeeId)?.name
        val known = linesOf[t.id].orEmpty().joinToString(" ") { it.text }
        return (rowPayee != null && rowPayee.equals(payee, true)) || words(r.text + " " + rowPayee.orEmpty()).any { it in words("${payee.orEmpty()} ${t.note} $known") }
    }

    private class Fit(val conflict: Boolean, val score: Int)

    /** Null when [t] can't be what [r] shows. */
    private fun fit(r: StatementRow, t: Txn): Fit? {
        val transfer = t.kind == Kind.TRANSFER
        if (r.otherAccountId != null && t.id in tied || otherRef(r, t.refOn(account.id), t.pending)) return null
        val exact = when {
            r.otherAccountId != null && transfer && r.otherAccountId != t.accountId && r.otherAccountId != t.toAccountId -> return null
            isOtherSide(r, t) -> t.amount == (r.otherAmount ?: atOtherSide(r, r.fee).takeIf { currency(t.accountId) == account.currency } ?: return null)
            else -> {
                val leg = ownLeg(t) ?: return null
                val sameOriginal = t.origCurrency != null && t.origCurrency == r.origCurrency
                if (sameOriginal && t.origAmount != r.origAmount) return null
                // Until the bank says what it charged, an amount in another currency is an estimate.
                val estimate = t.origCurrency != null || (transfer && currency(t.accountId) != currency(t.toAccountId))
                when {
                    leg.sign() != r.amount.sign() -> return null
                    leg == r.amount || sameOriginal -> true
                    estimate && abs(leg - r.amount) <= abs(r.amount) / 20 -> false
                    else -> return null
                }
            }
        }
        val rowPayee = payeeOf(r)
        val payee = book.payee(t.payeeId)?.name
        val named = isNamed(r, t)
        val otherCard = r.cardId != null && t.cardId != null && r.cardId != t.cardId
        val conflict = otherCard || !named && payee != null && (rowPayee != null || r.otherAccountId != null)
        val days = daysApart(r, t)
        if (days > if (named && t.pending) 10 else if (named || transfer || r.otherAccountId != null) 7 else NEAR) return null
        return Fit(conflict, (if (named) 0 else 100) + (if (exact) 0 else 50) + (if (personOf(r) == t.personId || t.cardId != null) 0 else 10) + days)
    }

    /** True when [t] is [r]'s transfer as seen, so far only, by the other account. */
    private fun isOtherSide(r: StatementRow, t: Txn): Boolean =
        t.accountId == r.otherAccountId && t.kind == (if (r.amount < 0) Kind.INCOME else Kind.EXPENSE)

    /** What the other account of the same currency got or gave. */
    private fun atOtherSide(r: StatementRow, fee: Long?): Long = abs(r.amount) + r.amount.sign() * (fee ?: 0)

    private fun mayBeOtherSide(r: StatementRow, t: Txn): Boolean =
        t.accountId != account.id && t.kind == (if (r.amount < 0) Kind.INCOME else Kind.EXPENSE) && t.amount == abs(r.amount) &&
            currency(t.accountId) == account.currency && abs(ChronoUnit.DAYS.between(t.date, r.date)) <= NEAR

    private fun personOf(r: StatementRow): Long? = if (r.person != null) r.person.id else book.card(r.cardId)?.personId

    private fun ownLeg(t: Txn): Long? = t.effectOn(account.id)

    private fun create(r: StatementRow): RowPlan {
        val kind = if (r.amount < 0) Kind.EXPENSE else if (r.reimbursement) Kind.REIMBURSEMENT else Kind.INCOME
        val base = Txn(kind = kind, date = r.date, accountId = account.id, amount = abs(r.amount), viaAi = true, cardId = r.cardId, personId = personOf(r), pending = r.pending, externalRef = r.externalRef)
        if (r.otherAccountId != null) return RowPlan(r, RowStatus.NEW, Draft(transfer(r, base, null)))
        val payee = payeeOf(r)
        return RowPlan(r, RowStatus.NEW, fill(r, if (payee == null) base.copy(note = r.text.trim()) else base))
    }

    /** What was entered by hand stays, except for the amount, which the bank knows best. */
    private fun merge(r: StatementRow, entered: Txn): Draft {
        val fromCard = r.cardId != null && entered.cardId == null && entered.accountId == account.id
        val t = entered.copy(
            cardId = if (fromCard) r.cardId else entered.cardId,
            personId = entered.personId ?: if (fromCard || r.person != null) personOf(r) else null,
            // A transfer may be posted by the other bank already.
            pending = r.pending && (entered.pending || entered.kind != Kind.TRANSFER && entered.accountId == account.id),
            externalRef = if (entered.accountId == account.id) r.externalRef ?: entered.externalRef else entered.externalRef,
            toExternalRef = if (entered.toAccountId == account.id) r.externalRef ?: entered.toExternalRef else entered.toExternalRef,
        )
        val amount = abs(r.amount)
        if (t.kind != Kind.TRANSFER) return if (r.otherAccountId == null) fill(r, t.copy(amount = amount)) else Draft(transfer(r, t, t.amount.takeIf { isOtherSide(r, t) }))
        val sameCurrency = currency(t.accountId) == currency(t.toAccountId)
        val leaves = t.accountId == account.id
        if (!sameCurrency) return Draft(if (leaves) t.copy(amount = amount, fee = t.fee ?: r.fee) else t.copy(toAmount = amount))
        // More left than arrived: someone said this is the same transfer, so the rest is what it cost.
        val lost = if (leaves) amount - t.toAmount!! else t.amount - amount
        val fee = if (entered.pending || abs(ownLeg(t)!!) == amount) t.fee ?: r.fee else lost.also { require(it > 0) { "Transaction ${t.id} is a transfer of a different amount" } }
        return Draft(if (leaves) t.copy(amount = amount, toAmount = amount - (fee ?: 0), fee = fee) else t.copy(amount = amount + (fee ?: 0), toAmount = amount, fee = fee))
    }

    private fun fill(r: StatementRow, t: Txn): Draft {
        val payee = book.payee(t.payeeId)?.name ?: payeeOf(r)
        fun fitting(id: Long?) = id?.takeIf { book.category(it)?.income == (t.kind == Kind.INCOME) }
        val given = fitting(r.categoryId)
        val worked = fitting(r.rule?.categoryId)?.takeIf { book.category(it)?.archived == false } ?: payee?.let { book.usualCategory(it, t.kind) }
        return Draft(
            t.copy(
                categoryId = t.categoryId ?: given ?: worked, autoCategory = if (t.categoryId != null) t.autoCategory else given == null,
                origAmount = t.origAmount ?: r.origAmount, origCurrency = t.origCurrency ?: r.origCurrency,
            ),
            payee,
        )
    }

    private fun transfer(r: StatementRow, t: Txn, known: Long?): Txn {
        val other = requireNotNull(book.account(r.otherAccountId)) { "No account with id ${r.otherAccountId}" }
        require(t.id !in tied) { "Transaction ${t.id} is linked to a reimbursement; unlink it before making it a transfer" }
        val amount = abs(r.amount)
        val otherAmount = if (other.currency == account.currency) atOtherSide(r, r.fee ?: t.fee) else known ?: r.otherAmount
            ?: requireNotNull(book.convert(amount, account.currency, other.currency, r.date)) { "No ${account.currency}-${other.currency} exchange rate; give other_amount" }
        val transfer = if (r.amount < 0) t.copy(kind = Kind.TRANSFER, accountId = account.id, amount = amount, toAccountId = other.id, toAmount = otherAmount)
        else t.copy(kind = Kind.TRANSFER, accountId = other.id, amount = otherAmount, toAccountId = account.id, toAmount = amount)
        fun ref(id: Long) = if (id == account.id) r.externalRef ?: t.refOn(id) else t.refOn(id)
        return transfer.copy(
            // The category is that of the fee, not of what this was taken for.
            fee = r.fee ?: t.fee, categoryId = r.categoryId ?: t.categoryId.takeIf { t.kind == Kind.TRANSFER },
            cardId = transfer.cardId?.takeIf { book.card(it)?.accountId == transfer.accountId },
            externalRef = ref(transfer.accountId), toExternalRef = ref(transfer.toAccountId!!),
        )
    }

    private fun payeeOf(r: StatementRow): String? = if (r.otherAccountId != null) null else r.payee?.trim()?.ifEmpty { null }
        ?: key(r.text).let { book.payee(learned[it])?.name ?: payeeByKey[it]?.name }

    private fun currency(accountId: Long?) = book.account(accountId)?.currency
    private fun Long.sign() = compareTo(0)

    private inline fun at(row: Int, block: () -> Unit) = try { block() } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("rows[$row]: ${e.message}. Nothing was saved.")
    }

    companion object {
        /** Days within which the same amount in the same account is suspicious. */
        private const val NEAR = 3

        /** What stays the same when a merchant appears again: no case, accents, punctuation or reference numbers. */
        fun key(text: String): String = Rules.withoutNumbers(Rules.words(text)).joinToString(" ")

        private fun words(text: String): Set<String> = key(text).split(' ').filterTo(HashSet()) { it.length >= 4 }
    }
}

/** What an import did or, before it is applied, would do. */
class StatementResult(
    val rows: List<RowPlan>,
    /** Ids of the saved transactions by position; empty for a preview. */
    val ids: Map<Int, Long>,
    /** The account's balance on the closing date, once the rows are in. Like the bank's, it leaves out what is pending. */
    val balance: Long,
    val pending: Long,
    /** Transactions the app has in the statement's period that no statement does. Those still pending may have been cancelled. */
    val missing: List<Txn>,
    /** To undo it with; null if nothing was saved. */
    val batchId: Long?,
)

/** What undoing an import does. [edited] are transactions that were changed since: what the import created goes all the same, while edits to others stay. */
class UndoPlan(val deleted: List<Txn>, val restored: List<Txn>, val edited: List<Long>)
