package com.influentcoder.expenses

import android.content.Context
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
class McpFixture(context: Context, port: Int = 0) : AutoCloseable {
    val prefs = Prefs(context)
    private val db = ExpenseDb.open(context)
    val repo = Repo(db.dao(), prefs, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default))
    val server = HttpServer(port, McpHandler(Tools(repo, context.getDatabasePath(ExpenseDb.NAME)), "test") { prefs.mcpToken.value }::handle)

    override fun close() = server.close()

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
