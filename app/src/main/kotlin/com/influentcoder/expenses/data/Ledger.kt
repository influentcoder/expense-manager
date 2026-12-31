package com.influentcoder.expenses.data

import java.time.LocalDate
import java.time.YearMonth

/** What a transaction does to an account: [date] is when the bank booked it, if a statement told. */
class LedgerEntry(val txn: Txn, val date: LocalDate, val amount: Long)

/** An account over time, to compare with the bank: by the bank's dates, and without what is pending. */
class Ledger(val account: Account, private val entries: List<LedgerEntry>) {
    /** At the end of [day]. */
    fun balanceOn(day: LocalDate): Long = account.opening + entries.filter { !it.txn.pending && it.date <= day }.sumOf { it.amount }
    fun pendingOn(day: LocalDate): Long = entries.filter { it.txn.pending && it.date <= day }.sumOf { it.amount }

    /** What was transferred to the account after [day]. */
    fun paidIn(day: LocalDate, until: LocalDate): Long =
        entries.filter { !it.txn.pending && it.txn.kind == Kind.TRANSFER && it.amount > 0 && it.date > day && it.date <= until }.sumOf { it.amount }

    /** Compares [checkpoints] of this account with the ledger as it is now, the latest first. */
    fun check(checkpoints: List<Checkpoint>): List<BalanceCheck> {
        var match: Checkpoint? = null
        return checkpoints.sortedBy { it.date }.map { c ->
            val since = match
            val suspects = entries.filter { it.date <= c.date && (since == null || it.date > since.date) }.sortedWith(compareBy({ it.date }, { it.txn.id })).asReversed()
            BalanceCheck(c, balanceOn(c.date), since, suspects).also { if (it.matches) match = c }
        }.asReversed()
    }

    companion object {
        /** [booked] has the bank's dates by transaction. */
        fun of(account: Account, txns: List<Txn>, booked: Map<Long, LocalDate>) =
            Ledger(account, txns.mapNotNull { t -> t.effectOn(account.id)?.let { LedgerEntry(t, booked[t.id] ?: t.date, it) } })
    }
}

/**
 * A checkpoint next to the ledger. If they differ, the reason is among [entries], those after [since], or missing from
 * them; [since] is the last checkpoint before that matches, null if there is none.
 */
class BalanceCheck(val checkpoint: Checkpoint, val ledger: Long, val since: Checkpoint?, val entries: List<LedgerEntry>) {
    /** Positive if the bank has more. */
    val difference: Long get() = checkpoint.balance - ledger
    val matches: Boolean get() = difference == 0L
}

/**
 * The latest statement of a credit card. [billed] is what the bank said it was, if that was recorded for the day, or else
 * what the ledger says; [paid] is what was transferred to the card since. A refund lowers what is owed, but not the bill.
 */
class CardBill(val statementDate: LocalDate, val nextStatement: LocalDate, val dueDate: LocalDate?, val billed: Long, val paid: Long) {
    val left: Long get() = maxOf(0, billed - paid)
    fun isOverdue(today: LocalDate) = left > 0 && dueDate != null && dueDate < today
}

private fun YearMonth.day(n: Int): LocalDate = atDay(minOf(n, lengthOfMonth()))

/** Null if the account isn't a credit card with a statement day, or is known only from after its last statement. */
fun Ledger.bill(checkpoints: List<Checkpoint>, today: LocalDate): CardBill? {
    val day = account.statementDay?.takeIf { account.type == AccountType.CREDIT_CARD } ?: return null
    val month = YearMonth.from(today).let { if (it.day(day) <= today) it else it.minusMonths(1) }
    val date = month.day(day)
    if (account.openingDate?.let { date < it.minusDays(1) } == true) return null
    val due = account.dueDay?.let { d -> month.day(d).takeIf { it > date } ?: month.plusMonths(1).day(d) }
    val balance = checkpoints.find { it.accountId == account.id && it.date == date }?.balance ?: balanceOn(date)
    return CardBill(date, month.plusMonths(1).day(day), due, maxOf(0, -balance), paidIn(date, today))
}

/** Accounts whose opening balance is of a later day than [t], and so may include it. */
fun Book.openedAfter(t: Txn): List<Account> =
    listOfNotNull(account(t.accountId), account(t.toAccountId)).filter { a -> a.openingDate?.let { t.date < it } == true }
