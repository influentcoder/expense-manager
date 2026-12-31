package com.influentcoder.expenses

import android.content.Context
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.StatementRow
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ReimbursementTest {
    private lateinit var mcp: McpFixture

    @Before fun start() { mcp = McpFixture(RuntimeEnvironment.getApplication() as Context); runBlocking { mcp.repo.fixture() } }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun add(item: String) = mcp.ok("add_transactions", """{"transactions":[$item],"details":true}""").list("transactions").single()
    private fun update(id: String, fields: String) = mcp.ok("update_transactions", """{"transactions":[{"id":$id,$fields}],"details":true}""").list("transactions").single()
    private fun refused(id: String, fields: String) = mcp.fails("update_transactions", """{"transactions":[{"id":$id,$fields}]}""")
    private fun expense(amount: String = "100", more: String = """"category":"Restaurants"""") = add("""{"amount":"$amount","date":"2025-11-10",$more}""").s("id")
    private fun back(amount: String, more: String, date: String = "2025-12-05") = add("""{"type":"reimbursement","amount":"$amount","date":"$date",$more}""")
    private fun month(m: Int, more: String = "") = mcp.ok("summarize", """{"from":"2025-$m-01","to":"${LocalDate.of(2025, m, 1).plusMonths(1).minusDays(1)}"$more}""")
    private fun JsonObject.figures() = listOf(s("gross"), s("reimbursed"), s("total"))
    private fun income(m: Int) = month(m, ""","type":"income"""").s("total")
    private fun balance(account: String = "Bank") = mcp.ok("get_overview").list("accounts").first { it.s("name") == account }.s("balance")

    /** The balance at the end of a day, by the same sum that is checked against a bank's. */
    private fun balanceOn(day: LocalDate) = runBlocking {
        val opening = mcp.repo.currentBook().account(1)!!.opening
        opening + mcp.repo.between(LocalDate.MIN.withYear(1), day).first().sumOf { it.effectOn(1) ?: 0 }
    }

    @Test fun `100 spent in November and 80 back in December is net 20 in November`() {
        mcp.ok("save_account", """{"id":1,"opening_balance":"1000"}""")
        val e = expense()
        assertEquals("900.00", balance())
        back("80", """"reimburses":[{"expense":$e}]""")

        assertEquals(listOf("100.00", "80.00", "20.00"), month(11).figures())
        assertEquals(listOf("Food" to "20.00"), month(11).list("groups").map { it.s("name") to it.s("total") })
        assertEquals(listOf("0.00", "0.00", "0.00"), month(12).figures())
        assertEquals("0.00" to "0.00", income(11) to income(12))
        assertEquals(90_000L, balanceOn(LocalDate.of(2025, 11, 30)))
        assertEquals(98_000L, balanceOn(LocalDate.of(2025, 12, 31)))
        assertEquals("980.00", balance())
        val statement = runBlocking { mcp.repo.importStatement(1, listOf(StatementRow(LocalDate.of(2025, 11, 10), -10_000, "X")), LocalDate.of(2025, 11, 30), apply = false) }
        assertEquals("the import's balance check agrees", 90_000L, statement.balance)
    }

    @Test fun `unlinked money back reduces its own category in its own month, and salary stays`() {
        expense()
        add("""{"type":"income","amount":"3000","date":"2025-12-01","category":"Salary"}""")
        back("30", """"category":"Restaurants"""")
        assertEquals(listOf("100.00", "0.00", "100.00"), month(11).figures())
        assertEquals(listOf("0.00", "30.00", "-30.00"), month(12).figures())
        assertEquals("3000.00", income(12))
    }

    @Test fun `several reimbursements of one expense, up to its amount`() {
        val e = expense()
        back("30", """"reimburses":[{"expense":$e}]""")
        val second = back("50", """"reimburses":[{"expense":$e,"amount":"45"}]""")
        assertEquals("5.00", second.s("unlinked_amount"))
        assertTrue("less than the 105.00 EUR reimbursed" in mcp.fails("add_transactions", """{"transactions":[{"type":"reimbursement","amount":"30","reimburses":[{"expense":$e,"amount":"30"}]}]}"""))
        val third = back("30", """"reimburses":[{"expense":$e}]""")
        assertEquals("only what was left is linked", "5.00", third.s("unlinked_amount"))
        assertTrue("paid back in full" in mcp.fails("add_transactions", """{"transactions":[{"type":"reimbursement","amount":"3","reimburses":[{"expense":$e}]}]}"""))
        assertEquals(listOf("100.00", "100.00", "0.00"), month(11).figures())
        assertEquals("the parts not linked count in December", "-10.00", month(12).s("total"))
    }

    @Test fun `one reimbursement for several expenses, never more than was received`() {
        val a = expense("60")
        val b = expense("40", """"category":"Taxi"""")
        val r = back("80", """"reimburses":[{"expense":$a},{"expense":$b}]""")
        assertEquals(listOf("60.00", "20.00"), r.list("reimburses").map { it.s("amount") })
        assertEquals("the category follows the first expense", "Food/Restaurants", r.s("category"))
        assertEquals(mapOf("Food" to "0.00", "Transport" to "20.00"), month(11).list("groups").associate { it.s("name") to it.s("total") })
        assertTrue("The reimbursement is 80.00 EUR" in refused(r.s("id"), """"reimburses":[{"expense":$a,"amount":"50"},{"expense":$b,"amount":"40"}]"""))
        assertTrue("less than the 80.00 EUR linked" in refused(r.s("id"), """"amount":"70""""))
        assertEquals("80.00", update(r.s("id"), """"reimburses":[]""").s("unlinked_amount"))
        assertEquals("100.00", month(11).s("total"))
    }

    @Test fun `a batch can pay back the same expense more than once`() {
        val e = expense()
        val saved = mcp.ok("add_transactions", """{"transactions":[{"type":"reimbursement","amount":"70","reimburses":[{"expense":$e}]},{"type":"reimbursement","amount":"70","reimburses":[{"expense":$e}]}],"details":true}""").list("transactions")
        assertEquals(listOf("0.00", "40.00"), saved.map { it.s("unlinked_amount") })
    }

    @Test fun `links keep an expense from changing into something they don't fit`() {
        val e = expense()
        val r = back("80", """"reimburses":[{"expense":$e}]""").s("id")
        assertTrue("less than the 80.00 EUR reimbursed" in refused(e, """"amount":"79""""))
        assertTrue("only an expense" in refused(e, """"type":"income","category":"Salary""""))
        assertTrue("unlink" in refused(r, """"type":"income""""))
        assertTrue("another currency" in refused(e, """"account":"Yen","amount":"20000","currency":"JPY""""))
        assertTrue("only an expense" in mcp.fails("add_transactions", """{"transactions":[{"type":"reimbursement","amount":"1","reimburses":[{"expense":$r}]}]}"""))
        assertEquals("80.00", update(e, """"amount":"80"""").s("reimbursed"))
        assertEquals("income", update(r, """"type":"income","reimburses":[]""").s("type"))
    }

    @Test fun `awaiting expenses are listed until paid back or unmarked`() {
        val e = expense(more = """"category":"Restaurants","awaiting_reimbursement":true""")
        expense("7")
        fun outstanding() = mcp.ok("list_transactions", """{"awaiting_reimbursement":true}""").let { it.list("transactions").map { t -> t.s("outstanding") } to it.s("total_outstanding") }
        assertEquals(listOf("100.00") to "100.00 EUR", outstanding())
        back("80", """"reimburses":[{"expense":$e}]""")
        assertEquals("the rest stays outstanding", listOf("20.00") to "20.00 EUR", outstanding())
        assertEquals("20.00", mcp.ok("get_overview").getValue("awaiting_reimbursement").jsonObject.s("outstanding"))
        update(e, """"awaiting_reimbursement":false""")
        assertEquals(emptyList<String>() to "0.00 EUR", outstanding())
        update(e, """"awaiting_reimbursement":true""")
        back("20", """"reimburses":[{"expense":$e}]""")
        assertEquals(emptyList<String>() to "0.00 EUR", outstanding())
        assertTrue("Only an expense" in mcp.fails("add_transactions", """{"transactions":[{"type":"income","amount":"1","awaiting_reimbursement":true}]}"""))
    }

    @Test fun `paid back in another currency, valued like the expense`() {
        // 100 EUR is 16000 JPY at the fixture's rate.
        val e = expense()
        val r = back("16000", """"account":"Yen","reimburses":[{"expense":$e}]""")
        assertEquals(listOf("100.00", "100.00", "0.00"), month(11).figures())
        assertEquals("0" to "66000", r.s("unlinked_amount") to balance("Yen"))
        // What was agreed on counts, whatever the rate says.
        update(r.s("id"), """"amount":"15500","reimburses":[{"expense":$e,"amount":"100","received":"15500"}]""")
        assertEquals("0.00", month(11).s("total"))
        assertTrue("the currency is the same" in mcp.fails("add_transactions", """{"transactions":[{"type":"reimbursement","amount":"9","reimburses":[{"expense":${expense()},"amount":"5","received":"4"}]}]}"""))
    }

    @Test fun `deleting either side unlinks, and undo brings all of it back`() {
        val e = expense()
        val r = back("80", """"reimburses":[{"expense":$e}]""").s("id")
        mcp.ok("import_statement", """{"account":"Bank","apply":true,"rows":[{"date":"2025-11-10","amount":"-100","text":"DINER"}]}""")
        val deleted = runBlocking { mcp.repo.delete(listOf(e.toLong())) }
        assertEquals("the money back now stands alone", listOf("0.00", "-80.00"), listOf(month(11).s("total"), month(12).s("total")))
        runBlocking { mcp.repo.restore(deleted) }
        assertEquals("20.00", month(11).s("total"))
        assertEquals(listOf(e.toLong()), runBlocking { mcp.repo.onStatement(LocalDate.of(2025, 11, 1), LocalDate.of(2025, 11, 30)).first() })
        runBlocking { mcp.repo.restore(mcp.repo.delete(listOf(r.toLong()))) }
        assertEquals("20.00", month(11).s("total"))
        mcp.ok("delete_transactions", """{"ids":[$r]}""")
        assertEquals("100.00", month(11).s("total"))
    }

    @Test fun `refunds are converted in bulk and only when asked`() {
        add("""{"amount":"20","date":"2025-11-10","payee":"Shoe Shop","category":"Clothes"}""")
        val ids = (1..2).map { add("""{"type":"income","amount":"10","date":"2025-12-0$it","payee":"Shoe Shop","category":"Refund"}""").s("id") }
        val balance = balance()
        assertEquals("20.00", income(12))
        val saved = mcp.ok("update_transactions", """{"transactions":[${ids.joinToString { """{"id":$it,"type":"reimbursement"}""" }}],"details":true}""").list("transactions")
        assertEquals("the payee's usual category", listOf("Shopping/Clothes", "Shopping/Clothes"), saved.map { it.s("category") })
        assertEquals(listOf("0.00", "-20.00", balance), listOf(income(12), month(12).s("total"), balance()))
    }

    @Test fun `editing a reimbursement without mentioning its links keeps them`() {
        val e = expense()
        val r = back("80", """"reimburses":[{"expense":$e}]""").s("id")
        assertEquals("80.00", update(r, """"note":"thanks"""").list("reimburses").single().s("amount"))
        runBlocking { mcp.repo.save(Draft(mcp.repo.txns(listOf(e.toLong())).single().copy(note = "x"))) }
        assertEquals("20.00", month(11).s("total"))
    }
}
