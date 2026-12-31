package com.influentcoder.expenses

import android.content.Context
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.NameInNotes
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class PeopleTest {
    private lateinit var mcp: McpFixture

    @Before fun start() { mcp = McpFixture(RuntimeEnvironment.getApplication() as Context); runBlocking { mcp.repo.fixture() } }
    @After fun stop() = mcp.close()

    private fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.has(key: String) = key in this
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun add(item: String) = mcp.ok("add_transactions", """{"transactions":[$item],"details":true}""").list("transactions").single()
    private fun update(id: String, fields: String) = mcp.ok("update_transactions", """{"transactions":[{"id":$id,$fields}],"details":true}""").list("transactions").single()
    private fun list(filter: String) = mcp.ok("list_transactions", "{$filter}").list("transactions")
    private fun november(more: String) = mcp.ok("summarize", """{"from":"2026-11-01","to":"2026-11-30",$more}""")
    private fun JsonObject.groups() = list("groups").associate { it.s("name") to it.s("total") }
    private fun all(): List<Txn> = runBlocking { mcp.repo.between(LocalDate.of(1, 1, 1), LocalDate.of(9999, 1, 1)).first() }

    /** One credit card account, in another currency than home, with a card for the user and a supplementary one for Anna. */
    private fun cards() {
        mcp.ok("save_account", """{"name":"Visa bill","currency":"EUR"}""")
        mcp.ok("save_person", """{"name":"Anna"}""")
        mcp.ok("save_card", """{"label":"My Visa","account":"Visa bill","last4":"1111"}""")
        mcp.ok("save_card", """{"label":"Anna's Visa","account":"Visa bill","person":"Anna","last4":"2222"}""")
    }

    @Test fun `two cards share one balance and the people add up to the statement`() {
        cards()
        val rows = listOf("03" to "-60.10" to "1111", "05" to "-25.35" to "2222", "09" to "-14.55" to "2222", "12" to "10" to "2222", "20" to "-7.05" to "1111")
            .joinToString { (r, card) -> """{"date":"2026-11-${r.first}","amount":"${r.second}","text":"SHOP ${r.first}","card":"$card"${if (r.second == "10") ""","type":"reimbursement"""" else ""}}""" }
        val done = mcp.ok("import_statement", """{"account":"Visa bill","rows":[$rows],"closing_balance":"-97.05","closing_date":"2026-11-30","apply":true}""")
        assertEquals("the statement's total", "0.00", done.s("bank_minus_app"))

        val accounts = mcp.ok("get_overview").list("accounts").filter { it.s("name") == "Visa bill" }
        assertEquals("one account, one balance", listOf("-97.05"), accounts.map { it.s("balance") })
        val people = november(""""account":"Visa bill","group_by":"person"""")
        assertEquals("EUR" to "97.05", people.s("currency") to people.s("total"))
        assertEquals(mapOf("Me" to "67.15", "Anna" to "29.90"), people.groups())
        assertEquals(97.05.toBigDecimal(), people.groups().values.sumOf { it.toBigDecimal() })
        assertEquals(mapOf("My Visa" to "67.15", "Anna's Visa" to "29.90"), november(""""account":"Visa bill","group_by":"card"""").groups())
        assertEquals("29.90", november(""""account":"Visa bill","person":"Anna"""").s("total"))
        assertEquals(3 to 2, list(""""person":"anna"""").size to list(""""person":"Me"""").size)
        assertEquals("import again: nothing new", "5", mcp.ok("import_statement", """{"account":"Visa bill","rows":[$rows]}""").s("exact_duplicate"))
    }

    @Test fun `a card sets account and person, and the person can be someone else`() {
        cards()
        val t = add("""{"amount":"5","card":"2222"}""")
        assertEquals(listOf("Visa bill", "Anna", "Anna's Visa"), listOf(t.s("account"), t.s("person"), t.s("card")))
        val mine = add("""{"amount":"6","card":"Anna's Visa","person":"Me"}""")
        assertEquals("Me" to "Anna's Visa", mine.s("person") to mine.s("card"))
        assertEquals("other changes leave the person alone", "Me", update(mine.s("id"), """"note":"x","card":"2222"""").s("person"))
        val moved = update(t.s("id"), """"account":"Bank"""")
        assertFalse("a card can't stay on another account", moved.has("card"))
        assertEquals("Me", add("""{"amount":"7","account":"Bank"}""").s("person"))
        assertTrue("is a card of Visa bill" in mcp.fails("add_transactions", """{"transactions":[{"amount":"1","card":"2222","account":"Bank"}]}"""))
        // The holder of a card can change without changing history.
        val id = runBlocking { mcp.repo.currentBook() }.cards.first { it.last4 == "2222" }.id
        mcp.ok("save_card", """{"id":$id,"person":"Me"}""")
        assertEquals("Anna", list(""""person":"Anna"""").single().s("person"))
    }

    @Test fun `never keeps or repeats a card number`() {
        cards()
        val number = "4000123412341234"
        listOf(
            mcp.fails("save_card", """{"label":"X","account":"Bank","last4":"$number"}"""),
            mcp.fails("save_card", """{"label":"X $number","account":"Bank"}"""),
            mcp.fails("add_transactions", """{"transactions":[{"amount":"1","card":"$number"}]}"""),
        ).forEach { assertFalse(it, number in it) }
        assertEquals(2, runBlocking { mcp.repo.currentBook() }.cards.size)
        assertEquals("a masked number is fine", "Anna", add("""{"amount":"1","card":"**** 2222"}""").s("person"))
    }

    @Test fun `a statement gives the card to what was entered by hand, and keeps the person`() {
        cards()
        val plain = add("""{"amount":"12","date":"2026-11-05","account":"Visa bill"}""").s("id")
        val forBob = mcp.ok("save_person", """{"name":"Bob"}""").let { add("""{"amount":"30","date":"2026-11-05","account":"Visa bill","person":"Bob"}""") }.s("id")
        val other = add("""{"amount":"44","date":"2026-11-05","card":"1111"}""").s("id")
        fun row(amount: String) = """{"date":"2026-11-06","amount":"-$amount","text":"SHOP","card":"2222"}"""
        val r = mcp.ok("import_statement", """{"account":"Visa bill","rows":[${row("12")},${row("30")},${row("44")}],"apply":true,"details":true}""").list("rows")
        assertEquals("another card is asked about", listOf("matched", "matched", "possible_duplicate"), r.map { it.s("status") })
        val t = list("").associateBy { it.s("id") }
        assertEquals(listOf("Anna", "Bob", "Me"), listOf(plain, forBob, other).map { t.getValue(it).s("person") })
        assertEquals(listOf("Anna's Visa", "Anna's Visa", "My Visa"), listOf(plain, forBob, other).map { t.getValue(it).s("card") })
    }

    @Test fun `linked money back counts for the person of the expense`() {
        cards()
        val e = add("""{"amount":"100","date":"2026-11-10","card":"2222","category":"Food"}""").s("id")
        add("""{"type":"reimbursement","amount":"80","date":"2026-12-05","account":"Visa bill","reimburses":[{"expense":$e}]}""")
        assertEquals(mapOf("Anna" to "20.00"), november(""""account":"Visa bill","group_by":"person"""").groups())
    }

    @Test fun `people merge, and those in use can't be deleted`() = runBlocking {
        cards()
        add("""{"amount":"5","card":"2222"}""")
        val anna = mcp.repo.currentBook().people.single().id
        assertThrows(IllegalArgumentException::class.java) { runBlocking { mcp.repo.deletePerson(anna) } }
        mcp.ok("save_person", """{"name":"Annie"}""")
        mcp.ok("save_person", """{"person":"Anna","name":"annie"}""")
        assertEquals("Annie", mcp.repo.currentBook().people.single().name)
        assertEquals("Annie" to "Annie", list("").single().s("person") to mcp.ok("get_overview").list("cards").last().s("person"))
        mcp.ok("save_person", """{"person":"Annie","name":"me"}""")
        assertEquals(listOf<Long?>(null), all().map { it.personId })
    }

    @Test fun `names in notes become people only when applied, and can be taken back`() = runBlocking {
        val notes = listOf("Shoes (Anna)", "Lunch ( anna ) ", "(Anna)", "Tickets (2)", "Taxi (Bob)", "Cake (birthday)", "Gift (for Anna) x", "Plain", "Mine (Me)", "a (b) (Anna)")
        notes.forEach { mcp.repo.save(Txn(kind = Kind.EXPENSE, date = LocalDate.of(2026, 11, 5), accountId = 1, amount = 100, note = it)) }
        val before = all()
        val found = mcp.repo.namesInNotes().first()
        assertEquals(listOf("Anna" to 4, "Bob" to 1, "Me" to 1), found.filter { it.looksLikeName }.map { it.name to it.txns.size }.sortedBy { it.first })
        assertEquals(setOf("2", "birthday"), found.filter { !it.looksLikeName }.map { it.name }.toSet())
        assertEquals("a preview changes nothing", before, all())
        assertTrue(mcp.repo.currentBook().people.isEmpty())

        val picked = found.filter { it.looksLikeName }
        val created = mcp.repo.assignNames(picked.map { it to it.name })
        val book = mcp.repo.currentBook()
        assertEquals(listOf("Anna", "Bob"), book.people.map { it.name })
        assertEquals(
            setOf("Shoes" to "Anna", "Lunch" to "Anna", "" to "Anna", "Tickets (2)" to "Me", "Taxi" to "Bob", "Cake (birthday)" to "Me", "Gift (for Anna) x" to "Me", "Plain" to "Me", "Mine" to "Me", "a (b)" to "Anna"),
            all().map { it.note.trim() to book.personName(it.personId) }.toSet(),
        )
        assertEquals("only the note and the person change", before.map { it.copy(note = "") }, all().map { it.copy(note = "", personId = null) })

        mcp.repo.restoreNames(picked, created)
        assertEquals(before.toSet(), all().toSet())
        assertTrue(mcp.repo.currentBook().people.isEmpty())
    }

    @Test fun `an outdated preview is refused as a whole`() = runBlocking {
        listOf("Shoes (Anna)", "Lamp (Anna)").forEach { mcp.repo.save(Txn(kind = Kind.EXPENSE, date = LocalDate.of(2026, 11, 5), accountId = 1, amount = 100, note = it)) }
        val found: List<NameInNotes> = mcp.repo.namesInNotes().first()
        mcp.repo.save(all().first().copy(amount = 200))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { mcp.repo.assignNames(found.map { it to "Anna" }) } }
        assertTrue(all().all { it.note.endsWith("(Anna)") && it.personId == null })
    }
}
