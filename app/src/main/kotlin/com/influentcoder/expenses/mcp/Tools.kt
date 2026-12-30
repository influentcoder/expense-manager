package com.influentcoder.expenses.mcp

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Category
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Payee
import com.influentcoder.expenses.data.PayeeInfo
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.data.RowPlan
import com.influentcoder.expenses.data.RowStatus
import com.influentcoder.expenses.data.StatementRow
import com.influentcoder.expenses.data.Sum
import com.influentcoder.expenses.data.Txn
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Timer
import kotlin.concurrent.schedule
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

class Tool(
    val name: String,
    val description: String,
    val schema: String,
    val readOnly: Boolean,
    val destructive: Boolean = false,
    val run: suspend (JsonObject) -> JsonElement,
)

/** What an AI client can do. Names work wherever ids do, and errors say what would have been valid. */
class Tools(private val repo: Repo, private val dbFile: File) {

    val instructions = "The user's personal expense ledger, stored on this phone. Call get_overview first: it returns the " +
        "accounts, categories, home currency and today's date. Refer to accounts by name and categories as \"Food\" or " +
        "\"Food/Groceries\". Before using a payee that may be new, look for it with list_payees, so that each has a single " +
        "spelling. Amounts are decimal strings, always positive; `type` gives the direction. For a bank statement, use import_statement rather than add_transactions."

    private val all = listOf(
        Tool(
            "get_overview",
            "Accounts with balances, the category tree, home currency, today's date and this month's totals. Call this first.",
            """{"type":"object","additionalProperties":false}""",
            readOnly = true,
        ) { overview() },
        Tool(
            "list_transactions",
            "Find transactions, newest first. All filters are optional and combine with AND.",
            """{"type":"object","properties":{
                "from":{"type":"string","description":"First date, YYYY-MM-DD"},
                "to":{"type":"string","description":"Last date, YYYY-MM-DD"},
                "account":{"type":"string","description":"Account name or id"},
                "category":{"type":"string","description":"Category; a top-level one includes its sub-categories. \"none\" finds uncategorised ones"},
                "payee":{"type":"string","description":"Payee name or id. \"none\" finds those without one"},
                "type":{"type":"string","enum":["expense","income","transfer"]},
                "text":{"type":"string","description":"Text contained in the payee's name or the note"},
                "limit":{"type":"integer","minimum":1,"maximum":500,"default":50},
                "offset":{"type":"integer","minimum":0,"default":0}},"additionalProperties":false}""",
            readOnly = true,
        ) { list(it) },
        Tool(
            "add_transactions",
            "Record one or more transactions; if any is invalid, none are saved. When importing a statement, first check " +
                "list_transactions for the same period to avoid duplicates.",
            """{"type":"object","properties":{"transactions":{"type":"array","minItems":1,"maxItems":500,"items":{"type":"object",
                "properties":{$TXN_FIELDS},"required":["amount"],"additionalProperties":false}}},
                "required":["transactions"],"additionalProperties":false}""",
            readOnly = false,
        ) { add(it) },
        Tool(
            "update_transactions",
            "Change existing transactions; omitted fields keep their value. All or nothing. Good for bulk recategorising.",
            """{"type":"object","properties":{"transactions":{"type":"array","minItems":1,"maxItems":500,"items":{"type":"object",
                "properties":{"id":{"type":"integer"},$TXN_FIELDS},"required":["id"],"additionalProperties":false}}},
                "required":["transactions"],"additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { update(it) },
        Tool(
            "delete_transactions",
            "Permanently delete transactions by id. Returns the deleted records, so a mistake can be re-added.",
            """{"type":"object","properties":{"ids":{"type":"array","items":{"type":"integer"},"minItems":1,"maxItems":500}},
                "required":["ids"],"additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { delete(it) },
        Tool(
            "summarize",
            "Totals in the home currency for a period, using the exchange rate of each transaction's date. Transfers are excluded.",
            """{"type":"object","properties":{
                "from":{"type":"string","description":"First date, YYYY-MM-DD"},
                "to":{"type":"string","description":"Last date, YYYY-MM-DD; default today"},
                "type":{"type":"string","enum":["expense","income"],"default":"expense"},
                "group_by":{"type":"string","enum":["category","subcategory","payee","month","account"],"default":"category"}},
                "required":["from"],"additionalProperties":false}""",
            readOnly = true,
        ) { summarize(it) },
        Tool(
            "query",
            "Run one read-only SQLite SELECT for questions the other tools can't answer. Tables: " +
                "account(id, name, currency, opening, archived); category(id, parentId, name, emoji, income, archived); " +
                "payee(id, name); txn(id, kind 'EXPENSE'|'INCOME'|'TRANSFER', date 'YYYY-MM-DD', accountId, amount, categoryId, payeeId, toAccountId, toAmount, " +
                "origAmount, origCurrency, note, viaAi, createdAt); rate(currency, day, perEur). Amounts are positive integers in minor " +
                "units (cents) of the account's currency, so don't add up different currencies. Returns at most 500 rows.",
            """{"type":"object","properties":{"sql":{"type":"string"}},"required":["sql"],"additionalProperties":false}""",
            readOnly = true,
        ) { query(it.need("sql")) },
        Tool(
            "import_statement",
            "Import or reconcile a bank statement. The app compares the rows with what it has: they match an existing transaction, become a new one, " +
                "are skipped as imported before, or need a decision. Without `apply` nothing is saved: show the user that preview, look up payees and " +
                "categories for the new rows that lack them, settle what needs a decision, then send it again with `apply`. Always send every row of the " +
                "statement in order, including those handled before, so that identical rows are told apart. Leave out pending and reverted ones. " +
                "If the balance differs on an account's first statement, its opening balance is probably wrong: offer to correct it with save_account.",
            """{"type":"object","properties":{
                "account":{"type":"string","description":"Account name or id. A bank account holding several currencies is one account per currency here"},
                "rows":{"type":"array","minItems":1,"items":{"type":"object","properties":{
                    "date":{"type":"string","description":"Booking date, YYYY-MM-DD"},
                    "amount":{"type":["string","number"],"description":"In the account's currency, with a sign: negative when money left the account"},
                    "text":{"type":"string","description":"The other party exactly as printed, without the type of payment or reference numbers, e.g. \"CORNER SHOP LEEDS\". Use the same wording every time"},
                    "original_amount":{"type":["string","number"],"description":"Positive amount in the currency of the purchase, if the statement gives one"},
                    "original_currency":{"type":"string"},
                    "payee":{"type":"string","description":"A clean name, such as \"Lidl\". Only needed when the preview shows none or a wrong one; the app remembers it for this text"},
                    "category":{"type":"string","description":"Default: the one last used with the payee"},
                    "other_account":{"type":"string","description":"The user's own account at the other end: top-ups, currency exchanges, cash withdrawals, credit card bills. Makes the row a transfer, which counts as neither spending nor income"},
                    "other_amount":{"type":["string","number"],"description":"Positive amount in the other account's currency, if different"},
                    "transaction":{"type":["string","integer"],"description":"To settle a decision: the id of the transaction this row is, or \"new\""}},
                    "required":["date","amount","text"],"additionalProperties":false}},
                "closing_balance":{"type":["string","number"],"description":"Balance at the end of the statement, to check that nothing is missing"},
                "closing_date":{"type":"string","description":"Last day of the statement, YYYY-MM-DD; default the last row's"},
                "apply":{"type":"boolean","default":false,"description":"Save. Only after the user agreed to the preview"}},
                "required":["account","rows"],"additionalProperties":false}""",
            readOnly = false,
        ) { importStatement(it) },
        Tool(
            "list_payees",
            "Payees, most used first, with the category last used for each.",
            """{"type":"object","properties":{"text":{"type":"string","description":"Only names containing this"}},"additionalProperties":false}""",
            readOnly = true,
        ) { listPayees(it) },
        Tool(
            "rename_payee",
            "Rename a payee everywhere. If the new name belongs to another payee, the two are merged, which can't be undone.",
            """{"type":"object","properties":{"payee":{"type":"string","description":"Current name or id"},"name":{"type":"string","description":"New name"}},
                "required":["payee","name"],"additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { renamePayee(it) },
        Tool(
            "save_account",
            "Create an account, or change the one given by id. Archiving hides it but keeps its history.",
            """{"type":"object","properties":{"id":{"type":"integer","description":"Omit to create"},"name":{"type":"string"},
                "currency":{"type":"string","description":"ISO 4217 code; fixed once the account has transactions"},
                "opening_balance":{"type":["string","number"],"description":"Balance before the first transaction; may be negative"},
                "archived":{"type":"boolean"}},"additionalProperties":false}""",
            readOnly = false,
        ) { saveAccount(it) },
        Tool(
            "save_category",
            "Create a category or sub-category, or change the one given by id. Archiving hides it but keeps its history.",
            """{"type":"object","properties":{"id":{"type":"integer","description":"Omit to create"},"name":{"type":"string"},
                "parent":{"type":"string","description":"Top-level category to create it under; omit for a top-level one"},
                "emoji":{"type":"string","description":"A single emoji"},
                "income":{"type":"boolean","description":"For a new top-level category: true if for income"},
                "archived":{"type":"boolean"}},"additionalProperties":false}""",
            readOnly = false,
        ) { saveCategory(it) },
    )

    val definitions: JsonArray = buildJsonArray {
        all.forEach { t ->
            addJsonObject {
                put("name", t.name)
                put("description", t.description)
                put("inputSchema", Json.parseToJsonElement(t.schema))
                put("annotations", buildJsonObject {
                    put("readOnlyHint", t.readOnly)
                    if (!t.readOnly) put("destructiveHint", t.destructive)
                    put("openWorldHint", false)
                })
            }
        }
    }

    fun find(name: String?): Tool? = all.find { it.name == name }

    private suspend fun overview(): JsonObject {
        val book = repo.currentBook()
        val today = LocalDate.now()
        val month = repo.between(today.withDayOfMonth(1), today.withDayOfMonth(today.lengthOfMonth())).first()
        fun total(kind: Kind) = Sum.of(month.filter { it.kind == kind }, book::homeAmount)
        return buildJsonObject {
            put("today", today.toString())
            put("home_currency", book.home)
            put("this_month", buildJsonObject {
                put("spent", total(Kind.EXPENSE).total.dec(book.home))
                put("income", total(Kind.INCOME).total.dec(book.home))
            })
            val total = book.totalBalance(today)
            put("total_balance", total.total.dec(book.home))
            if (total.unconverted > 0) put("accounts_without_exchange_rate", total.unconverted)
            putJsonArray("accounts") {
                book.balances.forEach { (a, balance) ->
                    addJsonObject {
                        put("id", a.id); put("name", a.name); put("currency", a.currency); put("balance", balance.dec(a.currency))
                        if (a.archived) put("archived", true)
                    }
                }
            }
            listOf("expense_categories" to false, "income_categories" to true).forEach { (key, income) ->
                putJsonArray(key) {
                    book.topLevel(income).forEach { c ->
                        addJsonObject {
                            put("id", c.id); put("name", c.name)
                            val subs = book.subs(c.id)
                            if (subs.isNotEmpty()) putJsonArray("sub") { subs.forEach { addJsonObject { put("id", it.id); put("name", it.name) } } }
                        }
                    }
                }
            }
        }
    }

    private suspend fun list(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val account = a.str("account")?.let { book.findAccount(it).id }
        val kind = a.str("type")?.let(::kind)
        val uncategorised = a.str("category").equals("none", ignoreCase = true)
        val category = a.str("category")?.takeIf { !uncategorised }?.let { book.findCategory(it, null).id }
        val noPayee = a.str("payee").equals("none", ignoreCase = true)
        val payee = a.str("payee")?.takeIf { !noPayee }?.let { book.findPayee(it).id }
        val text = a.str("text")
        val found = repo.between(a.date("from") ?: LocalDate.of(1, 1, 1), a.date("to") ?: LocalDate.of(9999, 12, 31)).first().filter { t ->
            (account == null || t.accountId == account || t.toAccountId == account) &&
                (kind == null || t.kind == kind) &&
                (!uncategorised || (t.categoryId == null && t.kind != Kind.TRANSFER)) &&
                (category == null || t.categoryId == category || book.category(t.categoryId)?.parentId == category) &&
                (!noPayee || (t.payeeId == null && t.kind != Kind.TRANSFER)) &&
                (payee == null || t.payeeId == payee) &&
                (text == null || t.note.contains(text, true) || book.payee(t.payeeId)?.name.orEmpty().contains(text, true))
        }
        val offset = (a.long("offset") ?: 0).coerceAtLeast(0).toInt()
        val page = found.drop(offset).take((a.long("limit") ?: 50).coerceIn(1, 500).toInt())
        return buildJsonObject {
            put("total_matches", found.size)
            if (offset + page.size < found.size) put("next_offset", offset + page.size)
            put("transactions", page.json(book))
        }
    }

    private suspend fun add(a: JsonObject): JsonObject = save(a) { item, book ->
        item.toDraft(Txn(kind = Kind.EXPENSE, date = LocalDate.now(), accountId = 0, amount = 0, viaAi = true), book)
    }

    private suspend fun update(a: JsonObject): JsonObject {
        val old = repo.txns(a.items("transactions").mapNotNull { it.long("id") }).associateBy { it.id }
        return save(a) { item, book ->
            val id = requireNotNull(item.long("id")) { "id is required" }
            item.toDraft(requireNotNull(old[id]) { "No transaction with id $id" }, book)
        }
    }

    private suspend fun save(a: JsonObject, map: (JsonObject, Book) -> Draft): JsonObject {
        val book = repo.currentBook()
        val drafts = a.items("transactions").mapIndexed { i, item ->
            try { map(item, book) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("transactions[$i]: ${e.message}. Nothing was saved.") }
        }
        val ids = repo.save(drafts)
        val saved = repo.txns(ids).associateBy { it.id }
        val after = repo.currentBook()
        return buildJsonObject {
            put("saved", ids.mapNotNull(saved::get).json(after))
            val touched = saved.values.flatMap { listOfNotNull(it.accountId, it.toAccountId) }.toSet()
            put("balances", buildJsonObject {
                after.balances.filter { it.account.id in touched }.forEach { put(it.account.name, "${it.balance.dec(it.account.currency)} ${it.account.currency}") }
            })
        }
    }

    /** Applies the fields present in the JSON on top of [base]. */
    private fun JsonObject.toDraft(base: Txn, book: Book): Draft {
        val new = base.id == 0L
        val kind = str("type")?.let(::kind) ?: base.kind
        val account = str("account")?.let(book::findAccount)
            ?: book.account(base.accountId)
            ?: book.account(repo.prefs.lastAccount)?.takeIf { !it.archived }
            ?: book.activeAccounts.firstOrNull()
            ?: throw IllegalArgumentException("There is no account yet; create one with save_account")
        val date = date("date") ?: base.date
        val payee = str("payee")
        val categoryId = when {
            kind == Kind.TRANSFER -> null
            "category" in this -> str("category")?.ifBlank { null }?.let { book.findCategory(it, kind == Kind.INCOME).id }
            else -> base.categoryId?.takeIf { kind == base.kind } ?: payee?.let { book.usualCategory(it, kind) }
        }
        val t = base.copy(kind = kind, date = date, accountId = account.id, categoryId = categoryId, note = str("note") ?: base.note)

        if (kind == Kind.TRANSFER) {
            require(str("currency")?.uppercase().let { it == null || it == account.currency }) { "A transfer's amount is in the source account's currency; use to_amount for the other side" }
            val to = str("to_account")?.let(book::findAccount) ?: book.account(base.toAccountId) ?: throw IllegalArgumentException("to_account is required for a transfer")
            val amount = dec("amount")?.let { Money.toMinor(it, account.currency) } ?: base.amount
            val unchanged = !new && to.id == base.toAccountId && account.id == base.accountId && amount == base.amount
            val toAmount = dec("to_amount")?.let { Money.toMinor(it, to.currency) }
                ?: base.toAmount.takeIf { unchanged }
                ?: book.convert(amount, account.currency, to.currency, date)
                ?: throw IllegalArgumentException("No ${account.currency}-${to.currency} exchange rate; give to_amount")
            return Draft(t.copy(amount = amount, toAccountId = to.id, toAmount = toAmount))
        }

        val oldCurrency = base.origCurrency ?: book.account(base.accountId)?.currency
        val currency = str("currency")?.uppercase() ?: if (new) account.currency else oldCurrency!!
        require(Money.isValid(currency)) { "Unknown currency $currency" }
        val entered = dec("amount")?.let { Money.toMinor(it, currency) }
            ?: (base.origAmount ?: base.amount).also { require(currency == oldCurrency) { "Give amount when changing currency" } }
        if (currency == account.currency) return Draft(t.copy(amount = entered, origAmount = null, origCurrency = null), payee)
        val unchanged = !new && account.id == base.accountId && currency == oldCurrency && entered == base.origAmount
        val charged = dec("account_amount")?.let { Money.toMinor(it, account.currency) }
            ?: base.amount.takeIf { unchanged }
            ?: book.convert(entered, currency, account.currency, date)
            ?: throw IllegalArgumentException("No $currency-${account.currency} exchange rate; give account_amount")
        return Draft(t.copy(amount = charged, origAmount = entered, origCurrency = currency), payee)
    }

    private suspend fun delete(a: JsonObject): JsonObject {
        val ids = (a["ids"] as? JsonArray)?.map { requireNotNull((it as? JsonPrimitive)?.content?.toLongOrNull()) { "ids must be integers" } }
        require(!ids.isNullOrEmpty()) { "ids is required" }
        val found = repo.txns(ids)
        val missing = ids - found.map { it.id }.toSet()
        require(missing.isEmpty()) { "No transactions with ids $missing. Nothing was deleted." }
        val json = found.json(repo.currentBook())
        repo.delete(ids)
        return buildJsonObject { put("deleted", json) }
    }

    private suspend fun summarize(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val from = requireNotNull(a.date("from")) { "from is required" }
        val to = a.date("to") ?: LocalDate.now()
        val kind = a.str("type")?.let(::kind) ?: Kind.EXPENSE
        require(kind != Kind.TRANSFER) { "type must be expense or income" }
        val by: (Txn) -> String = when (val g = a.str("group_by") ?: "category") {
            "category" -> { t -> book.topOf(t.categoryId)?.name ?: "Uncategorised" }
            "subcategory" -> { t -> book.path(t.categoryId) ?: "Uncategorised" }
            "payee" -> { t -> book.payee(t.payeeId)?.name ?: "No payee" }
            "month" -> { t -> t.date.toString().take(7) }
            "account" -> { t -> book.account(t.accountId)!!.name }
            else -> throw IllegalArgumentException("Unknown group_by $g")
        }
        val txns = repo.between(from, to).first().filter { it.kind == kind }
        val total = Sum.of(txns, book::homeAmount)
        val groups = txns.groupBy(by).map { (k, v) -> Triple(k, Sum.of(v, book::homeAmount), v.size) }
        return buildJsonObject {
            put("from", from.toString()); put("to", to.toString()); put("currency", book.home)
            put("total", total.total.dec(book.home))
            if (total.unconverted > 0) put("left_out_for_lack_of_exchange_rate", total.unconverted)
            putJsonArray("groups") {
                (if (a.str("group_by") == "month") groups.sortedBy { it.first } else groups.sortedByDescending { it.second.total }).forEach { (k, sum, n) ->
                    addJsonObject { put("name", k); put("total", sum.total.dec(book.home)); put("count", n) }
                }
            }
        }
    }

    /** The connection is opened read-only, so SQLite itself refuses any write. */
    private fun query(sql: String): JsonObject {
        val q = sql.trim().trimEnd(';')
        require(q.startsWith("select", true) || q.startsWith("with", true)) { "Only SELECT queries are allowed" }
        val cancel = CancellationSignal()
        val timer = Timer(true).apply { schedule(5_000) { cancel.cancel() } }
        try {
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(q, null, cancel).use { c ->
                    val rows = buildJsonArray {
                        while (c.position < 499 && c.moveToNext()) add(buildJsonArray { repeat(c.columnCount) { add(c.value(it)) } })
                    }
                    return buildJsonObject {
                        put("columns", buildJsonArray { c.columnNames.forEach { add(it) } })
                        put("rows", rows)
                        if (c.moveToNext()) put("truncated", true)
                    }
                }
            }
        } catch (_: android.os.OperationCanceledException) {
            throw IllegalArgumentException("Query took longer than 5 seconds")
        } finally {
            timer.cancel()
        }
    }

    private fun Cursor.value(i: Int): JsonElement = when (getType(i)) {
        Cursor.FIELD_TYPE_NULL -> JsonNull
        Cursor.FIELD_TYPE_INTEGER -> JsonPrimitive(getLong(i))
        Cursor.FIELD_TYPE_FLOAT -> JsonPrimitive(getDouble(i))
        Cursor.FIELD_TYPE_BLOB -> JsonPrimitive("<blob>")
        else -> JsonPrimitive(getString(i))
    }

    private suspend fun importStatement(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val account = book.findAccount(a.need("account"))
        val rows = a.items("rows").mapIndexed { i, r ->
            try { r.toRow(account, book) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("rows[$i]: ${e.message}. Nothing was saved.") }
        }
        val apply = a.bool("apply") ?: false
        val result = repo.importStatement(account.id, rows, a.date("closing_date"), apply)
        val after = repo.currentBook()
        return buildJsonObject {
            put("applied", apply)
            RowStatus.entries.forEach { s -> put(s.name.lowercase(), result.rows.count { it.status == s }) }
            put("app_balance", result.balance.dec(account.currency))
            a.dec("closing_balance")?.let { put("bank_minus_app", (Money.toMinor(it, account.currency) - result.balance).dec(account.currency)) }
            putJsonArray("rows") {
                result.rows.forEachIndexed { i, p -> if (p.status != RowStatus.ALREADY_IMPORTED) add(p.json(i, result.ids[i], after)) }
            }
            put("in_app_but_not_on_statement", result.missing.json(after))
        }
    }

    private fun JsonObject.toRow(account: Account, book: Book): StatementRow {
        val amount = Money.toMinor(requireNotNull(dec("amount")) { "amount is required" }, account.currency)
        val other = str("other_account")?.let(book::findAccount)
        val currency = str("original_currency")?.uppercase()?.takeIf { it != account.currency }
        require(currency == null || Money.isValid(currency)) { "Unknown currency $currency" }
        val decision = str("transaction")
        return StatementRow(
            date = requireNotNull(date("date")) { "date is required" }, amount = amount, text = need("text"),
            origAmount = currency?.let { c -> Money.toMinor(requireNotNull(dec("original_amount")) { "original_amount is required with original_currency" }, c) },
            origCurrency = currency, payee = str("payee"),
            categoryId = str("category")?.ifBlank { null }?.takeIf { other == null }?.let { book.findCategory(it, amount > 0).id },
            otherAccountId = other?.id, otherAmount = other?.let { o -> dec("other_amount")?.let { Money.toMinor(it, o.currency) } },
            txnId = decision?.takeIf { it != "new" }?.let { requireNotNull(it.toLongOrNull()) { "transaction must be an id or \"new\"" } },
            isNew = decision == "new",
        )
    }

    private fun RowPlan.json(index: Int, id: Long?, book: Book) = buildJsonObject {
        put("row", index); put("status", status.name.lowercase()); put("text", row.text)
        put("date", row.date.toString())
        draft?.let { d ->
            val t = d.txn
            (id ?: t.id.takeIf { it != 0L })?.let { put("transaction", it) }
            put("type", t.kind.name.lowercase())
            put("amount", t.amount.dec(book.account(t.accountId)!!.currency))
            if (t.kind == Kind.TRANSFER) {
                put("from_account", book.account(t.accountId)!!.name); put("to_account", book.account(t.toAccountId)!!.name)
                put("to_amount", t.toAmount!!.dec(book.account(t.toAccountId)!!.currency))
            } else {
                put("payee", d.payee); put("category", book.path(t.categoryId))
            }
            if (status == RowStatus.MATCHED && t.date != row.date) put("date_in_app", t.date.toString())
            if (status == RowStatus.MATCHED && t.note.isNotEmpty()) put("note", t.note)
        }
        reason?.let { put("reason", it); put("candidates", candidates.json(book)) }
    }

    private suspend fun listPayees(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val found = book.payees.filter { it.payee.name.contains(a.str("text").orEmpty().trim(), ignoreCase = true) }
        return buildJsonObject { putJsonArray("payees") { found.forEach { add(it.json(book)) } } }
    }

    private suspend fun renamePayee(a: JsonObject): JsonObject {
        val id = repo.renamePayee(repo.currentBook().findPayee(a.need("payee")).id, a.need("name"))
        val book = repo.currentBook()
        return book.payees.first { it.payee.id == id }.json(book)
    }

    private fun PayeeInfo.json(book: Book) = buildJsonObject {
        put("id", payee.id); put("name", payee.name); put("transactions", uses)
        (expenseCategoryId ?: incomeCategoryId)?.let { put("usual_category", book.path(it)) }
    }

    private suspend fun saveAccount(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val old = a.long("id")?.let { requireNotNull(book.account(it)) { "No account with id $it" } }
        val currency = a.str("currency")?.uppercase() ?: old?.currency ?: book.home
        val id = repo.save(
            Account(
                id = old?.id ?: 0,
                name = a.str("name") ?: old?.name ?: throw IllegalArgumentException("name is required"),
                currency = currency,
                opening = a.dec("opening_balance")?.let { Money.toMinor(it, currency) } ?: old?.opening ?: 0,
                archived = a.bool("archived") ?: old?.archived ?: false,
            ),
        )
        val (account, balance) = repo.currentBook().balances.first { it.account.id == id }
        return buildJsonObject {
            put("id", id); put("name", account.name); put("currency", account.currency)
            put("balance", balance.dec(account.currency)); put("archived", account.archived)
        }
    }

    private suspend fun saveCategory(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val old = a.long("id")?.let { requireNotNull(book.category(it)) { "No category with id $it" } }
        val parent = a.str("parent")?.let { p -> book.findCategory(p, null) }
        val id = repo.save(
            Category(
                id = old?.id ?: 0,
                parentId = parent?.id ?: old?.parentId,
                name = a.str("name") ?: old?.name ?: throw IllegalArgumentException("name is required"),
                emoji = a.str("emoji") ?: old?.emoji ?: parent?.emoji ?: "",
                income = old?.income ?: a.bool("income") ?: false,
                archived = a.bool("archived") ?: old?.archived ?: false,
            ),
        )
        return buildJsonObject { put("id", id); put("category", repo.currentBook().path(id)) }
    }

    private fun List<Txn>.json(book: Book) = buildJsonArray {
        forEach { t ->
            val currency = book.account(t.accountId)!!.currency
            addJsonObject {
                put("id", t.id)
                put("type", t.kind.name.lowercase())
                put("date", t.date.toString())
                put("account", book.account(t.accountId)!!.name)
                put("amount", (t.origAmount ?: t.amount).dec(t.origCurrency ?: currency))
                put("currency", t.origCurrency ?: currency)
                if (t.origCurrency != null) { put("account_amount", t.amount.dec(currency)); put("account_currency", currency) }
                book.account(t.toAccountId)?.let { put("to_account", it.name); put("to_amount", t.toAmount!!.dec(it.currency)); put("to_currency", it.currency) }
                if (t.kind != Kind.TRANSFER) { put("payee", book.payee(t.payeeId)?.name); put("category", book.path(t.categoryId)) }
                if (t.note.isNotEmpty()) put("note", t.note)
            }
        }
    }

    private companion object {
        const val TXN_FIELDS = """
            "type":{"type":"string","enum":["expense","income","transfer"],"description":"Default expense"},
            "amount":{"type":["string","number"],"description":"Positive decimal, e.g. \"12.50\", in `currency`"},
            "currency":{"type":"string","description":"ISO 4217 code of the purchase; default the account's currency. Converted automatically if different"},
            "account_amount":{"type":["string","number"],"description":"Amount actually charged in the account's currency, if known, when `currency` differs"},
            "date":{"type":"string","description":"YYYY-MM-DD; default today"},
            "account":{"type":"string","description":"Account name or id; default the one used last. For a transfer, the source"},
            "payee":{"type":"string","description":"Who was paid or, for income, who paid: a clean name such as \"Lidl\", not the raw text of a bank statement. Created if new; empty for none"},
            "category":{"type":"string","description":"\"Food\", \"Food/Groceries\", \"Groceries\" or an id. If omitted, the one last used with the payee"},
            "to_account":{"type":"string","description":"Transfers only: destination account"},
            "to_amount":{"type":["string","number"],"description":"Transfers between currencies: amount received; default converted automatically"},
            "note":{"type":"string","description":"Anything worth adding, such as what was bought"}"""
    }
}

private fun kind(s: String): Kind = Kind.entries.find { it.name.equals(s, ignoreCase = true) }
    ?: throw IllegalArgumentException("Unknown type $s; use expense, income or transfer")

private fun Book.findAccount(ref: String): Account = accounts.find { it.name.equals(ref.trim(), ignoreCase = true) }
    ?: ref.toLongOrNull()?.let(::account)
    ?: throw IllegalArgumentException("No account \"$ref\"; accounts are: ${activeAccounts.joinToString { it.name }}")

private fun Book.findPayee(ref: String): Payee = payee(ref)?.payee ?: payee(ref.toLongOrNull())
    ?: throw IllegalArgumentException("No payee \"$ref\"; see list_payees")

/** Matches "Top/Sub", a top-level name, a unique sub-category name, or an id. */
private fun Book.findCategory(ref: String, income: Boolean?): Category {
    val pool = categories.filter { income == null || it.income == income }
    val live = pool.filter { !it.archived }
    fun named(c: Category, s: String) = c.name.equals(s.trim(), ignoreCase = true)
    val matches = live.filter { path(it.id).equals(ref.trim(), ignoreCase = true) }
        .ifEmpty { live.filter { named(it, ref) } }
        .ifEmpty { pool.filter { it.id == ref.toLongOrNull() } }
    if (matches.size == 1) return matches.single()
    val options = matches.ifEmpty { live }.joinToString { path(it.id)!! }
    throw IllegalArgumentException(if (matches.isEmpty()) "No category \"$ref\"; categories are: $options" else "\"$ref\" is ambiguous: $options")
}

private fun Long.dec(currency: String): String = Money.toDecimal(this, currency).toPlainString()

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.need(key: String): String = requireNotNull(str(key)) { "$key is required" }
private fun JsonObject.long(key: String): Long? = str(key)?.let { requireNotNull(it.toLongOrNull()) { "$key must be an integer" } }
private fun JsonObject.bool(key: String): Boolean? = str(key)?.let { requireNotNull(it.toBooleanStrictOrNull()) { "$key must be true or false" } }
private fun JsonObject.dec(key: String): BigDecimal? = str(key)?.let { requireNotNull(it.toBigDecimalOrNull()) { "$key must be a number like 12.50, got \"$it\"" } }
private fun JsonObject.date(key: String): LocalDate? =
    str(key)?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: throw IllegalArgumentException("$key must be a date like 2026-01-31, got \"$it\"") }
private fun JsonObject.items(key: String): List<JsonObject> {
    val items = (this[key] as? JsonArray)?.map { it as? JsonObject ?: throw IllegalArgumentException("$key must contain objects") }
    require(!items.isNullOrEmpty()) { "$key is required" }
    return items
}
