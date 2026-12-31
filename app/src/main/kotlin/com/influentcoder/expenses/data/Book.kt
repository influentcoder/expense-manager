package com.influentcoder.expenses.data

import java.time.LocalDate

/** Immutable snapshot of everything except transactions: what the UI and AI tools need to interpret them. */
class Book(
    val home: String,
    val balances: List<AccountBalance> = emptyList(),
    val categories: List<Category> = emptyList(),
    rates: List<Rate> = emptyList(),
    /** Most used first. */
    val payees: List<PayeeInfo> = emptyList(),
    /** Everyone but the user. */
    val people: List<Person> = emptyList(),
    val cards: List<Card> = emptyList(),
    val rules: List<Rule> = emptyList(),
    /** The latest first. */
    val trips: List<Trip> = emptyList(),
) {
    val accounts: List<Account> = balances.map { it.account }
    val activeAccounts: List<Account> = accounts.filter { !it.archived }
    private val accountById = accounts.associateBy { it.id }
    private val categoryById = categories.associateBy { it.id }
    private val payeeById = payees.associateBy { it.payee.id }
    private val payeeByName = payees.associateBy { it.payee.name.lowercase() }
    private val children = categories.filter { !it.archived }.groupBy { it.parentId }
    private val ratesByCurrency = rates.sortedBy { it.day }.groupBy { it.currency }

    val ratesDay: LocalDate? = rates.maxOfOrNull { it.day }

    fun account(id: Long?): Account? = accountById[id]
    fun category(id: Long?): Category? = categoryById[id]
    private val personById = people.associateBy { it.id }
    private val cardById = cards.associateBy { it.id }

    /** Cards that can be paid with, in the order of their accounts. */
    val activeCards: List<Card> = cards.filter { !it.archived && accountById[it.accountId]?.archived == false }

    fun person(id: Long?): Person? = personById[id]
    fun personName(id: Long?): String = person(id)?.name ?: ME
    fun card(id: Long?): Card? = cardById[id]
    fun trip(id: Long?): Trip? = trips.find { it.id == id }

    fun payee(id: Long?): Payee? = payeeById[id]?.payee
    fun payee(name: String): PayeeInfo? = payeeByName[name.trim().lowercase()]

    /** The category last used with this payee, if it is still in use. */
    fun usualCategory(payee: String, kind: Kind): Long? = payee(payee)?.let {
        when (kind) {
            Kind.EXPENSE, Kind.REIMBURSEMENT -> it.expenseCategoryId
            Kind.INCOME -> it.incomeCategoryId
            Kind.TRANSFER -> null
        }
    }?.takeIf { category(it)?.archived == false }

    fun topLevel(income: Boolean): List<Category> = children[null].orEmpty().filter { it.income == income }
    fun subs(id: Long): List<Category> = children[id].orEmpty()
    fun topOf(id: Long?): Category? = category(id)?.let { category(it.parentId) ?: it }

    /** "Food/Groceries" */
    fun path(id: Long?): String? = category(id)?.let { c -> category(c.parentId)?.let { "${it.name}/${c.name}" } ?: c.name }

    /** Rate on the latest known day up to [day], or the earliest known one for older dates. */
    private fun perEur(currency: String, day: LocalDate): Double? {
        if (currency == "EUR") return 1.0
        val r = ratesByCurrency[currency] ?: return null
        val i = r.binarySearchBy(day) { it.day }
        return r[if (i >= 0) i else (-i - 2).coerceAtLeast(0)].perEur
    }

    fun rate(from: String, to: String, day: LocalDate): Double? {
        if (from == to) return 1.0
        return (perEur(to, day) ?: return null) / (perEur(from, day) ?: return null)
    }

    /** Null when no exchange rate is known. */
    fun convert(minor: Long, from: String, to: String, day: LocalDate): Long? {
        if (from == to) return minor
        return rate(from, to, day)?.let { Money.convert(minor, from, to, it) }
    }

    fun homeAmount(t: Txn): Long? = amountIn(home, t)
    fun amountIn(currency: String, t: Txn, amount: Long = t.amount): Long? = account(t.accountId)?.let { convert(amount, it.currency, currency, t.date) }

    fun totalBalance(day: LocalDate): Sum = Sum.of(balances.filter { !it.account.archived }) {
        convert(it.balance, it.account.currency, home, day)
    }

    companion object {
        /** What the user is called among the people. */
        const val ME = "Me"
    }
}

/** A total in home currency, with the number of items left out for want of an exchange rate. */
data class Sum(val total: Long, val unconverted: Int) {
    companion object {
        fun <T> of(items: Iterable<T>, amount: (T) -> Long?): Sum {
            var total = 0L
            var missing = 0
            for (i in items) amount(i)?.let { total += it } ?: missing++
            return Sum(total, missing)
        }
    }
}
