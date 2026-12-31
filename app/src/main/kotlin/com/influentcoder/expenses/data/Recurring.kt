package com.influentcoder.expenses.data

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** How often something is charged, with how many days early or late it may be, and how many charges it takes to believe it. */
enum class Cadence(val label: String, private val months: Long, private val weeks: Long, val slack: Int, val least: Int) {
    WEEKLY("weekly", 0, 1, 2, 4), MONTHLY("monthly", 1, 0, 5, 3), QUARTERLY("quarterly", 3, 0, 10, 3), YEARLY("yearly", 12, 0, 10, 2);

    fun after(d: LocalDate): LocalDate = d.plusMonths(months).plusWeeks(weeks)
    fun before(d: LocalDate): LocalDate = d.minusMonths(months).minusWeeks(weeks)

    /** What [amount] comes to in a month. */
    fun perMonth(amount: Long): Long = if (weeks > 0) amount * 52 / 12 else amount / months
}

/** The charge [at] cost something else than the one before. */
class PriceChange(val at: Txn, val from: Long, val to: Long)

/** Something charged regularly by [name], such as a subscription. Amounts are in [currency], that of the purchase. */
class Recurring(val key: String, val name: String, val currency: String, val cadence: Cadence, /** Oldest first. */ val charges: List<Txn>, /** Null if it varies. */ val price: Long?, val change: PriceChange?) {
    val last: Txn get() = charges.last()
    val next: LocalDate = cadence.after(last.date)
    val latest: Long get() = last.paid

    /** Identifies the change, to remember that it was seen. */
    val changeKey: String? get() = change?.let { "$key ${it.at.id} ${it.to}" }
}

/**
 * Finds what is charged regularly and still going on. Without a list of subscriptions to go by, the evidence is a
 * payee with charges at even intervals, mostly of the same amount, and no crowd of similar ones in between.
 */
object RecurringFinder {
    /** How long a new price is news. */
    private const val NEWS_DAYS = 60L

    fun find(book: Book, txns: List<Txn>, today: LocalDate): List<Recurring> = txns.filter { it.kind == Kind.EXPENSE && it.date <= today }
        .groupBy { t -> (t.payeeId?.let { "p$it" } ?: StatementMatcher.key(t.note).ifEmpty { null }?.let { "n$it" }) to (t.origCurrency ?: book.account(t.accountId)?.currency) }
        .flatMap { (id, list) ->
            val (who, currency) = id
            if (who == null || currency == null || list.size < 2) emptyList() else inGroup(book, who, currency, list.sortedWith(compareBy({ it.date }, { it.id })), today)
        }
        .sortedBy { it.next }

    private fun inGroup(book: Book, who: String, currency: String, group: List<Txn>, today: LocalDate): List<Recurring> {
        val used = HashSet<Long>()
        val found = ArrayList<Recurring>()
        for (cadence in Cadence.entries) for (head in group.asReversed()) {
            // Charges that stopped coming aren't going on any more.
            if (cadence.after(head.date).plusDays(cadence.slack * 2L) < today) break
            if (head.id in used) continue
            val chain = chain(group, head, cadence, used)
            if (chain.size < cadence.least) continue
            val (steady, tolerance) = steadiness(chain, cadence) ?: (false to 0.0)
            val between = group.filter { it.date >= chain.first().date && it.date <= head.date && it !in chain }
            val crowd = if (steady) between.count { t -> chain.any { near(it.paid, t.paid, 0.05) } } else between.size
            if (crowd > (if (steady && cadence != Cadence.YEARLY) chain.size / 3 else 0)) continue
            // Bills of a varying amount need more to tell them from shopping.
            if (!steady && (chain.size < 4 || cadence == Cadence.WEEKLY || cadence == Cadence.YEARLY)) continue
            chain.mapTo(used) { it.id }
            val change = if (steady) change(chain, tolerance)?.takeIf { it.at.date >= today.minusDays(NEWS_DAYS) } else null
            found += Recurring("$who $currency $cadence", book.payee(head.payeeId)?.name ?: head.note, currency, cadence, chain, head.paid.takeIf { steady }, change)
        }
        return found
    }

    /** Walks back from [head], one interval at a time, for as long as there is a charge like it. */
    private fun chain(group: List<Txn>, head: Txn, cadence: Cadence, used: Set<Long>): List<Txn> {
        val chain = ArrayDeque(listOf(head))
        while (true) {
            val now = chain.first()
            val due = cadence.before(now.date)
            fun off(t: Txn) = abs(ChronoUnit.DAYS.between(t.date, due))
            val alike = if (cadence == Cadence.YEARLY) 0.5 else 1.0
            chain.addFirst(
                group.filter { it.date < now.date && it.id !in used && off(it) <= cadence.slack && near(it.paid, now.paid, alike) }
                    .minWithOrNull(compareBy({ abs(it.paid - now.paid) }, ::off)) ?: return chain,
            )
        }
    }

    /**
     * Whether the price holds between changes, and by how much it may be off without being another one: nothing, or a few
     * percent for prices in a currency that the statement doesn't give. Null if it varies.
     */
    private fun steadiness(chain: List<Txn>, cadence: Cadence): Pair<Boolean, Double>? {
        // Two yearly charges are all there is to go by; a change of price is likelier than a coincidence.
        if (cadence == Cadence.YEARLY && chain.size == 2) return true to 0.0
        return listOf(0.0, 0.04).firstOrNull { tolerance -> chain.zipWithNext().count { (a, b) -> near(a.paid, b.paid, tolerance) } * 2 >= chain.size - 1 }?.let { true to it }
    }

    private fun change(chain: List<Txn>, tolerance: Double): PriceChange? =
        chain.zipWithNext().lastOrNull { (a, b) -> !near(a.paid, b.paid, tolerance) }?.let { (a, b) -> PriceChange(b, a.paid, b.paid) }

    private fun near(a: Long, b: Long, tolerance: Double) = abs(a - b) <= minOf(a, b) * tolerance
}
