package com.influentcoder.expenses

import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.AccountBalance
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Category
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Payee
import com.influentcoder.expenses.data.PayeeInfo
import com.influentcoder.expenses.data.Rate
import com.influentcoder.expenses.data.Rates
import com.influentcoder.expenses.ui.Entry
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class EntryTest {
    private val jan = LocalDate.of(2026, 1, 10)
    private val book = Book(
        "EUR",
        listOf("Bank" to "EUR", "Yen" to "JPY", "Baht" to "THB").mapIndexed { i, (n, c) -> AccountBalance(Account(i + 1L, n, c), 0) },
        rates = listOf(Rate("JPY", jan, 160.0), Rate("JPY", jan.plusDays(10), 200.0)),
    )

    private fun Entry.type(s: String) = apply { s.forEach { press(it, book) } }

    @Test fun `keypad respects the currency's decimals`() {
        assertEquals("12.34", Entry().type("0012.3456").amount)
        assertEquals("0.5", Entry().type(".5.").amount)
        assertEquals("12345", Entry(lastAccount = 2).type("123.45").amount)
        assertEquals(1050L, Entry().type("10.5").minor(book))
        assertNull(Entry().type("0.00").toTxn(book))
    }

    @Test fun `foreign purchase follows the rate until typed over`() {
        val e = Entry(lastAccount = 1).apply { changeCurrency("JPY", book); date = jan }.type("1600")
        assertEquals(1000L, e.toTxn(book)!!.amount)
        e.editingSecond = true
        val t = e.type("10.35").toTxn(book)!!
        assertEquals(listOf<Any?>(1035L, 1600L, "JPY"), listOf(t.amount, t.origAmount, t.origCurrency))
        // Reopening it shows exactly what was saved.
        val again = Entry(t.copy(id = 5)).apply { load(book) }
        assertEquals(t.copy(id = 5), again.toTxn(book))
    }

    @Test fun `without a rate the second amount must be typed`() {
        val e = Entry(lastAccount = 1).apply { changeKind(Kind.TRANSFER, book); changeToAccount(3) }.type("10")
        assertNull(e.toTxn(book))
        e.editingSecond = true
        assertEquals(38000L, e.type("380").toTxn(book)!!.toAmount)
    }

    @Test fun `past amounts use the rate of their day`() {
        assertEquals(1000L, book.convert(1600, "JPY", "EUR", jan.plusDays(9)))
        assertEquals(800L, book.convert(1600, "JPY", "EUR", jan.plusDays(10)))
        assertEquals("before the first known rate", 1000L, book.convert(1600, "JPY", "EUR", jan.minusYears(1)))
        assertNull(book.convert(100, "THB", "EUR", jan))
    }

    @Test fun `a payee brings its usual category but never overrides a choice`() {
        val food = Category(1, name = "Food", emoji = "")
        val fun_ = Category(2, name = "Fun", emoji = "")
        val gone = Category(3, name = "Gone", emoji = "", archived = true)
        fun payee(id: Long, name: String, category: Long?) = PayeeInfo(Payee(id, name), 1, category, null)
        val book = Book("EUR", book.balances, listOf(food, fun_, gone), payees = listOf(payee(1, "Lidl", 1), payee(2, "Cinema", 2), payee(3, "Old", 3)))
        val e = Entry(lastAccount = 1)
        e.changePayee("lidl", book)
        assertEquals(1L, e.categoryId)
        e.changePayee("Cinema", book)
        assertEquals("a guess follows the payee", 2L, e.categoryId)
        e.changePayee("Somewhere new", book)
        assertNull(e.categoryId)
        e.changePayee("Old", book)
        assertNull("archived", e.categoryId)
        e.pickCategory(2)
        e.changePayee("Lidl", book)
        assertEquals("a choice stays", 2L, e.categoryId)
        e.changeKind(Kind.INCOME, book)
        assertNull("only ever used for expenses", e.categoryId)
    }

    @Test fun `money conversion is exact`() {
        assertEquals(1999L, Money.toMinor("19.99".toBigDecimal(), "EUR"))
        assertEquals(1234L, Money.toMinor("1.234".toBigDecimal(), "KWD"))
        assertThrows(IllegalArgumentException::class.java) { Money.toMinor("1.5".toBigDecimal(), "JPY") }
    }

    @Test fun `parses rates and skips what is not money`() {
        val json = """[{"date":"2026-12-27","base":"EUR","quote":"USD","rate":1.07},{"date":"2026-12-26","base":"EUR","quote":"AAVE","rate":0.01},{"date":"2026-12-26","base":"EUR","quote":"XAU","rate":0.0003}]"""
        assertEquals(listOf(Rate("USD", jan, 1.07)), Rates.parse(json, jan))
    }
}
