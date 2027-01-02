package com.influentcoder.expenses

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.influentcoder.expenses.backup.Backups
import com.influentcoder.expenses.backup.Place
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Prefs
import com.influentcoder.expenses.data.Rate
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.mcp.HttpServer
import com.influentcoder.expenses.mcp.McpHandler
import com.influentcoder.expenses.mcp.Tools
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Home currency EUR; EUR accounts Bank (1) and Cash (2), and Yen (3). 1 EUR = 1.25 USD = 160 JPY. */
suspend fun Repo.fixture(): Repo {
    prefs.setHome("EUR")
    currentBook().accounts.forEach { save(it.copy(currency = "EUR")) }
    save(Account(name = "Yen", currency = "JPY", opening = 50_000))
    val old = LocalDate.of(2020, 1, 1)
    putRates(listOf(Rate("USD", old, 1.25), Rate("JPY", old, 160.0)))
    prefs.ratesFetchedAt = System.currentTimeMillis()
    return this
}

suspend fun Repo.sampleData(): Repo {
    val book = currentBook()
    fun cat(path: String) = book.categories.first { book.path(it.id) == path }.id
    val today = LocalDate.now()
    val first = today.withDayOfMonth(1)
    fun day(back: Long) = today.minusDays(back).let { if (it < first) first else it }
    fun e(back: Long, cents: Long, path: String?, payee: String? = null, note: String = "", account: Long = 1) =
        Draft(Txn(kind = Kind.EXPENSE, date = day(back), accountId = account, amount = cents, categoryId = path?.let(::cat), note = note), payee)
    save(
        listOf(
            Draft(Txn(kind = Kind.INCOME, date = first, accountId = 1, amount = 320_000, categoryId = cat("Salary")), "Acme"),
            e(20, 98_000, "Home/Rent"), e(9, 6_240, "Food/Groceries", "Lidl", "Weekly shop"), e(6, 7_460, "Transport/Public transport", note = "Monthly pass"),
            e(4, 5_890, "Shopping/Clothes"), e(3, 1_199, "Fun/Subscriptions", "Netflix"),
            Draft(Txn(kind = Kind.TRANSFER, date = day(2), accountId = 1, amount = 10_000, toAccountId = 2, toAmount = 10_000)),
            e(1, 4_350, "Food/Restaurants", note = "Dinner with Sam"), e(1, 380, "Food/Coffee", account = 2),
            Draft(e(0, 2_800, "Food/Restaurants", note = "Ramen").txn.copy(origAmount = 4_480, origCurrency = "JPY")),
            Draft(e(0, 2_315, "Food/Groceries").txn.copy(viaAi = true), "Lidl"), e(0, 700, null),
        ),
    )
    return this
}

/** A real server on a real socket. */
class McpFixture(private val context: Context, port: Int = 0, drive: () -> Place = { error("no Drive here") }) : AutoCloseable {
    val prefs = Prefs(context)
    private val db = ExpenseDb.open(context)
    val repo = Repo(db.dao(), prefs, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default))
    var now: Instant? = null
    var asked = 0
    val backups = Backups(context, db, repo, { now ?: Instant.now() }, drive)
    val server = HttpServer(port, McpHandler(Tools(repo, context.getDatabasePath(ExpenseDb.NAME), backups) { asked++ }, "test") { prefs.mcpToken.value }::handle)

    override fun close() {
        server.close()
        db.close()
    }

    /** Every row of every table, by name of column. */
    fun everything(): Map<String, List<Map<String, String?>>> = SQLiteDatabase.openDatabase(context.getDatabasePath(ExpenseDb.NAME).path, null, SQLiteDatabase.OPEN_READONLY).use { it.everything() }

    fun post(body: String, headers: Map<String, String> = emptyMap(), token: String? = prefs.mcpToken.value, method: String = "POST"): Pair<Int, JsonObject?> {
        val c = URL("http://127.0.0.1:${server.port}/mcp").openConnection() as HttpURLConnection
        c.requestMethod = method
        token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        headers.forEach(c::setRequestProperty)
        if (method == "POST") { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) } }
        val text = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        return c.responseCode to text.ifEmpty { null }?.let { Json.parseToJsonElement(it).jsonObject }
    }

    /** Text of a tool result, and whether it was an error. */
    fun call(tool: String, args: String = "{}"): Pair<String, Boolean> {
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            put("params", buildJsonObject { put("name", tool); put("arguments", Json.parseToJsonElement(args)) })
        }
        val result = post(body.toString(), mapOf("MCP-Protocol-Version" to "2025-11-25")).second!!.getValue("result").jsonObject
        return result.getValue("content").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content to (result.getValue("isError").jsonPrimitive.content == "true")
    }

    fun ok(tool: String, args: String = "{}"): JsonObject {
        val (text, error) = call(tool, args)
        check(!error) { text }
        return Json.parseToJsonElement(text).jsonObject
    }

    fun fails(tool: String, args: String): String = call(tool, args).also { (text, error) -> check(error) { "Expected an error, got $text" } }.first
}

fun SQLiteDatabase.everything(): Map<String, List<Map<String, String?>>> {
    fun rows(sql: String) = rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add((0 until c.columnCount).associate { c.getColumnName(it) to c.getString(it) }) } }
    return rows("SELECT name FROM sqlite_master WHERE type = 'table'").mapNotNull { it["name"] }.filter { it !in listOf("android_metadata", "room_master_table") && !it.startsWith("sqlite_") }
        .associateWith { t -> rows("SELECT * FROM `$t`").sortedBy { it.toSortedMap().toString() } }
}

/**
 * A ledger that uses every table and every column, all made up. BackupTest checks that it does, so a new field has to be added
 * here, and is then known to survive a backup.
 */
fun McpFixture.fillEverything() = kotlinx.coroutines.runBlocking {
    repo.fixture()
    ok("save_account", """{"name":"Visa","type":"credit_card","currency":"EUR","statement_day":5,"due_day":28,"opening_balance":"0","opening_date":"2026-01-01"}""")
    ok("save_person", """{"name":"Anna"}""")
    ok("save_card", """{"label":"Anna's card","account":"Visa","person":"Anna","last4":"1234"}""")
    ok("save_trip", """{"name":"Kyoto","from":"2026-03-01","to":"2026-03-10"}""")
    val ids = ok("add_transactions", """{"transactions":[
        {"amount":"1600","currency":"JPY","date":"2026-03-02","account":"Bank","payee":"Ramen Bar","category":"Food/Restaurants","note":"Lunch","awaiting_reimbursement":true},
        {"amount":"100","date":"2026-02-01","account":"Visa","card":"Anna's card","payee":"Hypermart","splits":[{"amount":"70","category":"Food/Groceries"},{"amount":"30","category":"Shopping","person":"Anna"}]},
        {"type":"transfer","amount":"105","fee":"5","category":"Other","date":"2026-02-03","account":"Bank","to_account":"Yen"},
        {"type":"income","amount":"900","date":"2026-02-05","account":"Bank","category":"Salary"},
        {"amount":"12","date":"2026-02-06","account":"Bank","status":"pending"}]}""").getValue("ids").jsonArray.map { it.jsonPrimitive.content }
    ok("add_transactions", """{"transactions":[{"type":"reimbursement","amount":"4","date":"2026-03-20","account":"Bank","reimburses":[{"expense":${ids[0]}}]}]}""")
    ok("import_statement", """{"account":"Bank","apply":true,"rows":[
        {"date":"2026-02-07","amount":"-12","text":"KIOSK CORNER","external_ref":"REF-1","transaction":${ids[4]}},
        {"date":"2026-02-08","amount":"-20","text":"WIRE OUT","external_ref":"REF-2","other_account":"Cash"}]}""")
    ok("import_statement", """{"account":"Cash","apply":true,"rows":[{"date":"2026-02-08","amount":"20","text":"WIRE IN","external_ref":"REF-3","other_account":"Bank"}]}""")
    ok("record_checkpoint", """{"account":"Visa","date":"2026-02-05","balance":"-100"}""")
    repo.save(com.influentcoder.expenses.data.RuleDraft(com.influentcoder.expenses.data.Rule(
        text = "KIOSK", accountId = 1, moneyIn = false, categoryId = repo.currentBook().categories.first { it.name == "Groceries" }.id, kind = Kind.EXPENSE, setsPerson = true, personId = repo.currentBook().people.first().id,
    ), payee = "Corner Kiosk"))
    repo.save(com.influentcoder.expenses.data.RuleDraft(com.influentcoder.expenses.data.Rule(text = "WIRE OUT", accountId = 1, moneyIn = false, kind = Kind.TRANSFER, otherAccountId = 2)))
    prefs.lastAccount = 2
    listOf(prefs.notRecurring, prefs.seenPrices, prefs.notifiedPrices).forEach { it.set("p1 EUR MONTHLY") }
}
