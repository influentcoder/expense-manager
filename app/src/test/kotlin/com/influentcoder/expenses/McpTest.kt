package com.influentcoder.expenses

import android.content.Context
import com.influentcoder.expenses.mcp.McpHandler
import java.net.Socket
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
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

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class McpTest {
    private lateinit var mcp: McpFixture

    @Before fun start() { mcp = McpFixture(RuntimeEnvironment.getApplication() as Context); runBlocking { mcp.repo.fixture() } }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun add(item: String) = mcp.ok("add_transactions", """{"transactions":[$item],"details":true}""").list("transactions").single()
    private fun balance(account: String) = mcp.ok("get_overview").list("accounts").first { it.s("name") == account }.s("balance")

    // --- Protocol ---

    @Test fun `rejects bad tokens, foreign origins and other methods`() {
        val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
        assertEquals(401, mcp.post(ping, token = null).first)
        assertEquals(401, mcp.post(ping, token = "wrong").first)
        assertEquals(405, mcp.post("", method = "GET").first)
        assertEquals(200, mcp.post(ping).first)
        mcp.prefs.regenerateToken().also { assertEquals(200, mcp.post(ping).first) }
        // HttpURLConnection won't send Origin, so speak raw HTTP; this also covers keep-alive.
        Socket("127.0.0.1", mcp.server.port).use { s ->
            fun status(origin: String): String {
                s.getOutputStream().write("POST /mcp HTTP/1.1\r\nOrigin: $origin\r\nAuthorization: Bearer ${mcp.prefs.mcpToken.value}\r\nContent-Length: ${ping.length}\r\n\r\n$ping".toByteArray())
                val buf = ByteArray(4096)
                return String(buf, 0, s.getInputStream().read(buf)).substringBefore("\r\n")
            }
            assertEquals("HTTP/1.1 403 Forbidden", status("https://evil.example"))
            assertEquals("HTTP/1.1 403 Forbidden", status("https://localhost.evil.example"))
            assertEquals("HTTP/1.1 200 OK", status("http://localhost:6274"))
        }
    }

    @Test fun `serves clients that open with initialize`() {
        val (status, reply) = mcp.post("""{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""")
        assertEquals(200, status)
        assertEquals("2025-06-18", reply!!.getValue("result").jsonObject.s("protocolVersion"))
        assertEquals(202 to null, mcp.post("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        val list = mcp.post("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", mapOf("MCP-Protocol-Version" to "2025-06-18")).second!!.getValue("result").jsonObject
        assertEquals(16, list.list("tools").size)
        assertNull(list["resultType"])
    }

    @Test fun `serves stateless clients and validates their headers`() {
        fun body(method: String, version: String = McpHandler.MODERN, extra: String = "") =
            """{"jsonrpc":"2.0","id":1,"method":"$method","params":{$extra"_meta":{"${McpHandler.VERSION_KEY}":"$version"}}}"""
        fun headers(method: String, version: String = McpHandler.MODERN, name: String? = null) =
            mapOf("MCP-Protocol-Version" to version, "Mcp-Method" to method) + (name?.let { mapOf("Mcp-Name" to it) } ?: emptyMap())
        fun code(r: Pair<Int, JsonObject?>) = r.first to r.second!!.getValue("error").jsonObject.s("code").toInt()

        val found = mcp.post(body("server/discover"), headers("server/discover")).second!!.getValue("result").jsonObject
        assertEquals("complete", found.s("resultType"))
        assertEquals(McpHandler.MODERN, found.getValue("supportedVersions").jsonArray[0].jsonPrimitive.content)
        assertTrue(found.s("ttlMs").toInt() >= 0)
        val call = """"name":"get_overview","arguments":{},"""
        assertEquals(200, mcp.post(body("tools/call", extra = call), headers("tools/call", name = "get_overview")).first)
        assertEquals(200, mcp.post(body("tools/call", extra = call), headers("tools/call", name = "=?base64?Z2V0X292ZXJ2aWV3?=")).first)
        assertEquals(400 to -32020, code(mcp.post(body("tools/call", extra = call), headers("tools/call", name = "query"))))
        assertEquals(400 to -32020, code(mcp.post(body("tools/list"), headers("ping"))))
        assertEquals(400 to -32022, code(mcp.post(body("tools/list", "2099-01-01"), headers("tools/list", "2099-01-01"))))
        assertEquals(404 to -32601, code(mcp.post(body("resources/list"), headers("resources/list"))))
        assertEquals(400 to -32700, code(mcp.post("not json")))
    }

    // --- Tools ---

    @Test fun `adds an expense by category name and updates the balance`() {
        val t = add("""{"amount":"12.50","category":"groceries","account":"cash","note":"Milk"}""")
        assertEquals("Food/Groceries", t.s("category"))
        assertEquals("12.50", t.s("amount"))
        assertEquals("-12.50", balance("Cash"))
        assertEquals("0.10", add("""{"amount":0.1}""").s("amount"))
        assertEquals(JsonNull, add("""{"amount":3}""")["category"])
    }

    @Test fun `converts foreign purchases and keeps a stated charge`() {
        val t = add("""{"amount":"10","currency":"usd","account":"Bank"}""")
        assertEquals("8.00" to "10.00", t.s("account_amount") to t.s("amount"))
        val u = mcp.ok("update_transactions", """{"transactions":[{"id":${t.s("id")},"account_amount":"8.35"}],"details":true}""").list("transactions").single()
        assertEquals("8.35" to "10.00", u.s("account_amount") to u.s("amount"))
        val noted = mcp.ok("update_transactions", """{"transactions":[{"id":${t.s("id")},"note":"Lunch"}],"details":true}""").list("transactions").single()
        assertEquals("a note must not undo the stated charge", "8.35", noted.s("account_amount"))
        assertEquals("-8.35", balance("Bank"))
        assertTrue("exchange rate" in mcp.fails("add_transactions", """{"transactions":[{"amount":"10","currency":"THB"}]}"""))
    }

    @Test fun `transfers between currencies move both balances`() {
        add("""{"type":"transfer","amount":"100","account":"Bank","to_account":"Yen"}""")
        assertEquals("-100.00", balance("Bank"))
        assertEquals("66000", balance("Yen"))
        val s = mcp.ok("summarize", """{"from":"2000-01-01"}""")
        assertEquals("transfers are not spending", "0.00", s.s("total"))
    }

    @Test fun `a batch with one bad item saves nothing`() {
        val error = mcp.fails("add_transactions", """{"transactions":[{"amount":"5"},{"amount":"5","category":"Nope"}]}""")
        assertTrue(error, "transactions[1]" in error && "Food/Groceries" in error)
        assertEquals("0", mcp.ok("list_transactions").s("total_matches"))
        listOf(
            """{"amount":"-5"}""", """{"amount":"0"}""", """{"amount":"1.234"}""", """{"amount":"abc"}""", """{}""", """{"amount":"5","date":"31/12/2026"}""",
            """{"amount":"5","category":"Salary"}""", """{"amount":"5","type":"transfer","to_account":"Bank","account":"Bank"}""", """{"amount":"10.5","account":"Yen"}""",
        ).forEach { mcp.fails("add_transactions", """{"transactions":[$it]}""") }
        assertEquals("0", mcp.ok("list_transactions").s("total_matches"))
    }

    @Test fun `filters, summarises and deletes`() {
        add("""{"amount":"10","category":"Food/Coffee","date":"2026-01-05"}""")
        add("""{"amount":"20","category":"Food","date":"2026-01-06","note":"Market"}""")
        add("""{"amount":"3200","category":"Transport","date":"2026-02-01","account":"Yen"}""")
        val last = add("""{"amount":"5","date":"2026-02-02"}""")
        assertEquals("2", mcp.ok("list_transactions", """{"category":"Food"}""").s("total_matches"))
        assertEquals("1", mcp.ok("list_transactions", """{"category":"none"}""").s("total_matches"))
        assertEquals("1", mcp.ok("list_transactions", """{"text":"mark"}""").s("total_matches"))
        assertEquals("2", mcp.ok("list_transactions", """{"limit":2}""").s("next_offset"))
        val groups = mcp.ok("summarize", """{"from":"2026-01-01","to":"2026-12-31"}""").list("groups").map { it.s("name") to it.s("total") }
        assertEquals(listOf("Food" to "30.00", "Transport" to "20.00", "Uncategorised" to "5.00"), groups)
        val months = mcp.ok("summarize", """{"from":"2026-01-01","to":"2026-12-31","group_by":"month"}""").list("groups").map { it.s("total") }
        assertEquals(listOf("30.00", "25.00"), months)
        mcp.fails("delete_transactions", """{"ids":[${last.s("id")},999]}""")
        assertEquals(1, mcp.ok("delete_transactions", """{"ids":[${last.s("id")}]}""").list("deleted").size)
        assertEquals("3", mcp.ok("list_transactions").s("total_matches"))
    }

    @Test fun `payees are shared, remembered and merged`() {
        val saved = mcp.ok("add_transactions", """{"transactions":[{"amount":"5","payee":" Lidl ","category":"Groceries"},{"amount":"6","payee":"LIDL"},{"amount":"7","payee":"Lidl 1234","category":"Food"}],"details":true}""").list("transactions")
        assertEquals(listOf("Lidl", "Lidl", "Lidl 1234"), saved.map { it.s("payee") })
        assertEquals("the usual category applies when none is given", "Food/Groceries", add("""{"amount":"8","payee":"lidl"}""").s("category"))
        assertEquals("an empty category means none", JsonNull, add("""{"amount":"8","payee":"lidl","category":""}""")["category"])
        assertEquals(listOf("Lidl", "Lidl 1234"), mcp.ok("list_payees", """{"text":"lid"}""").list("payees").map { it.s("name") })

        assertEquals("5", mcp.ok("rename_payee", """{"payee":"Lidl 1234","name":"Lidl"}""").s("transactions"))
        assertEquals("Aldi", mcp.ok("rename_payee", """{"payee":"lidl","name":"Aldi"}""").s("name"))
        assertEquals("5", mcp.ok("list_transactions", """{"payee":"Aldi"}""").s("total_matches"))
        assertEquals("5", mcp.ok("list_transactions", """{"text":"ald"}""").s("total_matches"))
        assertEquals(listOf("Aldi" to "34.00"), mcp.ok("summarize", """{"from":"2000-01-01","group_by":"payee"}""").list("groups").map { it.s("name") to it.s("total") })
        assertTrue("list_payees" in mcp.fails("list_transactions", """{"payee":"Lidl"}"""))

        val id = saved[0].s("id")
        fun update(fields: String) = mcp.ok("update_transactions", """{"transactions":[{"id":$id,$fields}],"details":true}""").list("transactions").single()
        assertEquals("other changes keep the payee", "Aldi", update(""""note":"x"""").s("payee"))
        assertEquals(JsonNull, update(""""payee":""""")["payee"])
        assertEquals("1", mcp.ok("list_transactions", """{"payee":"none"}""").s("total_matches"))
    }

    @Test fun `a failed batch leaves no payee behind`() {
        mcp.fails("add_transactions", """{"transactions":[{"amount":"5","payee":"Ghost"},{"amount":"-1"}]}""")
        assertEquals(0, mcp.ok("list_payees").list("payees").size)
    }

    @Test fun `query reads but cannot write`() {
        add("""{"amount":"10"}""")
        val r = mcp.ok("query", """{"sql":"SELECT kind, amount FROM txn;"}""")
        assertEquals("[[\"EXPENSE\",1000]]", r["rows"].toString())
        mcp.fails("query", """{"sql":"DELETE FROM txn"}""")
        mcp.fails("query", """{"sql":"WITH x AS (SELECT 1) DELETE FROM txn"}""")
        mcp.fails("query", """{"sql":"SELECT * FROM nope"}""")
        assertEquals("1", mcp.ok("list_transactions").s("total_matches"))
        val many = mcp.ok("query", """{"sql":"WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<600) SELECT i FROM n"}""")
        assertEquals(500 to "true", many.getValue("rows").jsonArray.size to many.s("truncated"))
    }

    @Test fun `manages accounts and categories`() {
        assertEquals("-20.00", mcp.ok("save_account", """{"name":"Card","currency":"USD","opening_balance":"-20"}""").s("balance"))
        mcp.fails("save_account", """{"name":"card"}""")
        val cat = mcp.ok("save_category", """{"name":"Bakery","parent":"Food","emoji":"🥐"}""")
        assertEquals("Food/Bakery", cat.s("category"))
        add("""{"amount":"2","category":"Bakery","account":"Bank"}""")
        mcp.ok("save_category", """{"id":${cat.s("id")},"archived":true}""")
        assertTrue("Bakery" in mcp.fails("add_transactions", """{"transactions":[{"amount":"2","category":"Bakery"}]}"""))
        assertTrue("currency can't change" in mcp.fails("save_account", """{"id":1,"currency":"USD"}"""))
    }

    /** Run with -Pserve=60 to try a real MCP client against sample data. */
    @Test fun serve() {
        val seconds = System.getProperty("serve")?.toLong() ?: return
        McpFixture(RuntimeEnvironment.getApplication(), 8765).use {
            runBlocking { it.repo.sampleData() }
            java.io.File("build/mcp-token").writeText(it.prefs.mcpToken.value)
            Thread.sleep(seconds * 1000)
        }
    }
}
