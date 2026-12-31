package com.influentcoder.expenses

import android.content.Context
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.Rule
import com.influentcoder.expenses.data.Txn
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Rules that clean up and categorise imported transactions. The shops are made up. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class RulesTest {
    private lateinit var mcp: McpFixture

    @Before fun start() {
        mcp = McpFixture(RuntimeEnvironment.getApplication() as Context)
        runBlocking { mcp.repo.fixture() }
    }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = get(key)?.jsonPrimitive?.content
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.ids(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content.toLong() }
    private fun row(date: String, amount: String, text: String, more: String = "") = """{"date":"$date","amount":"$amount","text":"$text"${if (more.isEmpty()) "" else ",$more"}}"""
    private fun import(vararg rows: String, account: String = "Bank", apply: Boolean = true) =
        mcp.ok("import_statement", """{"account":"$account","apply":$apply,"details":true,"rows":[${rows.joinToString()}]}""")
    private fun rule(fields: String, apply: Boolean = true) = mcp.ok("save_rule", """{$fields,"apply":$apply}""")
    private fun badRule(fields: String) = mcp.fails("save_rule", """{$fields,"apply":true}""")
    private fun txn(id: Long) = runBlocking { mcp.repo.txns(listOf(id)).single() }
    private fun json(id: Long) = mcp.ok("list_transactions", """{"limit":500}""").list("transactions").first { it.s("id") == "$id" }
    private fun JsonObject.what() = listOf(s("payee"), s("category"))
    private fun rules() = mcp.ok("list_rules").list("rules")

    private val council = """"text":"PAYKIOSK SERVICE","payee":"Town council","category":"Home/Utilities""""
    private val market = """"text":"mkt elmwood","payee":"Elmwood Market","category":"Food/Groceries""""

    @Test fun `an import is cleaned up and categorised`() {
        val a = rule(council).getValue("rule").jsonObject.s("id")
        rule(market)
        val r = import(row("2026-03-01", "-88.50", "PAYKIOSK SERVICE 7712345"), row("2026-03-02", "-20", "Mkt. Élmwood/PARIS"), row("2026-03-03", "-5", "OTHER"), apply = false)
        assertEquals(listOf(listOf("Town council", "Home/Utilities"), listOf("Elmwood Market", "Food/Groceries"), listOf(null, null)), r.list("rows").map { x -> x.what().map { it.takeIf { v -> v != "null" } } })
        assertEquals(listOf(a, null), listOf(r.list("rows")[0].s("rule"), r.list("rows")[2].s("rule")))
        val saved = import(row("2026-03-01", "-88.50", "PAYKIOSK SERVICE 7712345")).ids("new_ids").single()
        assertEquals("true", json(saved).s("automatic_category"))
        assertEquals("the text stays with the statement, not in the note", "", txn(saved).note)
        assertEquals("again adds nothing", "1", import(row("2026-03-01", "-88.50", "PAYKIOSK SERVICE 7712345")).s("exact_duplicate"))
    }

    @Test fun `whole words, the longest text, and only where it should`() {
        rule(""""text":"MKT","category":"Shopping"""")
        rule(market)
        rule(""""text":"MKT","category":"Travel","account":"Cash"""")
        rule(""""text":"BONUS","direction":"in","category":"Other income"""")
        fun category(text: String, amount: String = "-3", account: String = "Bank") = import(row("2026-03-01", amount, text), account = account, apply = false).list("rows").single().s("category")
        assertEquals(listOf("Food/Groceries", "Shopping", "null", "Travel"), listOf(category("MKT ELMWOOD 4"), category("CITY MKT"), category("MKTPLACE"), category("CITY MKT", account = "Cash")))
        assertEquals("Food/Groceries", category("MKT ELMWOOD", account = "Cash"))
        assertEquals(listOf("Other income", "null"), listOf(category("BONUS", "9"), category("BONUS")))
        assertEquals("an expense category doesn't fit income", "null", category("CITY MKT", "3"))
    }

    @Test fun `what is given for a row counts more`() {
        rule(council)
        val r = import(
            row("2026-03-01", "-1", "PAYKIOSK SERVICE", """"category":"Home/Rent""""),
            row("2026-03-02", "-2", "PAYKIOSK SERVICE", """"payee":"Phone company""""),
            row("2026-03-03", "-3", "PAYKIOSK SERVICE", """"other_account":"Cash""""),
        ).list("rows")
        assertEquals(listOf("Town council", "Home/Rent"), r[0].what())
        assertEquals("another payee is another bill", listOf("Phone company", "null"), r[1].what())
        assertEquals("transfer", r[2].s("type"))
        assertNull(json(r[0].s("transaction")!!.toLong()).s("automatic_category"))
    }

    @Test fun `past transactions change as previewed, but never a category set by hand`() {
        val ids = import(*(1..4).map { row("2026-03-0$it", "-$it", "MKT ELMWOOD 100$it") }.toTypedArray()).ids("new_ids")
        mcp.ok("update_transactions", """{"transactions":[{"id":${ids[1]},"category":"Travel"},{"id":${ids[2]},"category":"Groceries"}]}""")
        val p = rule(market, apply = false)
        assertEquals("a dry run saves nothing", emptyList<JsonObject>(), rules())
        assertEquals("4", p.s("would_change"))
        assertEquals(listOf(ids[1]), p.ids("kept_category_set_by_hand"))
        val change = p.list("changes").first { it.s("id") == "${ids[0]}" }
        assertEquals("Elmwood Market" to "Food/Groceries", change.getValue("payee").jsonObject.s("to") to change.getValue("category").jsonObject.s("to"))
        assertFalse("category" in p.list("changes").first { it.s("id") == "${ids[1]}" })

        assertTrue(mcp.fails("save_rule", """{$market,"apply":true,"update_past":[${ids[0]},99]}""").contains("99"))
        assertEquals("all or nothing", emptyList<JsonObject>(), rules())
        val saved = mcp.ok("save_rule", """{$market,"apply":true,"update_past":[${ids[0]},${ids[1]}]}""")
        assertEquals(ids.take(2).toSet(), saved.ids("changed_ids").toSet())
        assertEquals(listOf(listOf("Elmwood Market", "Food/Groceries"), listOf("Elmwood Market", "Travel"), listOf("null", "Food/Groceries"), listOf("null", "null")), ids.map { json(it).what() })
        assertEquals("" to "MKT ELMWOOD 1004", txn(ids[0]).note to txn(ids[3]).note)

        // What a rule set, a later one may change; what was chosen, never.
        val id = saved.getValue("rule").jsonObject.s("id")
        val r = mcp.ok("save_rule", """{"id":$id,"category":"Fun","apply":true,"update_past":"all"}""")
        assertEquals(listOf("Fun", "Travel", "Food/Groceries", "Fun"), ids.map { json(it).s("category") })
        assertEquals(setOf(ids[1], ids[2]), r.ids("kept_category_set_by_hand").toSet())
    }

    @Test fun `an import leaves what was entered by hand`() {
        rule(council)
        val ids = mcp.ok("add_transactions", """{"transactions":[{"amount":"40","date":"2026-03-01","account":"Bank","category":"Fun","note":"paykiosk"},{"amount":"41","date":"2026-03-10","account":"Bank","note":"paykiosk"}]}""").ids("ids")
        val r = import(row("2026-03-01", "-40", "PAYKIOSK SERVICE"), row("2026-03-10", "-41", "PAYKIOSK SERVICE"))
        assertEquals("2", r.s("matched"))
        assertEquals(listOf("Fun", "Home/Utilities"), ids.map { json(it).s("category") })
        assertEquals(listOf(false, true), ids.map { txn(it).autoCategory })
        mcp.ok("undo_import", """{"import_batch":${r.s("import_batch")},"apply":true}""")
        assertEquals(listOf("Fun", "null"), ids.map { json(it).s("category") })
        assertEquals("the rule keeps its payee", "Town council", rules().single().s("payee"))
    }

    @Test fun `a rule can make money back, a transfer or someone else's expense`() {
        mcp.ok("save_person", """{"name":"Anna"}""")
        mcp.ok("save_person", """{"name":"Ben"}""")
        rule(""""text":"SHOP REFUND","type":"reimbursement","category":"Shopping"""")
        rule(""""text":"ATM","type":"transfer","other_account":"Cash"""")
        rule(""""text":"DANCE STUDIO","person":"Anna"""")
        val r = import(row("2026-03-01", "12", "SHOP REFUND"), row("2026-03-02", "-50", "ATM 123 CITY"), row("2026-03-03", "-30", "DANCE STUDIO"), row("2026-03-04", "-30", "DANCE STUDIO", """"person":"Ben"""")).list("rows")
        assertEquals(listOf("reimbursement", "transfer", "expense", "expense"), r.map { it.s("type") })
        assertEquals("Shopping" to "Cash", r[0].s("category") to r[1].s("to_account"))
        assertEquals(listOf("Anna", "Ben"), r.drop(2).map { it.s("person") })
        assertEquals("the other side is that transfer", "matched", import(row("2026-03-02", "50", "ATM DEPOSIT", """"other_account":"Bank""""), account = "Cash").list("rows").single().s("status"))

        // Income that came in before the rule, unless someone chose what it is.
        val ids = mcp.ok("add_transactions", """{"transactions":[{"type":"income","amount":"7","date":"2026-01-01","account":"Bank","note":"GYM REFUND"},{"type":"income","amount":"8","date":"2026-01-02","account":"Bank","category":"Refund","note":"GYM REFUND"}]}""").ids("ids")
        val p = mcp.ok("save_rule", """{"text":"GYM REFUND","type":"reimbursement","category":"Health","apply":true,"update_past":"all"}""")
        assertEquals(listOf(ids[0]) to listOf(ids[1]), p.ids("changed_ids") to p.ids("kept_category_set_by_hand"))
        assertEquals(listOf("reimbursement" to "Health", "income" to "Refund"), ids.map { json(it).let { t -> t.s("type") to t.s("category") } })
    }

    @Test fun `a transfer rule doesn't take away a category set by hand`() {
        rule(""""text":"ATM","type":"transfer","other_account":"Cash"""")
        val ids = mcp.ok("add_transactions", """{"transactions":[{"amount":"50","date":"2026-03-02","account":"Bank","category":"Fun","note":"atm"},{"type":"income","amount":"60","date":"2026-03-12","account":"Cash","category":"Other income"}]}""").ids("ids")
        val r = import(row("2026-03-02", "-50", "ATM"), row("2026-03-12", "-60", "ATM")).list("rows")
        assertEquals(listOf("matched", "needs_decision"), r.map { it.s("status") })
        assertEquals(listOf("expense" to "Fun", "income" to "Other income"), ids.map { json(it).let { t -> t.s("type") to t.s("category") } })
    }

    @Test fun `refuses rules that make no sense`() {
        val anna = mcp.ok("save_person", """{"name":"Anna"}""").s("id")
        assertTrue("doesn't set" in badRule(""""text":"SHOP""""))
        assertTrue("word" in badRule(""""text":" * ","payee":"X""""))
        assertTrue("other end" in badRule(""""text":"SHOP","type":"transfer""""))
        assertTrue("No category" in badRule(""""text":"SHOP","direction":"out","category":${salary()}"""))
        assertTrue("income category" in runBlocking { runCatching { mcp.repo.save(com.influentcoder.expenses.data.RuleDraft(Rule(text = "SHOP", moneyIn = false, categoryId = salary().trim('"').toLong()))) }.exceptionOrNull()!!.message!! })
        assertTrue("never apply" in badRule(""""text":"SHOP","direction":"out","type":"income""""))
        rule(council)
        assertTrue("already" in badRule(""""text":"PayKiosk  service","payee":"X""""))
        rule(""""text":"PAYKIOSK SERVICE","account":"Cash","payee":"Phone company","person":"Anna"""")
        assertEquals(2, rules().size)

        // Payees and people that a rule uses follow it, and can't be deleted.
        val payee = runBlocking { mcp.repo.currentBook().payee("Town council")!!.payee.id }
        assertTrue("rule" in runBlocking { runCatching { mcp.repo.deletePayee(payee) }.exceptionOrNull()!!.message!! })
        mcp.ok("rename_payee", """{"payee":"Town council","name":"Phone company"}""")
        assertEquals(listOf("Phone company", "Phone company"), rules().map { it.s("payee") })
        assertTrue("rule" in runBlocking { runCatching { mcp.repo.deletePerson(anna!!.toLong()) }.exceptionOrNull()!!.message!! })
        mcp.ok("save_person", """{"person":"Anna","name":"Me"}""")
        assertEquals("Me", rules().firstNotNullOf { it.s("person") })
        rules().forEach { mcp.ok("delete_rule", """{"id":${it.s("id")}}""") }
        assertTrue("No rule" in mcp.fails("delete_rule", """{"id":1}"""))
    }

    private fun salary() = runBlocking { mcp.repo.currentBook().categories.first { it.name == "Salary" }.id }.let { "\"$it\"" }

    @Test fun `a correction suggests a rule`() = runBlocking {
        val repo = mcp.repo
        val id = import(row("2026-03-01", "-9", "MKT ELMWOOD 0412 88213377")).ids("new_ids").single()
        val book = repo.currentBook()
        fun category(name: String) = book.categories.first { it.name == name }.id
        suspend fun correct(t: Txn, payee: String? = null): Rule? = txn(t.id).let { old -> repo.save(Draft(t, payee)); repo.suggestRule(old, t.id) }

        assertNull("nothing learned from a note", correct(txn(id).copy(note = "x")))
        val r = correct(txn(id).copy(categoryId = category("Groceries")), "Elmwood Market")!!
        assertEquals("MKT ELMWOOD" to category("Groceries"), r.text to r.categoryId)
        val saved = repo.save(com.influentcoder.expenses.data.RuleDraft(r))
        assertNull("the rule says so already", correct(txn(id).copy(personId = null, categoryId = category("Groceries")), "Elmwood Market"))
        val other = correct(txn(id).copy(categoryId = category("Fun")))!!
        assertEquals("changes the rule there is", saved.id to category("Fun"), other.id to other.categoryId)

        val hand = repo.save(Txn(kind = com.influentcoder.expenses.data.Kind.EXPENSE, date = java.time.LocalDate.of(2026, 3, 5), accountId = 1, amount = 5, note = "Dinner"))
        assertNull("not for what was typed in", correct(txn(hand).copy(categoryId = category("Fun"))))
    }
}
