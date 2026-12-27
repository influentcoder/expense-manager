package com.influentcoder.expenses.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/** Amounts are stored as Long minor units (cents); these convert to and from human-readable form. */
object Money {
    /** Decimal places used by a currency: EUR 2, JPY 0, KWD 3. */
    fun digits(currency: String): Int =
        runCatching { Currency.getInstance(currency).defaultFractionDigits }.getOrDefault(2).coerceAtLeast(0)

    fun toDecimal(minor: Long, currency: String): BigDecimal = BigDecimal.valueOf(minor, digits(currency))

    /** Exact conversion; throws if [value] has more decimals than the currency allows. */
    fun toMinor(value: BigDecimal, currency: String): Long {
        val d = digits(currency)
        require(value.stripTrailingZeros().scale() <= d) { "$currency amounts have at most $d decimals, got $value" }
        require(value.abs() < MAX) { "Amount too large: $value" }
        return value.setScale(d).unscaledValue().toLong()
    }

    fun convert(minor: Long, from: String, to: String, rate: Double): Long =
        toDecimal(minor, from).multiply(BigDecimal.valueOf(rate))
            .setScale(digits(to), RoundingMode.HALF_EVEN).unscaledValue().toLong()

    fun format(minor: Long, currency: String): String = formatter(currency).format(toDecimal(minor, currency))

    fun symbol(currency: String): String =
        runCatching { Currency.getInstance(currency).getSymbol(Locale.getDefault()) }.getOrDefault(currency)

    fun isValid(code: String): Boolean = code in ALL

    /** Every currency that can be spent, i.e. without metals, test codes and the like. */
    val ALL: Set<String> by lazy {
        Currency.getAvailableCurrencies().filter { it.defaultFractionDigits >= 0 }.map { it.currencyCode }.toSortedSet()
    }

    private val MAX = BigDecimal("1e12")

    // NumberFormat is slow to build and not thread-safe, so keep one per currency per thread.
    private val cache = ThreadLocal.withInitial { HashMap<Pair<String, Locale>, NumberFormat>() }

    private fun formatter(code: String): NumberFormat = cache.get()!!.getOrPut(code to Locale.getDefault()) {
        NumberFormat.getCurrencyInstance().apply {
            if (code in ALL) currency = Currency.getInstance(code)
            minimumFractionDigits = digits(code)
            maximumFractionDigits = digits(code)
        }
    }
}
