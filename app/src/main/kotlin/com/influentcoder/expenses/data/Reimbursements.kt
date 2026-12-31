package com.influentcoder.expenses.data

import java.math.BigInteger
import kotlin.math.min

/** Spending in a single currency. What came back counts against the expense it was for, whenever it arrived. */
class Spending(val txn: Txn, val gross: Long?, val reimbursed: Long?, val categoryId: Long? = txn.categoryId, val personId: Long? = txn.personId)

/** Totals, with the number of items left out for want of an exchange rate. */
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
 * isn't linked to an expense counts on its own, in its own category, for its own person and on its own date.
 * An expense that is split counts once for each part, and what came back is shared among them. Of a transfer, only the fee counts.
 */
fun Book.spending(txns: List<Txn>, offsets: List<Offset>, splits: List<Split>, currency: String = home): List<Spending> {
    val parts = splits.groupBy { it.txnId }
    val byExpense = offsets.groupBy { it.expenseId }
    val byReimbursement = offsets.groupBy { it.reimbursementId }
    return txns.flatMap { t ->
        when (t.kind) {
            Kind.EXPENSE -> {
                val gross = amountIn(currency, t)
                val back = amountIn(currency, t, byExpense[t.id].orEmpty().sumOf { it.amount })
                val own = parts[t.id]?.sortedBy { it.position } ?: return@flatMap listOf(Spending(t, gross, back))
                val weights = own.map { it.amount }
                val grosses = gross?.let { allocate(it, weights) }
                val backs = back?.let { allocate(it, weights) }
                own.mapIndexed { i, s -> Spending(t, grosses?.get(i), backs?.get(i), s.categoryId, s.personId) }
            }
            Kind.REIMBURSEMENT -> (t.amount - byReimbursement[t.id].orEmpty().sumOf { it.received }).takeIf { it > 0 }.let { left -> if (left == null) emptyList() else listOf(Spending(t, 0, amountIn(currency, t, left))) }
            Kind.TRANSFER -> if (t.fee == null) emptyList() else listOf(Spending(t, amountIn(currency, t, t.fee), 0))
            Kind.INCOME -> emptyList()
        }
    }
}

/** Divides [total] in proportion to [weights], to the last cent. */
fun allocate(total: Long, weights: List<Long>): List<Long> {
    if (total < 0) return allocate(-total, weights).map { -it }
    val sum = weights.sum().toBigInteger()
    var weight = 0L
    var given = 0L
    return weights.map { w ->
        weight += w
        val upTo = (total.toBigInteger() * weight.toBigInteger() * BigInteger.TWO + sum) / (sum * BigInteger.TWO)
        (upTo.toLong() - given).also { given += it }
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
