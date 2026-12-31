package com.influentcoder.expenses

import android.content.Context
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Comparing accounts with what the bank says. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class BalanceTest {
    private lateinit var mcp: McpFixture

    @Before fun start() {
        mcp = McpFixture(RuntimeEnvironment.getApplication() as Context)
        runBlocking { mcp.repo.fixture() }
        mcp.ok("save_account", """{"id":1,"opening_balance":"1000","opening_date":"2026-01-01"}""")
    }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.warnings() = this["warnings"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    private fun addAll(items: String) = mcp.ok("add_transactions", """{"transactions":[$items]}""")
    private fun add(item: String) = addAll(item).getValue("ids").jsonArray.single().jsonPrimitive.content
    private fun on(date: String, account: String = "Bank") = mcp.ok("get_balance", """{"account":"$account","date":"$date"}""")
    private fun record(date: String, balance: String, account: String = "Bank") = mcp.ok("record_checkpoint", """{"account":"$account","date":"$date","balance":"$balance"}""")
    private fun JsonObject.since() = list("transactions_since").map { it.s("id") }

    @Test fun `the balance on a date counts that whole day and nothing after`() {
        add("""{"amount":"10","date":"2026-01-01","account":"Bank"}""")
        add("""{"type":"income","amount":"500","date":"2026-01-31","account":"Bank"}""")
        add("""{"type":"transfer","amount":"200","date":"2026-02-01","account":"Bank","to_account":"Cash"}""")
        add("""{"amount":"40","date":"2026-01-15","account":"Bank","status":"pending"}""")
        assertEquals(listOf("990.00", "1490.00", "1290.00"), listOf("2026-01-01", "2026-01-31", "2026-02-01").map { on(it).s("app_balance") })
        assertEquals("200.00", on("2026-02-01", "Cash").s("app_balance"))
        assertEquals("-40.00", on("2026-01-31").s("pending_not_in_balance"))
        assertFalse("nothing recorded, nothing to compare", "bank_minus_app" in on("2026-01-31"))
    }

    @Test fun `a checkpoint shows the difference and what happened since the last match`() {
        val jan = add("""{"amount":"100","date":"2026-01-20","account":"Bank","payee":"Lidl"}""")
        assertEquals("0.00" to "true", record("2026-01-31", "900").let { it.s("bank_minus_app") to it.s("matches") })
        val feb = add("""{"amount":"50","date":"2026-02-10","account":"Bank"}""")
        val wrong = add("""{"amount":"30","date":"2026-02-28","account":"Bank"}""")
        add("""{"amount":"5","date":"2026-03-01","account":"Bank"}""")
        val r = record("2026-02-28", "823")
        assertEquals(listOf("823.00", "820.00", "3.00", "2026-01-31"), listOf(r.s("bank_balance"), r.s("app_balance"), r.s("bank_minus_app"), r.s("last_match_before")))
        assertEquals(listOf(wrong, feb), r.since())
        assertEquals("-30.00", r.list("transactions_since").first().s("amount"))
        assertEquals("the balance itself stays", "815.00", mcp.ok("get_overview").list("accounts").first().let { assertEquals("2026-02-28" to "3.00", it.s("last_checked") to it.s("bank_minus_app")); it.s("balance") })

        assertEquals("one that doesn't match is no starting point", listOf(wrong, feb), record("2026-03-01", "999").since().drop(1))
        mcp.ok("update_transactions", """{"transactions":[{"id":$wrong,"amount":"27"}]}""")
        val fixed = on("2026-02-28")
        assertEquals("true" to false, fixed.s("matches") to ("transactions_since" in fixed))

        // Something from before turns up: January no longer matches either.
        mcp.ok("delete_transactions", """{"ids":[$jan]}""")
        assertEquals(listOf("-100.00", "-100.00"), listOf(on("2026-01-31"), on("2026-02-28")).map { it.s("bank_minus_app") })
        assertFalse("last_match_before" in on("2026-02-28"))
    }

    @Test fun `recording again corrects the same day`() {
        record("2026-01-31", "1")
        assertEquals("0.00", record("2026-01-31", "1000").s("bank_minus_app"))
        assertFalse("other_checkpoints" in on("2026-01-31"))
        assertEquals(listOf("2026-01-31"), on("2026-02-28").list("other_checkpoints").map { it.s("date") })
        assertTrue("future" in mcp.fails("record_checkpoint", """{"account":"Bank","date":"${LocalDate.now().plusYears(1)}","balance":"1"}"""))
    }

    @Test fun `a card in debt is negative, and yen have no cents`() {
        mcp.ok("save_account", """{"name":"Visa","currency":"EUR"}""")
        add("""{"amount":"60.05","date":"2026-02-10","account":"Visa"}""")
        assertEquals("0.00", record("2026-02-28", "-60.05", "Visa").s("bank_minus_app"))
        assertEquals("50000", on("2026-02-28", "Yen").s("app_balance"))
    }

    @Test fun `the import's check and the balance agree, by the bank's dates`() {
        add("""{"amount":"12","date":"2026-01-31","account":"Bank","note":"Late dinner"}""")
        assertEquals("988.00", on("2026-01-31").s("app_balance"))
        val feb = """"account":"Bank","rows":[{"date":"2026-02-01","amount":"-12","text":"DINNER"},{"date":"2026-02-02","amount":"-8","text":"KIOSK"}]"""
        val r = mcp.ok("import_statement", """{$feb,"closing_balance":"980","closing_date":"2026-02-28","apply":true}""")
        assertEquals("0.00", r.s("bank_minus_app"))
        assertEquals("booked in February", "1000.00", on("2026-01-31").s("app_balance"))
        assertEquals(r.s("app_balance"), on("2026-02-28").s("app_balance"))
    }

    @Test fun `warns before the opening balance, without refusing`() {
        val r = addAll("""{"amount":"5","date":"2025-12-31","account":"Bank"},{"amount":"6","date":"2026-01-01","account":"Bank"},{"amount":"7","date":"2025-12-30","account":"Cash"}""")
        val id = r.getValue("ids").jsonArray.first().jsonPrimitive.content
        assertEquals(listOf("Transactions $id: dated before the opening balance of Bank (2026-01-01), which may already include them"), r.warnings())
        assertEquals("3", r.s("saved"))
        fun update(fields: String) = mcp.ok("update_transactions", """{"transactions":[{"id":$id,$fields}]}""").warnings().size
        assertEquals("not for every later change", listOf(0, 1, 0), listOf(update(""""note":"x""""), update(""""date":"2025-12-01""""), update(""""date":"2026-01-02"""")))
        assertEquals("the receiving side counts too", 1, addAll("""{"type":"transfer","amount":"5","date":"2025-12-31","account":"Cash","to_account":"Bank"}""").warnings().size)
        val dry = mcp.ok("import_statement", """{"account":"Bank","rows":[{"date":"2026-01-05","amount":"-1.5","text":"A"},{"date":"2025-12-05","amount":"-2.5","text":"B"}]}""")
        assertTrue(dry.warnings().single(), dry.warnings().single().startsWith("Rows 1: "))
        assertEquals(1, on("2025-12-15").warnings().size)
    }

    @Test fun `an opening balance without a date is the one before the first transaction`() {
        add("""{"amount":"5","date":"2025-06-15","account":"Cash"}""")
        assertEquals("2025-06-15", mcp.ok("save_account", """{"id":2,"opening_balance":"50"}""").s("opening_date"))
        assertEquals("2025-06-15", mcp.ok("save_account", """{"id":2,"opening_balance":"60"}""").s("opening_date"))
        assertEquals("2025-06-01", mcp.ok("save_account", """{"id":2,"opening_date":"2025-06-01"}""").s("opening_date"))
        assertEquals(LocalDate.now().toString(), mcp.ok("save_account", """{"name":"New","opening_balance":"50"}""").s("opening_date"))
        assertFalse("zero needs none", "opening_date" in mcp.ok("save_account", """{"name":"Empty"}"""))
    }
}
