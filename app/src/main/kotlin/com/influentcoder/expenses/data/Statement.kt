package com.influentcoder.expenses.data

import java.text.Normalizer
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** A row of a bank statement. */
class StatementRow(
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
    /** The transaction this row is, when that was decided by hand. */
    val txnId: Long? = null,
    /** Decided by hand: this row matches nothing that exists. */
    val isNew: Boolean = false,
    /** Money that came back for something spent, rather than income. */
    val reimbursement: Boolean = false,
    val cardId: Long? = null,
    /** Set when it was said who it was; otherwise it is the card's holder. */
    val person: Who? = null,
) {
    /** A person, null being the user. */
    class Who(val id: Long?)
}

enum class RowStatus { ALREADY_IMPORTED, MATCHED, NEW, NEEDS_DECISION }

/** What importing a row does. [draft] is the transaction to save, if any; [candidates] are what a decision is about. */
class RowPlan(val row: StatementRow, val status: RowStatus, val draft: Draft? = null, val reason: String? = null, val candidates: List<Txn> = emptyList())

/**
 * Works out what each row of a statement is. Statements carry no usable ids, identical rows on the same day are normal,
 * and a transfer shows up on two statements, so rows are compared by amount first, then by name and date.
 */
class StatementMatcher(
    private val book: Book,
    private val account: Account,
    private val txns: List<Txn>,
    /** Rows of this account that were imported before. */
    private val lines: List<BankLine>,
    /** Payees by [key] of the text they had on earlier statements. */
    private val learned: Map<String, Long>,
    /** How much of a transaction is linked to reimbursements or expenses, by id. It can't become less than that. */
    private val tied: Map<Long, Long>,
) {
    private val payeeByKey = book.payees.associate { key(it.payee.name) to it.payee }
    private val linked = lines.mapTo(HashSet()) { it.txnId }

    fun plan(rows: List<StatementRow>): List<RowPlan> {
        val plans = arrayOfNulls<RowPlan>(rows.size)
        val imported = lines.toMutableList()
        fun open() = rows.indices.filter { plans[it] == null }
        fun takeLine(test: (BankLine) -> Boolean) = imported.find(test)?.also(imported::remove)

        for (i in open()) {
            val r = rows[i]
            if (takeLine { it.date == r.date && it.amount == r.amount && key(it.text) == key(r.text) } != null) plans[i] = RowPlan(r, RowStatus.ALREADY_IMPORTED)
        }

        val free = txns.filterTo(ArrayList()) { it.id !in linked }
        for (i in open()) at(i) {
            val r = rows[i]
            if (r.isNew) plans[i] = create(r)
            if (r.txnId == null) return@at
            require(txns.any { it.id == r.txnId }) { "No transaction with id ${r.txnId}" }
            val t = requireNotNull(free.find { it.id == r.txnId }) { "Transaction ${r.txnId} already belongs to another row of this account's statements" }
            require(ownLeg(t)?.let { it.sign() == r.amount.sign() } ?: isOtherSide(r, t)) { "Transaction ${t.id} moves money in the other direction, or in another account" }
            free.remove(t)
            plans[i] = RowPlan(r, RowStatus.MATCHED, merge(r, t))
        }
        for (i in open()) {
            val r = rows[i]
            takeLine { it.date == r.date && it.amount == r.amount }?.let { line ->
                plans[i] = RowPlan(r, RowStatus.NEEDS_DECISION, reason = "A row with this date and amount was already imported as \"${line.text}\"", candidates = txns.filter { it.id == line.txnId })
            }
        }

        // The best pairs first, so that a transaction goes to the row it fits best.
        open().flatMap { i -> free.mapNotNull { t -> fit(rows[i], t)?.takeIf { !it.conflict }?.let { Triple(i, t, it) } } }
            .sortedWith(compareBy({ it.third.score }, { it.first }, { it.second.id }))
            .forEach { (i, t, _) ->
                if (plans[i] == null && free.remove(t)) at(i) {
                    val r = rows[i]
                    plans[i] = if (abs(r.amount) < (tied[t.id] ?: 0)) RowPlan(r, RowStatus.NEEDS_DECISION, reason = "The bank's amount is less than what is linked to this transaction as reimbursed", candidates = listOf(t))
                    else RowPlan(r, RowStatus.MATCHED, merge(r, t))
                }
            }

        for (i in open()) at(i) {
            val r = rows[i]
            val conflicts = free.filter { fit(r, it)?.conflict == true }
            val otherSides = if (r.otherAccountId == null && !r.reimbursement) free.filter { mayBeOtherSide(r, it) } else emptyList()
            plans[i] = when {
                conflicts.isNotEmpty() -> RowPlan(r, RowStatus.NEEDS_DECISION, reason = "The amount matches, but the payee or the card is different", candidates = conflicts)
                otherSides.isNotEmpty() -> RowPlan(r, RowStatus.NEEDS_DECISION, reason = "May be a transfer: another account has the opposite amount", candidates = otherSides)
                else -> create(r)
            }
        }
        return plans.map { it!! }
    }

    private class Fit(val conflict: Boolean, val score: Int)

    /** Null when [t] can't be what [r] shows. */
    private fun fit(r: StatementRow, t: Txn): Fit? {
        val transfer = t.kind == Kind.TRANSFER
        if (r.otherAccountId != null && t.id in tied) return null
        val exact = when {
            r.otherAccountId != null && transfer && r.otherAccountId != t.accountId && r.otherAccountId != t.toAccountId -> return null
            isOtherSide(r, t) -> t.amount == (r.otherAmount ?: abs(r.amount).takeIf { currency(t.accountId) == account.currency } ?: return null)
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
        val named = (rowPayee != null && rowPayee.equals(payee, true)) ||
            words(r.text + " " + rowPayee.orEmpty()).any { it in words(payee.orEmpty() + " " + t.note) }
        val otherCard = r.cardId != null && t.cardId != null && r.cardId != t.cardId
        val conflict = otherCard || !named && payee != null && (rowPayee != null || r.otherAccountId != null)
        val days = abs(ChronoUnit.DAYS.between(t.date, r.date)).toInt()
        if (days > if (named || transfer || r.otherAccountId != null) 7 else 3) return null
        return Fit(conflict, (if (named) 0 else 100) + (if (exact) 0 else 50) + (if (personOf(r) == t.personId || t.cardId != null) 0 else 10) + days)
    }

    /** True when [t] is [r]'s transfer as seen, so far only, by the other account. */
    private fun isOtherSide(r: StatementRow, t: Txn): Boolean =
        t.accountId == r.otherAccountId && t.kind == (if (r.amount < 0) Kind.INCOME else Kind.EXPENSE)

    private fun mayBeOtherSide(r: StatementRow, t: Txn): Boolean =
        t.accountId != account.id && t.kind == (if (r.amount < 0) Kind.INCOME else Kind.EXPENSE) && t.amount == abs(r.amount) &&
            currency(t.accountId) == account.currency && abs(ChronoUnit.DAYS.between(t.date, r.date)) <= 3

    private fun personOf(r: StatementRow): Long? = if (r.person != null) r.person.id else book.card(r.cardId)?.personId

    private fun ownLeg(t: Txn): Long? = t.effectOn(account.id)

    private fun create(r: StatementRow): RowPlan {
        val kind = if (r.amount < 0) Kind.EXPENSE else if (r.reimbursement) Kind.REIMBURSEMENT else Kind.INCOME
        val base = Txn(kind = kind, date = r.date, accountId = account.id, amount = abs(r.amount), viaAi = true, cardId = r.cardId, personId = personOf(r))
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
        )
        val amount = abs(r.amount)
        if (t.kind != Kind.TRANSFER) return if (r.otherAccountId == null) fill(r, t.copy(amount = amount)) else Draft(transfer(r, t, t.amount.takeIf { isOtherSide(r, t) }))
        val sameCurrency = currency(t.accountId) == currency(t.toAccountId)
        require(!sameCurrency || t.amount == amount) { "Transaction ${t.id} is a transfer of a different amount" }
        return Draft(if (t.accountId == account.id) t.copy(amount = amount) else t.copy(toAmount = amount))
    }

    private fun fill(r: StatementRow, t: Txn): Draft {
        val payee = book.payee(t.payeeId)?.name ?: payeeOf(r)
        val given = r.categoryId?.takeIf { book.category(it)?.income == (t.kind == Kind.INCOME) }
        return Draft(
            t.copy(
                categoryId = t.categoryId ?: given ?: payee?.let { book.usualCategory(it, t.kind) },
                origAmount = t.origAmount ?: r.origAmount, origCurrency = t.origCurrency ?: r.origCurrency,
            ),
            payee,
        )
    }

    private fun transfer(r: StatementRow, t: Txn, known: Long?): Txn {
        val other = requireNotNull(book.account(r.otherAccountId)) { "No account with id ${r.otherAccountId}" }
        require(t.id !in tied) { "Transaction ${t.id} is linked to a reimbursement; unlink it before making it a transfer" }
        val amount = abs(r.amount)
        val otherAmount = if (other.currency == account.currency) amount else known ?: r.otherAmount
            ?: requireNotNull(book.convert(amount, account.currency, other.currency, r.date)) { "No ${account.currency}-${other.currency} exchange rate; give other_amount" }
        val transfer = if (r.amount < 0) t.copy(kind = Kind.TRANSFER, accountId = account.id, amount = amount, toAccountId = other.id, toAmount = otherAmount)
        else t.copy(kind = Kind.TRANSFER, accountId = other.id, amount = otherAmount, toAccountId = account.id, toAmount = amount)
        return transfer.copy(cardId = transfer.cardId?.takeIf { book.card(it)?.accountId == transfer.accountId })
    }

    private fun payeeOf(r: StatementRow): String? = if (r.otherAccountId != null) null else r.payee?.trim()?.ifEmpty { null }
        ?: key(r.text).let { book.payee(learned[it])?.name ?: payeeByKey[it]?.name }

    private fun currency(accountId: Long?) = book.account(accountId)?.currency
    private fun Long.sign() = compareTo(0)

    private inline fun at(row: Int, block: () -> Unit) = try { block() } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("rows[$row]: ${e.message}. Nothing was saved.")
    }

    companion object {
        private val marks = Regex("\\p{M}+")
        private val separators = Regex("[^\\p{L}\\p{N}]+")

        /** What stays the same when a merchant appears again: no case, accents, punctuation or reference numbers. */
        fun key(text: String): String {
            val all = marks.replace(Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD), "").split(separators).filter { it.isNotEmpty() }
            return all.filter { w -> w.length <= 3 || w.none(Char::isDigit) }.ifEmpty { all }.joinToString(" ")
        }

        private fun words(text: String): Set<String> = key(text).split(' ').filterTo(HashSet()) { it.length >= 4 }
    }
}

/** What an import did or, before it is applied, would do. */
class StatementResult(
    val rows: List<RowPlan>,
    /** Ids of the saved transactions by position; empty for a preview. */
    val ids: Map<Int, Long>,
    /** The account's balance on the closing date, once the rows are in. */
    val balance: Long,
    /** Transactions the app has in the statement's period that the statement doesn't. */
    val missing: List<Txn>,
)
