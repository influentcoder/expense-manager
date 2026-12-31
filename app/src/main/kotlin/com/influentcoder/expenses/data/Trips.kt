package com.influentcoder.expenses.data

import java.time.LocalDate

/** The trip that a day falls in; the one that started last, if there are several. */
fun Book.tripOn(day: LocalDate): Trip? =
    trips.filter { it.startDate != null && it.endDate != null && day >= it.startDate && day <= it.endDate }.maxByOrNull { it.startDate!! }

/** What a trip cost. [currencies] is what was paid in each currency, before anything came back, the largest in home currency first. */
class TripCost(val items: List<Spending>, val total: SpendingSum, val currencies: List<Pair<String, Long>>)

fun Book.costOf(txns: List<Txn>, offsets: List<Offset>, splits: List<Split>): TripCost {
    val items = spending(txns, offsets, splits)
    val paid = txns.mapNotNull { t ->
        val own = account(t.accountId)?.currency ?: return@mapNotNull null
        when (t.kind) {
            Kind.EXPENSE -> Triple(t.origCurrency ?: own, t.origAmount ?: t.amount, homeAmount(t) ?: 0)
            Kind.TRANSFER -> t.fee?.let { Triple(own, it, amountIn(home, t, it) ?: 0) }
            else -> null
        }
    }.groupBy { it.first }.toList().sortedByDescending { (_, list) -> list.sumOf { it.third } }
    return TripCost(items, SpendingSum.of(items), paid.map { (currency, list) -> currency to list.sumOf { it.second } })
}
