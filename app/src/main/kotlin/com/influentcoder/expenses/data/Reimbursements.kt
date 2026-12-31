package com.influentcoder.expenses.data

import kotlin.math.min

/** Spending in home currency. What came back counts against the expense it was for, whenever it arrived. */
class Spending(val txn: Txn, val gross: Long?, val reimbursed: Long?)

/** Totals in home currency, with the number of items left out for want of an exchange rate. */
data class SpendingSum(val gross: Long, val reimbursed: Long, val unconverted: Int) {
    val net: Long get() = gross - reimbursed

    companion object {
        fun of(items: Iterable<Spending>): SpendingSum {
            val (known, unknown) = items.partition { it.gross != null && it.reimbursed != null }
            return SpendingSum(known.sumOf { it.gross!! }, known.sumOf { it.reimbursed!! }, unknown.size)
        }
    }
}

/**
 * The spending of the period [txns] cover; the only definition of it, for the UI and the AI tools alike.
 * [offsets] must include those from reimbursements outside the period. The part of a reimbursement that
 * isn't linked to an expense counts on its own, in its own category and on its own date.
 */
fun Book.spending(txns: List<Txn>, offsets: List<Offset>): List<Spending> {
    val byExpense = offsets.groupBy { it.expenseId }
    val byReimbursement = offsets.groupBy { it.reimbursementId }
    fun home(t: Txn, amount: Long) = account(t.accountId)?.let { convert(amount, it.currency, home, t.date) }
    return txns.mapNotNull { t ->
        when (t.kind) {
            Kind.EXPENSE -> Spending(t, home(t, t.amount), home(t, byExpense[t.id].orEmpty().sumOf { it.amount }))
            Kind.REIMBURSEMENT -> (t.amount - byReimbursement[t.id].orEmpty().sumOf { it.received }).takeIf { it > 0 }?.let { Spending(t, 0, home(t, it)) }
            Kind.INCOME, Kind.TRANSFER -> null
        }
    }
}

/** What is still to come back for an expense, leaving aside what the reimbursement [except] contributes. */
fun List<Offset>.outstanding(expense: Txn, except: Long? = null): Long =
    expense.amount - filter { it.expenseId == expense.id && it.reimbursementId != except }.sumOf { it.amount }

/**
 * Links [reimbursement], of which [left] is not linked yet, to an expense with [outstanding] still to come back.
 * Covers as much as possible unless [amount], in the expense's currency, or [received], in the other, say otherwise.
 */
fun Book.offset(reimbursement: Txn, expense: Txn, left: Long, outstanding: Long, amount: Long? = null, received: Long? = null): Offset {
    val from = account(reimbursement.accountId)!!.currency
    val to = requireNotNull(account(expense.accountId)) { "No account with id ${expense.accountId}" }.currency
    fun convert(minor: Long, a: String, b: String) =
        requireNotNull(convert(minor, a, b, reimbursement.date)) { "No $a-$b exchange rate; give both amount and received" }
    if (from == to) {
        val same = amount ?: received ?: min(left, outstanding)
        return Offset(reimbursement.id, expense.id, received ?: same, same)
    }
    val covered = amount ?: min(convert(received ?: left, from, to), outstanding)
    // Converting back and forth can lose a cent; when everything received is used up, say exactly that.
    val used = received ?: if (amount == null && covered == convert(left, from, to)) left else min(convert(covered, to, from), left)
    return Offset(reimbursement.id, expense.id, used, covered)
}
