package com.influentcoder.expenses

import android.content.Context
import com.influentcoder.expenses.data.Txn
import java.time.LocalDate
import kotlinx.coroutines.flow.first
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

/** Repeating imports, what is pending, and undoing. How rows are matched is in [StatementTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ImportTest {
    private lateinit var mcp: McpFixture

    @Before fun start() { mcp = McpFixture(RuntimeEnvironment.getApplication() as Context); runBlocking { mcp.repo.fixture() } }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.ids(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
    private fun JsonObject.statuses() = list("rows").map { it.s("status") }
    private fun row(date: String, amount: String, text: String, ref: String? = null, more: String = "") =
        """{"date":"2026-$date","amount":"$amount","text":"$text"${ref?.let { ""","external_ref":"$it"""" } ?: ""}${if (more.isEmpty()) "" else ",$more"}}"""
    private val pending = """"status":"pending""""
    private fun args(rows: List<String>, account: String, more: String) = """{"account":"$account","rows":[${rows.joinToString()}]$more}"""
    private fun dry(vararg rows: String, account: String = "Bank") = mcp.ok("import_statement", args(rows.toList(), account, ""))
    private fun apply(vararg rows: String, account: String = "Bank", more: String = "") = mcp.ok("import_statement", args(rows.toList(), account, ""","apply":true$more"""))
    private fun add(item: String) = mcp.ok("add_transactions", """{"transactions":[$item]}""").ids("ids").single()
    private fun update(id: String, fields: String) = mcp.ok("update_transactions", """{"transactions":[{"id":$id,$fields}]}""")
    private fun undo(batch: String) = mcp.ok("undo_import", """{"import_batch":$batch,"apply":true}""")
    private fun txns(filter: String = "") = mcp.ok("list_transactions", "{$filter}").list("transactions")
    private fun balance(account: String = "Bank") = mcp.ok("get_overview").list("accounts").first { it.s("name") == account }.s("balance")

    /** Everything there is, except for creation times. */
    private fun ledger(): Set<Txn> = runBlocking { mcp.repo.between(LocalDate.of(1, 1, 1), LocalDate.of(9999, 1, 1)).first().toSet() }

    @Test fun `importing the same file twice adds nothing the second time`() {
        val file = arrayOf(
            row("03-02", "-2.45", "TRAMWAY"), row("03-02", "-2.45", "TRAMWAY"), row("03-03", "-2.45", "TRAMWAY"), row("03-04", "-7", "Bakery 1234567", "A-1"),
            row("03-04", "-7", "Bakery 1234567", "A-2"), row("03-05", "1000", "ACME", more = """"category":"Salary""""), row("03-06", "-20", "HOTEL", "P-1", pending),
            row("03-07", "-50", "TRANSFER", more = """"other_account":"Cash""""),
        )
        val first = apply(*file)
        assertEquals("8", first.s("new"))
        val before = ledger()
        assertEquals(List(8) { "exact_duplicate" }, dry(*file).statuses())
        val again = apply(*file)
        assertEquals("0" to "8", again.s("new") to again.s("exact_duplicate"))
        assertEquals(emptyList<String>(), again.ids("new_ids"))
        assertFalse("nothing was saved, so there is nothing to undo", "import_batch" in again)
        assertEquals(before, ledger())
        assertEquals(1, mcp.ok("list_imports").list("imports").size)
    }

    @Test fun `a dry run tells new, exact and possible duplicates apart, and saves nothing`() {
        apply(row("03-05", "-10", "NOODLE BAR"), row("03-05", "-4", "KIOSK"))
        val before = ledger()
        val r = dry(row("03-05", "-10", "NOODLE BAR"), row("03-08", "-4", "CORNER"), row("03-09", "-4", "CORNER"), row("03-05", "-4.01", "KIOSK"), row("03-05", "4", "KIOSK"))
        assertEquals("the 4th day is too late, and so is another amount or direction", listOf("exact_duplicate", "possible_duplicate", "new", "new", "new"), r.statuses())
        assertEquals("4.00", r.list("rows")[1].list("candidates").single().s("amount"))
        assertEquals("another account is something else", "new", dry(row("03-05", "-10", "NOODLE BAR"), account = "Cash").statuses().single())
        assertEquals(before, ledger())
    }

    @Test fun `possible duplicates are only saved once decided, and then settled`() {
        apply(row("03-05", "-10", "NOODLE BAR"))
        val r = apply(row("03-06", "-10", "NOODLES"), row("03-06", "-3", "KIOSK"))
        assertEquals("1" to "1", r.s("new") to r.s("possible_duplicate"))
        assertEquals("possible_duplicate" to "0", r.list("problems").single().let { it.s("status") to it.s("row") })
        assertEquals(2, ledger().size)
        val decided = row("03-06", "-10", "NOODLES", more = """"transaction":"new"""")
        assertEquals("1", apply(decided, row("03-06", "-3", "KIOSK")).s("new"))
        assertEquals("the decision isn't needed again", "2", apply(row("03-06", "-10", "NOODLES"), row("03-06", "-3", "KIOSK")).s("exact_duplicate"))
    }

    @Test fun `an overlapping file doesn't ask about what it contains itself`() {
        apply(row("03-30", "-2.45", "TRAMWAY"), row("03-31", "-2.45", "TRAMWAY"))
        assertEquals(listOf("exact_duplicate", "exact_duplicate", "new"), dry(row("03-30", "-2.45", "TRAMWAY"), row("03-31", "-2.45", "TRAMWAY"), row("04-01", "-2.45", "TRAMWAY")).statuses())
    }

    @Test fun `the bank's reference decides`() {
        apply(row("03-05", "-10", "NOODLE BAR", "R1"))
        assertEquals("reworded and moved, but the same", "exact_duplicate", dry(row("03-09", "-10", "Noodle GmbH", "R1")).statuses().single())
        assertEquals("the same in all but the reference", "new", dry(row("03-05", "-10", "NOODLE BAR", "R2")).statuses().single())
        assertEquals("not unique after all", "needs_decision", dry(row("03-20", "-99", "SHOE SHOP", "R1")).statuses().single())
        assertEquals("another account has its own", "new", dry(row("05-05", "-10", "NOODLE BAR", "R1"), account = "Cash").statuses().single())
        assertTrue("more than one row" in mcp.fails("import_statement", args(listOf(row("03-06", "-1", "A", "X"), row("03-07", "-2", "B", "X")), "Bank", "")))
    }

    @Test fun `a reference is unique per account when entered by hand, too`() {
        val id = add("""{"amount":"10","date":"2026-03-05","account":"Bank","external_ref":" R1 "}""")
        assertTrue("already used in Bank by transaction $id" in mcp.fails("add_transactions", """{"transactions":[{"amount":"5","account":"Bank","external_ref":"R1"}]}"""))
        assertTrue("another of these" in mcp.fails("add_transactions", """{"transactions":[{"amount":"5","external_ref":"R2"},{"amount":"5","external_ref":"R2"}]}"""))
        add("""{"amount":"5","account":"Cash","external_ref":"R1"}""")
        val r = apply(row("03-25", "-10.50", "WHATEVER", "R1"))
        assertEquals("1" to "0", r.s("matched") to r.s("new"))
        assertEquals("10.50" to "R1", txns(""""account":"Bank"""").single().let { it.s("amount") to it.s("external_ref") })
        update(id, """"external_ref":""""")
        assertFalse("external_ref" in txns(""""account":"Bank"""").single())
    }

    @Test fun `a posted row updates the pending one`() {
        val same = row("03-05", "-10", "NOODLE BAR", more = pending)
        val withRef = row("03-05", "-40", "FUEL", "F1", pending)
        val byName = row("03-05", "-25", "HOTEL GRAND", "P7", pending)
        val r = apply(same, withRef, byName, more = ""","closing_balance":"0"""")
        assertEquals("the bank doesn't count them yet, the app does", "0.00" to "-75.00", r.s("bank_minus_app") to balance())
        assertEquals("-75.00", r.s("pending_not_in_balance"))
        val ids = r.ids("new_ids")
        assertEquals(ids.toSet(), txns(""""status":"pending"""").map { it.s("id") }.toSet())

        val posted = arrayOf(row("03-05", "-10", "NOODLE BAR"), row("03-08", "-37.20", "SHELL 0042", "F1"), row("03-14", "-25", "GRAND HOTEL VIENNA", "Q9"))
        val done = apply(*posted, more = ""","closing_balance":"-72.20"""")
        assertEquals(listOf("3", "0", "0.00"), listOf(done.s("matched"), done.s("new"), done.s("bank_minus_app")))
        assertEquals("updated, not added", ids.toSet(), txns().map { it.s("id") }.toSet())
        assertEquals(setOf("10.00", "37.20", "25.00"), txns(""""status":"posted"""").map { it.s("amount") }.toSet())
        assertEquals("both files can be repeated", listOf("3", "3"), listOf(apply(*posted), apply(same, withRef, byName)).map { it.s("exact_duplicate") })
        assertEquals("-72.20", balance())
    }

    @Test fun `a pending amount that changed without a reference is asked about`() {
        apply(row("03-05", "-50", "RESTAURANT LUNA", more = pending))
        val r = dry(row("03-07", "-58", "LUNA RESTAURANT"))
        assertEquals("needs_decision", r.statuses().single())
        val id = r.list("rows").single().list("candidates").single().s("id")
        assertEquals("1", apply(row("03-07", "-58", "LUNA RESTAURANT", more = """"transaction":$id""")).s("matched"))
        assertEquals("58.00", txns().single().s("amount"))
    }

    @Test fun `a pending transaction the bank dropped is pointed out`() {
        val gone = apply(row("03-05", "-50", "HOTEL", more = pending)).ids("new_ids").single()
        assertEquals(listOf(gone), apply(row("03-01", "-1", "A"), row("03-31", "-2", "B")).ids("in_app_but_not_on_statement"))
    }

    @Test fun `undoing an import restores the ledger`() {
        add("""{"amount":"5","date":"2026-02-01","payee":"Lidl","category":"Groceries"}""")
        val byHand = add("""{"amount":"12.50","date":"2026-03-05","account":"Bank","note":"Milk"}""")
        apply(row("03-05", "-30", "HOTEL", "P1", pending))
        val before = ledger()
        val balances = listOf(balance(), balance("Cash"))
        val file = arrayOf(row("03-06", "-12.50", "LIDL", "L1", """"payee":"Lidl""""), row("03-07", "-31", "HOTEL", "P1"), row("03-08", "-8", "ZOO", more = """"payee":"Zoo""""), row("03-09", "-100", "ATM", more = """"other_account":"Cash""""))
        val r = apply(*file)
        assertEquals("2" to "2", r.s("matched") to r.s("new"))
        val batch = r.s("import_batch")
        assertEquals(4, txns(""""import_batch":$batch""").size)

        val plan = mcp.ok("undo_import", """{"import_batch":$batch}""")
        assertEquals(listOf("false", "2", "2"), listOf(plan.s("applied"), plan.s("deleted"), plan.s("restored")))
        assertEquals("only shown so far", 5, ledger().size)
        val done = undo(batch)
        assertEquals(r.ids("new_ids").toSet(), done.ids("deleted_ids").toSet())
        assertEquals(before, ledger())
        assertEquals(balances, listOf(balance(), balance("Cash")))
        assertEquals("a payee it created goes with it", 0, mcp.ok("list_payees", """{"text":"Zoo"}""").list("payees").size)
        assertTrue("No import" in mcp.fails("undo_import", """{"import_batch":$batch,"apply":true}"""))
        val again = apply(*file)
        assertEquals("it can be imported again", "2" to "2", again.s("matched") to again.s("new"))
        assertTrue(byHand in txns(""""import_batch":${again.s("import_batch")}""").map { it.s("id") })
    }

    @Test fun `undoing keeps later edits to what was entered by hand, and names what is lost`() {
        val id = add("""{"amount":"12.50","date":"2026-03-05","account":"Bank"}""")
        val r = apply(row("03-06", "-12.50", "LIDL", "L1", """"payee":"Lidl""""), row("03-07", "-9", "ZOO"))
        update(id, """"note":"Milk","category":"Food"""")
        val created = r.ids("new_ids").single()
        update(created, """"note":"With Sam"""")
        assertEquals(setOf(id, created), undo(r.s("import_batch")).ids("edited_since_ids").toSet())
        val t = txns().single()
        assertEquals(listOf(id, "Milk", "Food"), listOf(t.s("id"), t.s("note"), t.s("category")))
        assertFalse("the reference came from the import", "external_ref" in t)
        assertEquals("null", t.s("payee"))
    }

    @Test fun `imports that build on each other are undone in turn`() {
        val pendingBatch = apply(row("03-05", "-30", "HOTEL", more = pending)).s("import_batch")
        val postedBatch = apply(row("03-06", "-30", "HOTEL")).s("import_batch")
        assertTrue("Import $postedBatch of Bank" in mcp.fails("undo_import", """{"import_batch":$pendingBatch,"apply":true}"""))
        undo(postedBatch)
        assertEquals("pending", txns().single().s("status"))
        undo(pendingBatch)
        assertEquals(0, ledger().size)

        // An expense that the other account's statement shows to be a transfer.
        val out = apply(row("04-05", "-200", "TRANSFER 12", "B1")).s("import_batch")
        val before = ledger()
        val into = apply(row("04-06", "200", "FROM ME", "C1", """"other_account":"Bank""""), account = "Cash").s("import_batch")
        assertEquals("B1" to "C1", txns().single().let { it.s("external_ref") to it.s("to_external_ref") })
        assertEquals("both references hold", listOf("1", "1"), listOf(apply(row("04-05", "-200", "TRANSFER 12", "B1")), apply(row("04-06", "200", "FROM ME", "C1"), account = "Cash")).map { it.s("exact_duplicate") })
        undo(into)
        assertEquals(before, ledger())
        undo(out)
        assertEquals("0.00" to "0.00", balance() to balance("Cash"))
    }

    @Test fun `undoing leaves money back in place, unlinked`() {
        val r = apply(row("03-05", "-100", "RESTAURANT"))
        val e = r.ids("new_ids").single()
        add("""{"type":"reimbursement","amount":"80","date":"2026-03-09","account":"Bank","category":"Restaurants","reimburses":[{"expense":$e}]}""")
        assertEquals("noted as changed since", listOf(e), undo(r.s("import_batch")).ids("edited_since_ids"))
        assertEquals("80.00" to "80.00", txns().single().let { it.s("amount") to it.s("unlinked_amount") })
    }

    @Test fun `replies are short unless asked`() {
        val r = apply(row("03-05", "-10", "NOODLE BAR"), row("03-06", "-3", "KIOSK"))
        assertFalse("rows" in r)
        assertEquals("-13.00 EUR", r.getValue("balances").jsonObject.s("Bank"))
        assertEquals(2, apply(row("03-05", "-10", "NOODLE BAR"), row("03-06", "-3", "KIOSK"), more = ""","details":true""").list("rows").size)
        val saved = mcp.ok("add_transactions", """{"transactions":[{"amount":"1"},{"amount":"2"}]}""")
        assertEquals(setOf("saved", "ids", "balances"), saved.keys)
        assertEquals("2" to 2, saved.s("saved") to saved.ids("ids").size)
    }

    @Test fun `a large file is quick and complete`() {
        val rows = (0 until 1200).map { i -> LocalDate.of(2026, 1, 1).plusDays(i / 10L).let { """{"date":"$it","amount":"-${1 + i % 7}.${10 + i % 90}","text":"SHOP ${"abcdefghij"[i % 10]}","external_ref":"X$i"}""" } }.toTypedArray()
        val r = apply(*rows)
        assertEquals("1200", r.s("new"))
        assertEquals("1200", apply(*rows).s("exact_duplicate"))
        undo(r.s("import_batch"))
        assertEquals(0, ledger().size)
    }
}
