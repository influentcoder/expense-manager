package com.influentcoder.expenses

import android.content.Context
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.AccountType
import com.influentcoder.expenses.data.Ledger
import com.influentcoder.expenses.data.allocate
import com.influentcoder.expenses.data.bill
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Credit cards, transfer fees, split expenses and trips. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class FeaturesTest {
    private lateinit var mcp: McpFixture

    @Before fun start() {
        mcp = McpFixture(RuntimeEnvironment.getApplication() as Context)
        runBlocking { mcp.repo.fixture() }
    }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = get(key)?.jsonPrimitive?.content
    private fun JsonObject.o(key: String) = getValue(key).jsonObject
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.ids(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content.toLong() }
    private fun add(vararg items: String) = mcp.ok("add_transactions", """{"transactions":[${items.joinToString()}]}""").ids("ids")
    private fun badAdd(item: String) = mcp.fails("add_transactions", """{"transactions":[$item]}""")
    private fun update(id: Long, fields: String) = mcp.ok("update_transactions", """{"transactions":[{"id":$id,$fields}]}""")
    private fun json(id: Long) = mcp.ok("list_transactions", """{"limit":500}""").list("transactions").first { it.s("id") == "$id" }
    private fun balance(account: String) = mcp.ok("get_overview").list("accounts").first { it.s("name") == account }.s("balance")
    private fun groups(by: String, more: String = "") = mcp.ok("summarize", """{"from":"2026-01-01","to":"2026-12-31","group_by":"$by"$more}""").list("groups").associate { it.s("name")!! to it.s("total")!! }

    // Credit cards

    @Test fun `a card's statement, due date and what is left to pay`() {
        val today = LocalDate.of(2026, 3, 10)
        mcp.ok("save_account", """{"name":"Visa","type":"credit_card","statement_day":5,"due_day":28}""")
        add("""{"amount":"100","date":"2026-03-01","account":"Visa"}""", """{"amount":"30","date":"2026-03-05","account":"Visa"}""", """{"amount":"9","date":"2026-03-06","account":"Visa"}""",
            """{"type":"transfer","amount":"50","date":"2026-03-08","account":"Bank","to_account":"Visa"}""", """{"type":"reimbursement","amount":"20","date":"2026-03-09","account":"Visa","category":"Shopping"}""")
        fun bill(on: LocalDate = today) = runBlocking { val id = mcp.repo.currentBook().accounts.first { it.name == "Visa" }.id; mcp.repo.ledger(id).first().bill(mcp.repo.checks(id).first().map { it.checkpoint }, on)!! }
        bill().let { b ->
            assertEquals(listOf(LocalDate.of(2026, 3, 5), LocalDate.of(2026, 3, 28), LocalDate.of(2026, 4, 5)), listOf(b.statementDate, b.dueDate, b.nextStatement))
            assertEquals("a refund doesn't pay the bill", listOf(13_000L, 5_000L, 8_000L), listOf(b.billed, b.paid, b.left))
            assertTrue(!b.isOverdue(LocalDate.of(2026, 3, 28)) && b.isOverdue(LocalDate.of(2026, 3, 29)))
        }
        assertEquals("before the 5th, the statement is last month's", LocalDate.of(2026, 2, 5), bill(LocalDate.of(2026, 3, 4)).statementDate)
        mcp.ok("record_checkpoint", """{"account":"Visa","date":"2026-03-05","balance":"-131"}""")
        assertEquals("the bank knows best", 8_100L, bill().left)
        val visa = mcp.ok("get_overview").list("accounts").first { it.s("name") == "Visa" }
        assertEquals(listOf("credit_card", "69.00"), listOf(visa.s("type"), visa.s("owed")))
        assertTrue("left_to_pay" in visa.o("statement"))
        assertTrue("1 to 31" in mcp.fails("save_account", """{"name":"Amex","type":"credit_card","statement_day":32}"""))
        assertTrue("statement day" in mcp.fails("save_account", """{"name":"Amex","type":"credit_card","due_day":3}"""))
    }

    @Test fun `statement days at the end of a month`() {
        fun bill(statement: Int, due: Int, today: String) = Ledger(Account(name = "x", currency = "EUR", type = AccountType.CREDIT_CARD, statementDay = statement, dueDay = due), emptyList()).bill(emptyList(), LocalDate.parse(today))!!.let { "${it.statementDate} ${it.dueDate} ${it.nextStatement}" }
        assertEquals("2026-02-28 2026-03-25 2026-03-31", bill(31, 25, "2026-03-30"))
        assertEquals("2026-01-31 2026-02-28 2026-02-28", bill(31, 31, "2026-02-27"))
        assertEquals("2025-12-20 2026-01-10 2026-01-20", bill(20, 10, "2026-01-05"))
        assertNull(Ledger(Account(name = "x", currency = "EUR", statementDay = 5), emptyList()).bill(emptyList(), LocalDate.now()))
        val later = Account(name = "x", currency = "EUR", type = AccountType.CREDIT_CARD, statementDay = 5, openingDate = LocalDate.of(2026, 3, 8))
        assertNull("unknown before the opening balance", Ledger(later, emptyList()).bill(emptyList(), LocalDate.of(2026, 3, 9)))
    }

    // Transfer fees

    @Test fun `a transfer with a fee is one entry, and only the fee is spending`() {
        val (yen, own) = add("""{"type":"transfer","amount":"105","fee":"5","category":"Other","date":"2026-02-01","account":"Bank","to_account":"Yen"}""", """{"type":"transfer","amount":"50","fee":"1.50","date":"2026-02-02","account":"Bank","to_account":"Cash"}""")
        assertEquals("converted without the fee", "16000", json(yen).s("to_amount"))
        assertEquals(listOf("-155.00", "48.50", "66000"), listOf("Bank", "Cash", "Yen").map(::balance))
        assertEquals("the fee's category is the last one", mapOf("Other" to "6.50"), groups("category"))
        update(own, """"fee":"0"""")
        assertEquals(listOf("50.00", null), json(own).let { listOf(it.s("to_amount"), it.s("fee")) })
        assertEquals(mapOf("Other" to "5.00"), groups("category"))
        assertTrue("less than" in badAdd("""{"type":"transfer","amount":"5","fee":"5","account":"Bank","to_account":"Cash"}"""))
        assertTrue("Only a transfer" in badAdd("""{"amount":"5","fee":"1","account":"Bank"}"""))
        assertTrue("except for its fee" in badAdd("""{"type":"transfer","amount":"5","category":"Food","account":"Bank","to_account":"Cash"}"""))
    }

    @Test fun `statements of both accounts agree on a transfer with a fee`() {
        fun import(account: String, row: String) = mcp.ok("import_statement", """{"account":"$account","apply":true,"details":true,"rows":[$row]}""").list("rows").single()
        val out = import("Bank", """{"date":"2026-02-01","amount":"-50","text":"WIRE","other_account":"Cash","fee":"1.50","category":"Other"}""")
        assertEquals(listOf("new", "48.50", "1.50"), listOf(out.s("status"), out.s("to_amount"), out.s("fee")))
        assertEquals("matched", import("Cash", """{"date":"2026-02-02","amount":"48.50","text":"WIRE IN","other_account":"Bank"}""").s("status"))
        assertEquals(listOf("-50.00", "48.50"), listOf("Bank", "Cash").map(::balance))

        // Entered without the fee; the statement of the account it went to shows that less arrived.
        val id = add("""{"type":"transfer","amount":"20","date":"2026-02-10","account":"Bank","to_account":"Cash"}""").single()
        assertEquals("matched", import("Cash", """{"date":"2026-02-10","amount":"19","text":"WIRE IN 2","other_account":"Bank","transaction":$id}""").s("status"))
        assertEquals("1.00" to "19.00", json(id).let { it.s("fee") to it.s("to_amount") })
        assertEquals(mapOf("Other" to "2.50"), groups("category"))
    }

    // Splits

    @Test fun `an expense is divided across categories and people`() {
        mcp.ok("save_person", """{"name":"Anna"}""")
        val id = add("""{"amount":"100","date":"2026-02-01","account":"Bank","payee":"Hypermarket","splits":[{"amount":"60","category":"Food/Groceries"},{"amount":"30","category":"Shopping/Clothes","person":"Anna"},{"amount":"10","category":"Fun"}]}""").single()
        assertEquals("-100.00", balance("Bank"))
        assertEquals(mapOf("Food" to "60.00", "Shopping" to "30.00", "Fun" to "10.00"), groups("category"))
        assertEquals(mapOf("Me" to "70.00", "Anna" to "30.00"), groups("person"))
        assertEquals("30.00", mcp.ok("summarize", """{"from":"2026-01-01","person":"Anna"}""").s("total"))
        assertEquals(mapOf("Hypermarket" to "100.00"), groups("payee"))
        listOf(""""person":"Anna"""", """"category":"Clothes"""").forEach { assertEquals("1", mcp.ok("list_transactions", """{$it}""").s("total_matches")) }

        // Money back is shared among the parts.
        val back = add("""{"type":"reimbursement","amount":"50","date":"2026-03-01","account":"Bank","reimburses":[{"expense":$id}]}""").single()
        assertEquals(mapOf("Food" to "30.00", "Shopping" to "15.00", "Fun" to "5.00"), groups("category"))
        mcp.ok("delete_transactions", """{"ids":[$back]}""")

        fun parts() = json(id).list("splits").map { it.s("amount") }
        update(id, """"note":"x"""")
        update(id, """"amount":"50"""")
        assertEquals(listOf("30.00", "15.00", "5.00"), parts())
        assertTrue("split" in mcp.fails("update_transactions", """{"transactions":[{"id":$id,"category":"Travel"}]}"""))
        assertTrue("add up" in mcp.fails("update_transactions", """{"transactions":[{"id":$id,"splits":[{"amount":"1"},{"amount":"2"}]}]}"""))
        assertTrue("two parts" in mcp.fails("update_transactions", """{"transactions":[{"id":$id,"splits":[{"amount":"50"}]}]}"""))
        assertTrue("Only an expense" in badAdd("""{"type":"income","amount":"3","account":"Bank","splits":[{"amount":"1"},{"amount":"2"}]}"""))

        mcp.ok("save_person", """{"person":"Anna","name":"Me"}""")
        assertEquals(mapOf("Me" to "50.00"), groups("person"))
        runBlocking { mcp.repo.delete(listOf(id)).let { mcp.repo.restore(it) } }
        assertEquals("undoing a delete brings them back", listOf("30.00", "15.00", "5.00"), parts())
        update(id, """"splits":[],"category":"Travel"""")
        assertEquals(mapOf("Travel" to "50.00"), groups("category"))
    }

    @Test fun `parts are in the currency of the purchase, whatever the bank charges`() {
        val id = add("""{"amount":"1600","currency":"JPY","date":"2026-02-01","account":"Bank","payee":"Konbini","splits":[{"amount":"1000","category":"Food"},{"amount":"600","category":"Fun"}]}""").single()
        assertEquals(mapOf("Food" to "6.25", "Fun" to "3.75"), groups("category"))
        val r = mcp.ok("import_statement", """{"account":"Bank","apply":true,"rows":[{"date":"2026-02-02","amount":"-10.33","text":"KONBINI","original_amount":"1600","original_currency":"JPY"}]}""")
        assertEquals("1", r.s("matched"))
        assertEquals(listOf("1000", "600"), json(id).list("splits").map { it.s("amount") })
        assertEquals("to the cent", 1033L, groups("category").values.sumOf { it.replace(".", "").toLong() })
        assertEquals(listOf(3L, 3L, 4L), allocate(10, listOf(1, 1, 1)).sorted())
        assertEquals(listOf(-7L, -3L).sum(), allocate(-10, listOf(7, 3)).sum())
    }

    @Test fun `a pending split keeps adding up when posted with a tip, and undoing puts it back`() {
        val id = add("""{"amount":"40","date":"2026-02-01","account":"Bank","status":"pending","payee":"Bistro","splits":[{"amount":"30","category":"Food"},{"amount":"10","category":"Fun"}]}""").single()
        val r = mcp.ok("import_statement", """{"account":"Bank","apply":true,"rows":[{"date":"2026-02-02","amount":"-44","text":"BISTRO","transaction":$id}]}""")
        assertEquals(listOf("33.00", "11.00"), json(id).list("splits").map { it.s("amount") })
        mcp.ok("undo_import", """{"import_batch":${r.s("import_batch")},"apply":true}""")
        assertEquals(listOf("30.00", "10.00"), json(id).list("splits").map { it.s("amount") })
    }

    // Trips

    @Test fun `a trip adds up a holiday across categories and currencies`() {
        val flight = add("""{"amount":"200","date":"2026-01-10","account":"Bank","category":"Travel/Flights"}""").single()
        mcp.ok("save_trip", """{"name":"Japan","from":"2026-04-01","to":"2026-04-10"}""")
        val ids = add("""{"amount":"1600","currency":"JPY","date":"2026-04-02","account":"Bank","category":"Food"}""", """{"amount":"3200","date":"2026-04-03","account":"Yen","category":"Fun"}""", """{"amount":"8","date":"2026-04-11","account":"Bank","category":"Food"}""",
            """{"amount":"5","date":"2026-04-04","account":"Bank","category":"Home","trip":""}""", """{"type":"income","amount":"900","date":"2026-04-05","account":"Bank"}""")
        assertEquals("by date, unless told otherwise", listOf("Japan", "Japan", null, null, null), ids.map { json(it).s("trip") })
        update(flight, """"trip":"japan"""")
        add("""{"type":"reimbursement","amount":"50","date":"2026-05-20","account":"Bank","reimburses":[{"expense":$flight}]}""")
        val t = mcp.ok("list_trips").list("trips").single()
        assertEquals(listOf("180.00", "230.00", "50.00", "3"), listOf("total", "gross", "reimbursed", "transactions").map { t.s(it) })
        assertEquals(mapOf("EUR" to "200.00", "JPY" to "4800"), t.o("paid_by_currency").mapValues { it.value.jsonPrimitive.content })
        assertEquals(mapOf("Travel" to "150.00", "Fun" to "20.00", "Food" to "10.00"), t.o("by_category").mapValues { it.value.jsonPrimitive.content })
        assertEquals("needs no dates", "180.00", mcp.ok("summarize", """{"trip":"Japan"}""").s("total"))
        assertEquals("180.00", groups("trip")["Japan"])
        assertEquals("3", mcp.ok("list_transactions", """{"trip":"Japan"}""").s("total_matches"))

        assertTrue("already" in mcp.fails("save_trip", """{"name":"JAPAN"}"""))
        assertTrue("before" in mcp.fails("save_trip", """{"name":"X","from":"2026-02-02","to":"2026-02-01"}"""))
        assertTrue("both" in mcp.fails("save_trip", """{"name":"X","from":"2026-02-02"}"""))
        assertTrue("Japan" in badAdd("""{"amount":"1","account":"Bank","trip":"Peru"}"""))
        mcp.ok("delete_trip", """{"trip":"Japan"}""")
        assertNull(json(flight).s("trip"))
    }
}
