package com.influentcoder.expenses

import android.content.Context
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
class StatementTest {
    private lateinit var mcp: McpFixture

    @Before fun start() { mcp = McpFixture(RuntimeEnvironment.getApplication() as Context); runBlocking { mcp.repo.fixture() } }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.statuses() = list("rows").map { it.s("status") }
    private fun add(item: String) = mcp.ok("add_transactions", """{"transactions":[$item],"details":true}""").list("transactions").single().s("id")
    private fun all() = mcp.ok("list_transactions").list("transactions")
    private fun row(date: String, amount: String, text: String, more: String = "") = """{"date":"2026-03-$date","amount":"$amount","text":"$text"${if (more.isEmpty()) "" else ",$more"}}"""
    private fun args(rows: List<String>, account: String, more: String) = """{"account":"$account","rows":[${rows.joinToString()}]$more}"""
    private fun preview(vararg rows: String, account: String = "Bank", more: String = "") = mcp.ok("import_statement", args(rows.toList(), account, more))
    private fun apply(vararg rows: String, account: String = "Bank", more: String = "") = preview(*rows, account = account, more = "$more,\"apply\":true,\"details\":true")
    private fun spent() = mcp.ok("summarize", """{"from":"2026-01-01","to":"2026-12-31"}""").s("total")

    @Test fun `a preview saves nothing and importing twice adds nothing`() {
        val rows = arrayOf(
            row("02", "-2.45", "TRAMWAY"), row("02", "-2.45", "TRAMWAY"), row("03", "-7", "Bäcker 1234567", """"payee":"Baker","category":"Food""""),
            row("04", "1000", "ACME PTE", """"payee":"Acme","category":"Salary""""),
        )
        assertEquals("4", preview(*rows).s("new"))
        assertEquals(0, all().size)
        val done = apply(*rows, more = ""","closing_balance":"980"""")
        assertEquals("988.10" to "-8.10", done.s("app_balance") to done.s("bank_minus_app"))
        val again = apply(*rows, row("02", "-2.45", "TRAMWAY"))
        assertEquals("identical rows are counted, not merged", "4" to "1", again.s("exact_duplicate") to again.s("new"))
        assertEquals(5, all().size)
    }

    @Test fun `matches what was entered by hand and keeps it`() {
        val shop = add("""{"amount":"12.50","date":"2026-03-05","category":"Groceries","note":"Milk"}""")
        val far = add("""{"amount":"12.50","date":"2026-02-20","category":"Fun"}""")
        val r = apply(row("06", "-12.50", "LIDL SAGT DANKE", """"payee":"Lidl""""), more = ""","closing_date":"2026-03-31"""")
        assertEquals("matched", r.statuses().single())
        val t = all().first { it.s("id") == shop }
        assertEquals(listOf("2026-03-05", "Lidl", "Food/Groceries", "Milk"), listOf(t.s("date"), t.s("payee"), t.s("category"), t.s("note")))
        assertTrue(far in all().map { it.s("id") })
        assertEquals("the payee is learned, with its category", "Lidl" to "Food/Groceries", preview(row("20", "-3", "Lidl sagt danke 99887")).list("rows").single().let { it.s("payee") to it.s("category") })
    }

    @Test fun `equal amounts go to the row they fit best`() {
        val b = add("""{"amount":"10","date":"2026-03-05","payee":"Harbour Books"}""")
        val a = add("""{"amount":"10","date":"2026-03-05","note":"small museum"}""")
        val rows = preview(row("05", "-10", "PETIT MUSEUM"), row("05", "-10", "HARBOUR BOOKS")).list("rows")
        assertEquals(listOf(a, b), rows.map { it.s("transaction") })
    }

    @Test fun `asks when the payee is different, then takes the answer`() {
        val id = add("""{"amount":"10","date":"2026-03-05","payee":"Aldi"}""")
        val row = row("05", "-10", "CINEMA", """"payee":"Cinema"""")
        val r = apply(row, row("06", "-4", "KIOSK"))
        assertEquals(listOf("possible_duplicate", "new"), r.statuses())
        assertEquals(id, r.list("rows")[0].list("candidates").single().s("id"))
        assertEquals("the rest was saved", 2, all().size)
        val answer = row.dropLast(1) + ""","transaction":$id}"""
        assertEquals("1" to "1", apply(answer, row("06", "-4", "KIOSK")).let { it.s("matched") to it.s("exact_duplicate") })
        assertTrue("already belongs" in mcp.fails("import_statement", args(listOf(row("09", "-10", "X", """"transaction":$id""")), "Bank", "")))
    }

    @Test fun `a differently worded copy of an imported row is not added silently`() {
        apply(row("05", "-10", "PAY NOODLE BAR"))
        assertEquals("possible_duplicate", preview(row("05", "-10", "Noodle Bar")).statuses().single())
        assertEquals("new", preview(row("05", "-10", "Noodle Bar", """"transaction":"new"""")).statuses().single())
    }

    @Test fun `the bank's amount replaces an estimate in another currency`() {
        val id = add("""{"amount":"100","currency":"USD","date":"2026-03-05","payee":"Diner"}""")
        apply(row("06", "-81.37", "DINER NYC", """"original_amount":"100","original_currency":"USD""""))
        val t = all().single()
        assertEquals(listOf(id, "100.00", "81.37"), listOf(t.s("id"), t.s("amount"), t.s("account_amount")))
        assertEquals("new", preview(row("06", "-81", "DINER NYC", """"original_amount":"99","original_currency":"USD"""")).statuses().single())
    }

    @Test fun `a transfer on two statements is one transfer and no expense`() {
        apply(row("05", "-200", "TRANSFER 12", """"other_account":"Cash""""))
        val other = apply(row("06", "200", "Payment from ME"), account = "Cash", more = ""","closing_balance":"200"""")
        assertEquals("matched" to "0.00", other.statuses().single() to other.s("bank_minus_app"))
        assertEquals("transfer", all().single().s("type"))
        assertEquals("0.00", spent())
    }

    @Test fun `an exchange between currencies takes each amount from its own statement`() {
        apply(row("05", "-100", "Exchanged to JPY", """"other_account":"Yen""""))
        apply(row("05", "15700", "Exchanged to JPY", """"other_account":"Bank","other_amount":"100""""), account = "Yen")
        val t = all().single()
        assertEquals("100.00" to "15700", t.s("amount") to t.s("to_amount"))
        assertEquals("0.00", spent())
    }

    @Test fun `an expense already recorded becomes the transfer it was`() {
        apply(row("05", "-200", "TRANSFER 12"))
        assertEquals("200.00", spent())
        val income = row("06", "200", "Payment from ME")
        val hint = preview(income, account = "Cash")
        assertEquals("needs_decision", hint.statuses().single())
        apply(income.dropLast(1) + ""","other_account":"Bank"}""", account = "Cash")
        val t = all().single()
        assertEquals(listOf("transfer", "Bank", "Cash"), listOf(t.s("type"), t.s("account"), t.s("to_account")))
        assertEquals("0.00", spent())
        assertEquals("both statements stay imported", "1", apply(row("05", "-200", "TRANSFER 12")).s("exact_duplicate"))
    }

    @Test fun `reports what the bank does not have`() {
        val id = add("""{"amount":"5","date":"2026-03-10"}""")
        add("""{"amount":"5","date":"2026-04-10"}""")
        val r = preview(row("01", "-1", "A"), row("31", "-1", "B"))
        assertEquals(listOf(id), r.list("in_app_but_not_on_statement").map { it.s("id") })
        assertTrue("rows[1]" in mcp.fails("import_statement", args(listOf(row("01", "-1", "A"), row("01", "0", "B")), "Bank", "")))
    }

    @Test fun `money back is matched, and only marked rows become new money back`() {
        val expense = add("""{"amount":"100","date":"2026-03-01","category":"Restaurants"}""")
        val back = add("""{"type":"reimbursement","amount":"80","date":"2026-03-09","reimburses":[{"expense":$expense}]}""")
        val r = apply(row("10", "80", "ALEX"), row("11", "15", "SHOP REFUND", """"type":"reimbursement","category":"Clothes""""), row("12", "7", "SOMEONE"))
        assertEquals(listOf("matched", "new", "new"), r.statuses())
        assertEquals(back, r.list("rows")[0].s("transaction"))
        assertEquals(listOf("reimbursement", "reimbursement", "income"), r.list("rows").map { it.s("type") })
        assertTrue("money in" in mcp.fails("import_statement", args(listOf(row("11", "-15", "X", """"type":"reimbursement"""")), "Bank", "")))
        assertTrue("unlink" in mcp.fails("import_statement", args(listOf(row("01", "-100", "X", """"other_account":"Cash","transaction":$expense""")), "Bank", "")))
    }

    @Test fun `the bank's amount can't undercut what was paid back`() {
        val expense = add("""{"amount":"100","currency":"USD","date":"2026-03-05"}""")
        add("""{"type":"reimbursement","amount":"80","date":"2026-03-09","reimburses":[{"expense":$expense}]}""")
        assertEquals("needs_decision", apply(row("06", "-79.50", "DINER")).statuses().single())
    }

    @Test fun `deleting a transaction lets the statement bring it back`() {
        val id = apply(row("05", "-10", "KIOSK")).list("rows").single().s("transaction")
        mcp.ok("delete_transactions", """{"ids":[$id]}""")
        assertEquals("new", preview(row("05", "-10", "KIOSK")).statuses().single())
    }
}
