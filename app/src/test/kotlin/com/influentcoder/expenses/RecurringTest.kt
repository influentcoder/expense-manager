package com.influentcoder.expenses

import android.content.Context
import com.influentcoder.expenses.data.AccountBalance
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Cadence
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Payee
import com.influentcoder.expenses.data.PayeeInfo
import com.influentcoder.expenses.data.RecurringFinder
import com.influentcoder.expenses.data.Txn
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Subscriptions, and what only looks like one. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class RecurringTest {
    private val today = LocalDate.of(2026, 6, 20)
    private val book = Book("EUR", listOf(AccountBalance(Account(1, "Bank", "EUR"), 0)), payees = (1L..9L).map { PayeeInfo(Payee(it, "P$it"), 1, null, null) })
    private var id = 0L
    private fun t(date: String, cents: Long, payee: Long = 1) = Txn(id = ++id, kind = Kind.EXPENSE, date = LocalDate.parse(date), accountId = 1, amount = cents, payeeId = payee)
    private fun find(vararg txns: Txn) = RecurringFinder.find(book, txns.toList(), today)

    @Test fun `a monthly subscription, whatever the weekday`() {
        val r = find(t("2026-03-31", 999), t("2026-04-30", 999), t("2026-06-01", 999)).single()
        assertEquals(listOf("P1", Cadence.MONTHLY, 999L, LocalDate.of(2026, 7, 1), null), listOf(r.name, r.cadence, r.price, r.next, r.change))
        assertEquals("two are not enough", 0, find(t("2026-05-01", 999), t("2026-06-01", 999)).size)
    }

    @Test fun `a new price is news for two months`() {
        val old = listOf("2026-01-10", "2026-02-10", "2026-03-10", "2026-04-10")
        val c = find(*old.map { t(it, 1199) }.toTypedArray(), t("2026-05-10", 1399), t("2026-06-10", 1399)).single().change!!
        assertEquals(Triple(1199L, 1399L, LocalDate.of(2026, 5, 10)), Triple(c.from, c.to, c.at.date))
        assertNull(find(t("2026-01-10", 1199), t("2026-02-10", 1399), t("2026-03-10", 1399), t("2026-04-10", 1399), t("2026-05-10", 1399), t("2026-06-10", 1399)).single().change)
        assertEquals("even a small one", 99_500L, find(t("2026-04-01", 98_000), t("2026-05-01", 98_000), t("2026-06-01", 99_500)).single().change!!.to)
    }

    @Test fun `exchange rates and varying bills are no new prices`() {
        val converted = find(t("2026-02-10", 1300), t("2026-03-10", 1322), t("2026-04-10", 1310), t("2026-05-10", 1290), t("2026-06-10", 1331)).single()
        assertNull(converted.change)
        val bill = find(t("2026-02-10", 8000), t("2026-03-10", 9900), t("2026-04-10", 7100), t("2026-05-10", 8800), t("2026-06-10", 9700)).single()
        assertEquals(null to null, bill.price to bill.change)
    }

    @Test fun `weekly, quarterly and yearly`() {
        assertEquals(Cadence.WEEKLY, find(t("2026-05-28", 1500), t("2026-06-04", 1500), t("2026-06-11", 1500), t("2026-06-18", 1500)).single().cadence)
        assertEquals(Cadence.QUARTERLY, find(t("2025-12-15", 4500), t("2026-03-15", 4500), t("2026-06-15", 4500)).single().cadence)
        val yearly = find(t("2025-06-12", 5900), t("2026-06-14", 6900)).single()
        assertEquals(Cadence.YEARLY to 6900L, yearly.cadence to yearly.change!!.to)
    }

    @Test fun `shopping isn't a subscription`() {
        val groceries = (0L..25L).map { Txn(id = ++id, kind = Kind.EXPENSE, date = today.minusDays(it * 5), accountId = 1, amount = 3000 + it * 517 % 4000, payeeId = 2) }
        val coffee = (0L..90L).filter { it % 7 !in listOf(0L, 3L) }.map { Txn(id = ++id, kind = Kind.EXPENSE, date = today.minusDays(it), accountId = 1, amount = 380, payeeId = 3) }
        assertEquals(emptyList<String>(), find(*(groceries + coffee).toTypedArray()).map { "${it.name} ${it.cadence}" })
        assertEquals("cancelled", 0, find(t("2026-01-10", 999), t("2026-02-10", 999), t("2026-03-10", 999)).size)
    }

    @Test fun `two subscriptions with one payee, next to other purchases`() {
        val r = find(t("2026-04-03", 299), t("2026-05-03", 299), t("2026-06-03", 299), t("2026-04-15", 1099), t("2026-05-15", 1099), t("2026-06-15", 1099), t("2026-05-22", 4999))
        assertEquals(listOf(299L, 1099L), r.map { it.price }.sortedBy { it })
    }

    @Test fun `an import reports a new price`() = McpFixture(RuntimeEnvironment.getApplication() as Context).use { mcp ->
        runBlocking { mcp.repo.fixture() }
        val now = LocalDate.now()
        fun import(back: Long, amount: String) = mcp.ok("import_statement", """{"account":"Bank","apply":true,"rows":[{"date":"${now.minusMonths(back)}","amount":"-$amount","text":"STREAMFLIX","payee":"Streamflix"}]}""")
        listOf(3L, 2L, 1L).forEach { assertFalse("price_changes" in import(it, "11.99")) }
        val news = import(0, "13.99").getValue("price_changes").jsonArray.single().jsonObject.getValue("price_change").jsonObject
        assertEquals("11.99" to "13.99", news.getValue("from").jsonPrimitive.content to news.getValue("to").jsonPrimitive.content)
        assertEquals("13.99", mcp.ok("list_recurring").getValue("per_month").jsonPrimitive.content)
        runBlocking {
            val r = mcp.repo.newPrices().first().single()
            mcp.prefs.seenPrices.set(r.changeKey!!)
            assertEquals(0 to 1, mcp.repo.newPrices().first().size to mcp.repo.recurring().first().size)
            mcp.prefs.notRecurring.set(r.key)
            assertEquals(0, mcp.repo.recurring().first().size)
        }
    }
}
