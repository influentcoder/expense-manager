package com.influentcoder.expenses.mcp

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.backup.Backups
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.tripOn
import com.influentcoder.expenses.data.costOf
import com.influentcoder.expenses.data.Trip
import com.influentcoder.expenses.data.Split
import com.influentcoder.expenses.data.Recurring
import com.influentcoder.expenses.data.CardBill
import com.influentcoder.expenses.data.AccountType
import com.influentcoder.expenses.data.Card
import com.influentcoder.expenses.data.Category
import com.influentcoder.expenses.data.Checkpoint
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Offset
import com.influentcoder.expenses.data.Payee
import com.influentcoder.expenses.data.PayeeInfo
import com.influentcoder.expenses.data.Person
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.data.RowPlan
import com.influentcoder.expenses.data.Rule
import com.influentcoder.expenses.data.RuleChange
import com.influentcoder.expenses.data.RuleDraft
import com.influentcoder.expenses.data.RowStatus
import com.influentcoder.expenses.data.Spending
import com.influentcoder.expenses.data.SpendingSum
import com.influentcoder.expenses.data.StatementRow
import com.influentcoder.expenses.data.Sum
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.data.offset
import com.influentcoder.expenses.data.openedAfter
import com.influentcoder.expenses.data.outstanding
import com.influentcoder.expenses.data.spending
import java.io.File
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Timer
import kotlin.concurrent.schedule
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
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
class Tools(private val repo: Repo, private val dbFile: File, backups: Backups, askToConfirm: () -> Unit = {}) {

    val instructions = "The user's personal expense ledger, stored on this phone. Call get_overview first: it returns the " +
        "accounts, categories, home currency and today's date. Refer to accounts by name and categories as \"Food\" or " +
        "\"Food/Groceries\". Before using a payee that may be new, look for it with list_payees, so that each has a single " +
        "spelling. Amounts are decimal strings, always positive; `type` gives the direction. Money that comes back for something spent (a refund, a " +
        "friend's or employer's share) is a reimbursement, not income. Transactions belong to a person, \"Me\" being the user, and " +
        "possibly to a card; several cards can share one account. For a bank statement, use import_statement rather than add_transactions: it " +
        "can be repeated without adding anything twice, and undone. create_backup saves everything before a large change."

    private val all = listOf(
        Tool(
            "get_overview",
            "Accounts with balances, the category tree, home currency, today's date and this month's totals. Call this first.",
            """{"type":"object","additionalProperties":false}""",
            readOnly = true,
        ) { overview() },
        Tool(
            "list_transactions",
            "Find transactions, newest first. All filters are optional and combine with AND. They are posted unless their status says pending.",
            """{"type":"object","properties":{
                "from":{"type":"string","description":"First date, YYYY-MM-DD"},
                "to":{"type":"string","description":"Last date, YYYY-MM-DD"},
                "account":{"type":"string","description":"Account name or id"},
                "category":{"type":"string","description":"Category; a top-level one includes its sub-categories. \"none\" finds uncategorised ones"},
                "payee":{"type":"string","description":"Payee name or id. \"none\" finds those without one"},
                "type":{"type":"string","enum":["expense","income","transfer","reimbursement"]},
                "person":{"type":"string","description":"Person name or id; \"Me\" for the user"},
                "card":{"type":"string","description":"Card label, last four digits or id"},
                "awaiting_reimbursement":{"type":"boolean","description":"true finds expenses still to be paid back, and adds up what is outstanding"},
                "trip":{"type":"string","description":"Trip name or id"},
                "text":{"type":"string","description":"Text contained in the payee's name or the note"},
                "status":{"type":"string","enum":["pending","posted"]},
                "import_batch":{"type":"integer","description":"Only what this import saved"},
                "limit":{"type":"integer","minimum":1,"maximum":500,"default":50},
                "offset":{"type":"integer","minimum":0,"default":0}},"additionalProperties":false}""",
            readOnly = true,
        ) { list(it) },
        Tool(
            "add_transactions",
            "Record one or more transactions; if any is invalid, none are saved. Returns their ids in order and the new balances. " +
                "For a bank statement, use import_statement.",
            """{"type":"object","properties":{"transactions":{"type":"array","minItems":1,"maxItems":500,"items":{"type":"object",
                "properties":{$TXN_FIELDS},"required":["amount"],"additionalProperties":false}},
                "details":{"type":"boolean","default":false,"description":"Also return every saved transaction in full"}},
                "required":["transactions"],"additionalProperties":false}""",
            readOnly = false,
        ) { add(it) },
        Tool(
            "update_transactions",
            "Change existing transactions; omitted fields keep their value. All or nothing. Good for bulk recategorising.",
            """{"type":"object","properties":{"transactions":{"type":"array","minItems":1,"maxItems":500,"items":{"type":"object",
                "properties":{"id":{"type":"integer"},$TXN_FIELDS},"required":["id"],"additionalProperties":false}},
                "details":{"type":"boolean","default":false,"description":"Also return every saved transaction in full"}},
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
            "Totals in the home currency for a period, using the exchange rate of each transaction's date. Transfers are excluded, except for their fees. " +
                "An expense that is split counts each part for its own category and person. " +
                "For expenses, `total` is net: `gross` minus `reimbursed`. Money back counts in the period, category and payee of the " +
                "expense it is linked to, whenever it arrived; without a link, in its own. To split a credit card bill, give the account and the " +
                "bill's dates and group by person or card.",
            """{"type":"object","properties":{
                "from":{"type":"string","description":"First date, YYYY-MM-DD; needed unless trip is given"},
                "to":{"type":"string","description":"Last date, YYYY-MM-DD; default today"},
                "trip":{"type":"string","description":"Only this trip"},
                "type":{"type":"string","enum":["expense","income"],"default":"expense"},
                "group_by":{"type":"string","enum":["category","subcategory","payee","person","card","trip","month","account"],"default":"category"},
                "account":{"type":"string","description":"Only this account; totals are then in its currency, like its statement"},
                "person":{"type":"string","description":"Only this person; \"Me\" for the user"},
                "card":{"type":"string","description":"Only this card"}},
                "additionalProperties":false}""",
            readOnly = true,
        ) { summarize(it) },
        Tool(
            "query",
            "Run one read-only SQLite SELECT for questions the other tools can't answer. Tables: " +
                "account(id, name, currency, opening, archived, openingDate, type 'REGULAR'|'CREDIT_CARD', statementDay, dueDay); checkpoint(id, accountId, date, balance): balances the bank stated; category(id, parentId, name, emoji, income, archived); " +
                "payee(id, name); person(id, name); card(id, accountId, personId, label, last4, archived); txn(id, kind 'EXPENSE'|'INCOME'|'TRANSFER'|'REIMBURSEMENT', date 'YYYY-MM-DD', accountId, amount, categoryId, payeeId, toAccountId, toAmount, " +
                "origAmount, origCurrency, note, viaAi, createdAt, awaiting, personId, cardId, pending, externalRef, toExternalRef, autoCategory: 1 if the app worked out the category, fee: the part of a transfer's amount that was charged for it, tripId; a personId of NULL is the user); " +
                "trip(id, name, startDate, endDate); split(txnId, position, amount in the currency of the purchase, categoryId, personId): parts of an expense, which count instead of its own category and person; " +
                "rule(id, text, accountId, moneyIn, payeeId, categoryId, kind, otherAccountId, setsPerson, personId); " +
                "import_batch(id, accountId, createdAt in milliseconds); bank_line(id, accountId, txnId, date, amount with a sign, text, externalRef, pending, batchId): rows of statements as printed; reimbursement(reimbursementId, expenseId, received in the currency " +
                "of the reimbursement's account, amount in that of the expense's account); rate(currency, day, perEur). Amounts are positive integers in minor " +
                "units (cents) of the account's currency, so don't add up different currencies. Returns at most 500 rows.",
            """{"type":"object","properties":{"sql":{"type":"string"}},"required":["sql"],"additionalProperties":false}""",
            readOnly = true,
        ) { query(it.need("sql")) },
        Tool(
            "import_statement",
            "Import or reconcile a bank statement. Without `apply` this is a dry run: nothing is saved, and every row comes back as `new`; " +
                "`exact_duplicate`: imported before, skipped; `matched`: entered by hand or pending until now, and updated instead of added again; " +
                "`possible_duplicate`: the account has the same amount within 3 days; or `needs_decision`. The last two are not saved until settled with " +
                "`transaction`. Show the user the dry run, look up payees and categories for the new rows that lack them, settle what is open, then send " +
                "it again with `apply`, which returns counts, new ids, problems and balances, and an import_batch for undo_import. Importing the same rows " +
                "again adds nothing. Always send every row of the statement in order, including those handled before, so that identical rows are told " +
                "apart. Leave out reverted ones. " +
                "If the balance differs on an account's first statement, its opening balance is probably wrong: offer to correct it with save_account. " +
                "Rules saved with save_rule fill in what a row leaves open, and `rule` tells which one did. When the user corrects a row's payee, category, type " +
                "or person, and the same is likely to come back, offer to save a rule for it. " +
                "Once the rows are in, offer to record the closing balance with record_checkpoint.",
            """{"type":"object","properties":{
                "account":{"type":"string","description":"Account name or id. A bank account holding several currencies is one account per currency here"},
                "rows":{"type":"array","minItems":1,"items":{"type":"object","properties":{
                    "date":{"type":"string","description":"Booking date, YYYY-MM-DD"},
                    "amount":{"type":["string","number"],"description":"In the account's currency, with a sign: negative when money left the account"},
                    "text":{"type":"string","description":"The other party exactly as printed, without the type of payment or reference numbers, e.g. \"CORNER SHOP LEEDS\". Use the same wording every time"},
                    "external_ref":{"type":"string","description":"The bank's own unique id for this row, if the statement has one, such as a transaction id or reference. Not a number that repeats, like a mandate, customer or card number"},
                    "status":{"type":"string","enum":["pending","posted"],"default":"posted","description":"pending if the bank hasn't booked it yet. The posted row later updates it, even with another amount or reference"},
                    "card":{"type":"string","description":"The card used, by label or last four digits, if the statement tells; it also gives the person"},
                    "person":{"type":"string","description":"Only if it wasn't the card's holder"},
                    "original_amount":{"type":["string","number"],"description":"Positive amount in the currency of the purchase, if the statement gives one"},
                    "original_currency":{"type":"string"},
                    "payee":{"type":"string","description":"A clean name, such as \"Lidl\". Only needed when the preview shows none or a wrong one; the app remembers it for this text"},
                    "category":{"type":"string","description":"Default: the one of a rule, or else the one last used with the payee. One given here counts as chosen by hand"},
                    "type":{"type":"string","enum":["reimbursement"],"description":"For money in that pays back something spent, such as a refund; the category is then an expense one. Otherwise money in is income. Link it to its expenses afterwards with update_transactions"},
                    "other_account":{"type":"string","description":"The user's own account at the other end: top-ups, currency exchanges, cash withdrawals, credit card bills. Makes the row a transfer, which counts as neither spending nor income"},
                    "other_amount":{"type":["string","number"],"description":"Positive amount in the other account's currency, if different"},
                    "fee":{"type":["string","number"],"description":"With other_account: what the transfer cost, in the currency of the account it left, as part of the amount that left. `category` is then that of the fee"},
                    "transaction":{"type":["string","integer"],"description":"To settle a decision: the id of the transaction this row is, or \"new\""}},
                    "required":["date","amount","text"],"additionalProperties":false}},
                "closing_balance":{"type":["string","number"],"description":"Booked balance at the end of the statement, without what is pending, to check that nothing is missing"},
                "closing_date":{"type":"string","description":"Last day of the statement, YYYY-MM-DD; default the last row's"},
                "apply":{"type":"boolean","default":false,"description":"Save. Only after the user agreed to the dry run"},
                "details":{"type":"boolean","default":false,"description":"With apply: also return every row, like the dry run"}},
                "required":["account","rows"],"additionalProperties":false}""",
            readOnly = false,
        ) { importStatement(it) },
        Tool(
            "list_imports",
            "Imports of statements that can be undone, the latest first.",
            """{"type":"object","additionalProperties":false}""",
            readOnly = true,
        ) { listImports() },
        Tool(
            "undo_import",
            "Take back a whole import: deletes the transactions it created and puts those it updated back as they were, keeping later edits to them. " +
                "Without `apply` nothing changes: show the user what would happen first. Later edits to transactions that get deleted are lost.",
            """{"type":"object","properties":{"import_batch":{"type":"integer"},
                "apply":{"type":"boolean","default":false,"description":"Do it. Only after the user agreed"}},
                "required":["import_batch"],"additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { undoImport(it) },
        Tool(
            "get_balance",
            "The balance of an account at the end of a day, by the bank's booking dates and without what is pending, and how it compares with the " +
                "balances recorded from the bank. If they differ, `transactions_since` are those after the last one that matched: something among them " +
                "is wrong, double or missing.",
            """{"type":"object","properties":{"account":{"type":"string","description":"Account name or id"},
                "date":{"type":"string","description":"YYYY-MM-DD; default today"}},"required":["account"],"additionalProperties":false}""",
            readOnly = true,
        ) { balance(repo.currentBook().findAccount(it.need("account")).id, it.date("date") ?: LocalDate.now()) },
        Tool(
            "record_checkpoint",
            "Record the balance a bank statement gives for an account on a day, and compare it with the app, like get_balance. It doesn't change the " +
                "account's balance. A second one for the same day replaces the first.",
            """{"type":"object","properties":{"account":{"type":"string","description":"Account name or id"},
                "date":{"type":"string","description":"The day at whose end the bank had this balance, YYYY-MM-DD"},
                "balance":{"type":["string","number"],"description":"Booked balance in the account's currency; negative if money is owed, as on a credit card"}},
                "required":["account","date","balance"],"additionalProperties":false}""",
            readOnly = false,
        ) { recordCheckpoint(it) },
        Tool(
            "list_rules",
            "Rules that clean up and categorise imported statement rows.",
            """{"type":"object","additionalProperties":false}""",
            readOnly = true,
        ) { repo.currentBook().let { book -> buildJsonObject { putJsonArray("rules") { book.rules.forEach { add(it.json(book)) } } } } },
        Tool(
            "save_rule",
            "Create a rule for imported statement rows, or change the one given by id, where omitted fields keep their value. Without `apply` nothing is saved: " +
                "it returns the past transactions the rule would change, to show the user first. With `apply` it saves the rule, and changes those past " +
                "ones that `update_past` names. import_statement applies rules by itself; what is given for a row counts more. If several rules match, the one " +
                "with the longest text applies, alone. A category set by hand is never changed, and neither is a person other than the user; " +
                "`kept_category_set_by_hand` lists what stays for that reason. Past transactions don't become transfers, as the other account may have its side already.",
            """{"type":"object","properties":{"id":{"type":"integer","description":"Omit to create"},
                "text":{"type":"string","description":"Consecutive whole words of the bank's text, in any case, e.g. \"CORNER SHOP\". Leave out places and numbers that vary"},
                "account":{"type":"string","description":"Only for this account; empty for any, the default"},
                "direction":{"type":"string","enum":["in","out","any"],"description":"Only for money that comes in or goes out; default any"},
                "payee":{"type":"string","description":"The clean name to show, such as \"Lidl\". Created if new; empty to leave it open"},
                "category":{"type":"string","description":"Such as \"Food/Groceries\"; empty to leave it open"},
                "type":{"type":"string","enum":["expense","income","reimbursement","transfer",""],"description":"Only needed for a reimbursement or a transfer; empty to leave it open"},
                "other_account":{"type":"string","description":"For a transfer: the user's own account at the other end"},
                "person":{"type":"string","description":"Name or id, \"Me\" for the user; empty to leave it to the card"},
                "apply":{"type":"boolean","default":false,"description":"Save. Only after the user agreed to the preview"},
                "update_past":{"type":["string","array"],"items":{"type":"integer"},"description":"With apply: \"all\", or the ids from the preview to change. Default: none"}},
                "additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { saveRule(it) },
        Tool(
            "delete_rule",
            "Delete a rule. What it did to transactions stays.",
            """{"type":"object","properties":{"id":{"type":"integer"}},"required":["id"],"additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { a ->
            val book = repo.currentBook()
            buildJsonObject { put("deleted", repo.deleteRule(requireNotNull(a.long("id")) { "id is required" }).json(book)) }
        },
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
            "save_person",
            "Add someone who spends, or rename the one given by `person`. If the new name belongs to another person, or is \"Me\", the two are merged, " +
                "which can't be undone.",
            """{"type":"object","properties":{"person":{"type":"string","description":"Current name or id; omit to add someone"},"name":{"type":"string"}},
                "required":["name"],"additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { savePerson(it) },
        Tool(
            "save_card",
            "Add a card, or change the one given by id. A card belongs to an account, whose balance it shares with the account's other cards, and to the " +
                "person who carries it. Changing the person doesn't change past transactions.",
            """{"type":"object","properties":{"id":{"type":"integer","description":"Omit to add"},"label":{"type":"string","description":"Such as \"Anna's Visa\""},
                "account":{"type":"string","description":"Account name or id; fixed once the card has transactions"},
                "person":{"type":"string","description":"Name or id; default \"Me\""},
                "last4":{"type":"string","description":"The last four digits. Never send more of the number"},
                "archived":{"type":"boolean"}},"additionalProperties":false}""",
            readOnly = false,
        ) { saveCard(it) },
        Tool(
            "save_account",
            "Create an account, or change the one given by id. Archiving hides it but keeps its history.",
            """{"type":"object","properties":{"id":{"type":"integer","description":"Omit to create"},"name":{"type":"string"},
                "currency":{"type":"string","description":"ISO 4217 code; fixed once the account has transactions"},
                "opening_balance":{"type":["string","number"],"description":"Balance at the start of opening_date; negative if money is owed"},
                "opening_date":{"type":"string","description":"YYYY-MM-DD, such as the first day of the first statement. Default for a new balance: the day of the first transaction, or today"},
                "type":{"type":"string","enum":["regular","credit_card"],"description":"Default regular. What is owed on a credit card is a negative balance; paying the bill is a transfer to it"},
                "statement_day":{"type":"integer","minimum":1,"maximum":31,"description":"Credit cards: day of the month the statement is made up"},
                "due_day":{"type":"integer","minimum":1,"maximum":31,"description":"Credit cards: day of the month by which the statement has to be paid"},
                "archived":{"type":"boolean"}},"additionalProperties":false}""",
            readOnly = false,
        ) { saveAccount(it) },
        Tool(
            "list_trips",
            "Trips with what each cost in the home currency, by category, and what was paid in each currency.",
            """{"type":"object","additionalProperties":false}""",
            readOnly = true,
        ) { listTrips() },
        Tool(
            "save_trip",
            "Add a trip, or change the one given by id. New expenses dated within it belong to it by themselves, but not imported ones or those from " +
                "before the trip was added: set `trip` on those with update_transactions, after asking which belong to it.",
            """{"type":"object","properties":{"id":{"type":"integer","description":"Omit to add"},"name":{"type":"string","description":"Such as \"Japan 2026\""},
                "from":{"type":"string","description":"First day, YYYY-MM-DD; empty for none"},"to":{"type":"string","description":"Last day, YYYY-MM-DD; empty for none"}},
                "additionalProperties":false}""",
            readOnly = false,
        ) { saveTrip(it) },
        Tool(
            "delete_trip",
            "Delete a trip. Its transactions stay, without it.",
            """{"type":"object","properties":{"trip":{"type":"string","description":"Name or id"}},"required":["trip"],"additionalProperties":false}""",
            readOnly = false, destructive = true,
        ) { a -> repo.currentBook().findTrip(a.need("trip")).let { t -> repo.deleteTrip(t.id); buildJsonObject { put("deleted", t.name) } } },
        Tool(
            "list_recurring",
            "Subscriptions and other regular charges that the app detected from past expenses, with what they come to in a month, when each is next due, " +
                "and price changes of the last 60 days. Saving a transaction or a statement that shows a new price reports it as `price_changes`: tell the user.",
            """{"type":"object","additionalProperties":false}""",
            readOnly = true,
        ) { listRecurring() },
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
    ) + BackupTools(backups, askToConfirm).all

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
        val offsets = repo.offsets().first()
        val spent = SpendingSum.of(book.spending(month, offsets, repo.splits().first()))
        val awaiting = repo.awaiting().first()
        val latest = repo.latestChecks().first()
        val bills = repo.bills().first()
        return buildJsonObject {
            put("today", today.toString())
            put("home_currency", book.home)
            put("this_month", buildJsonObject {
                put("spent", spent.net.dec(book.home)); put("spent_gross", spent.gross.dec(book.home)); put("reimbursed", spent.reimbursed.dec(book.home))
                put("income", Sum.of(month.filter { it.kind == Kind.INCOME }, book::homeAmount).total.dec(book.home))
            })
            if (awaiting.isNotEmpty()) put("awaiting_reimbursement", buildJsonObject {
                put("expenses", awaiting.size); put("outstanding", book.outstanding(awaiting, offsets).total.dec(book.home))
            })
            val total = book.totalBalance(today)
            put("total_balance", total.total.dec(book.home))
            if (total.unconverted > 0) put("accounts_without_exchange_rate", total.unconverted)
            putJsonArray("accounts") {
                book.balances.forEach { (a, balance) ->
                    addJsonObject {
                        put("id", a.id); put("name", a.name); put("currency", a.currency); put("balance", balance.dec(a.currency))
                        latest[a.id]?.let { c -> put("last_checked", c.checkpoint.date.toString()); put("bank_minus_app", c.difference.dec(a.currency)) }
                        if (a.type == AccountType.CREDIT_CARD) { put("type", "credit_card"); put("owed", maxOf(0, -balance).dec(a.currency)) }
                        bills[a.id]?.let { put("statement", it.json(a)) }
                        if (a.archived) put("archived", true)
                    }
                }
            }
            if (book.trips.isNotEmpty()) putJsonArray("trips") { book.trips.take(10).forEach { add(it.name) } }
            if (book.people.isNotEmpty()) putJsonArray("people") { add(Book.ME); book.people.forEach { add(it.name) } }
            if (book.cards.isNotEmpty()) putJsonArray("cards") { book.cards.forEach { add(it.json(book)) } }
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

    private fun CardBill.json(a: Account) = buildJsonObject {
        put("date", statementDate.toString()); dueDate?.let { put("due", it.toString()) }
        put("billed", billed.dec(a.currency)); put("paid_since", paid.dec(a.currency)); put("left_to_pay", left.dec(a.currency))
        if (isOverdue(LocalDate.now())) put("overdue", true)
        put("next_statement", nextStatement.toString())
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
        val awaiting = a.bool("awaiting_reimbursement")
        val trip = a.str("trip")?.let { book.findTrip(it).id }
        val card = a.str("card")?.let(book::findCard)?.id
        val whose = a.whose(book)
        val pending = a.str("status")?.let(::pending)
        val links = links(book)
        val batch = a.long("import_batch")
        val offsets = links.offsets
        val found = repo.between(a.date("from") ?: LocalDate.of(1, 1, 1), a.date("to") ?: LocalDate.of(9999, 12, 31)).first().filter { t ->
            (account == null || t.accountId == account || t.toAccountId == account) &&
                (kind == null || t.kind == kind) && (card == null || t.cardId == card) && (trip == null || t.tripId == trip) &&
                (whose(t.personId) || links.splits[t.id].orEmpty().any { whose(it.personId) }) &&
                (pending == null || t.pending == pending) && (batch == null || links.imports[t.id] == batch) &&
                (awaiting == null || (t.awaiting && offsets.outstanding(t) > 0) == awaiting) &&
                (!uncategorised || (t.categoryId == null && t.kind != Kind.TRANSFER)) &&
                (category == null || (links.splits[t.id].orEmpty().map { it.categoryId } + t.categoryId).any { it == category || book.category(it)?.parentId == category }) &&
                (!noPayee || (t.payeeId == null && t.kind != Kind.TRANSFER)) &&
                (payee == null || t.payeeId == payee) &&
                (text == null || t.note.contains(text, true) || book.payee(t.payeeId)?.name.orEmpty().contains(text, true))
        }
        val offset = (a.long("offset") ?: 0).coerceAtLeast(0).toInt()
        val page = found.drop(offset).take((a.long("limit") ?: 50).coerceIn(1, 500).toInt())
        return buildJsonObject {
            put("total_matches", found.size)
            if (offset + page.size < found.size) put("next_offset", offset + page.size)
            if (awaiting == true) put("total_outstanding", "${book.outstanding(found, offsets).total.dec(book.home)} ${book.home}")
            put("transactions", page.json(book, links))
        }
    }

    private suspend fun add(a: JsonObject): JsonObject = save(a, emptyMap()) { item, book ->
        item.toDraft(Txn(kind = Kind.EXPENSE, date = LocalDate.now(), accountId = 0, amount = 0, viaAi = true), book)
    }

    private suspend fun update(a: JsonObject): JsonObject {
        val old = repo.txns(a.items("transactions").mapNotNull { it.long("id") }).associateBy { it.id }
        return save(a, old) { item, book ->
            val id = requireNotNull(item.long("id")) { "id is required" }
            item.toDraft(requireNotNull(old[id]) { "No transaction with id $id" }, book)
        }
    }

    private suspend fun save(a: JsonObject, old: Map<Long, Txn>, map: (JsonObject, Book) -> Draft): JsonObject {
        val book = repo.currentBook()
        val items = a.items("transactions")
        val expenses = repo.txns(items.flatMap { it.reimburses().orEmpty().map { r -> r.expense } }.distinct().take(900)).associateBy { it.id }
        val relinked = items.filter { "reimburses" in it }.mapNotNullTo(HashSet()) { it.long("id") }
        val offsets = repo.offsets().first().filterTo(ArrayList()) { it.reimbursementId !in relinked }
        val drafts = items.mapIndexed { i, item ->
            try { map(item, book).let { d -> item.reimburses()?.let { link(d, i, it, expenses, offsets, book) } ?: d } } catch (e: IllegalArgumentException) { throw IllegalArgumentException("transactions[$i]: ${e.message}. Nothing was saved.") }
        }
        val ids = repo.save(drafts)
        val saved = repo.txns(ids).associateBy { it.id }
        val after = repo.currentBook()
        return buildJsonObject {
            put("saved", ids.size)
            put("ids", ids.json())
            priceChanges(ids)
            put("balances", after.balancesOf(saved.values))
            // Not again for what was there before, unless it moved.
            warnings(after, ids.mapNotNull(saved::get).filter { t -> old[t.id].let { it == null || it.date != t.date || it.accountId != t.accountId || it.toAccountId != t.toAccountId } }.map { it.id to it })
            if (a.bool("details") == true) put("transactions", ids.mapNotNull(saved::get).json(after, links(after)))
        }
    }

    private class Reimburses(val expense: Long, val amount: BigDecimal?, val received: BigDecimal?)

    private fun JsonObject.reimburses(): List<Reimburses>? = (this["reimburses"] as? JsonArray)?.map { e ->
        val o = requireNotNull(e as? JsonObject) { "reimburses must be a list of objects" }
        Reimburses(requireNotNull(o.long("expense")) { "reimburses: expense is required" }, o.dec("amount"), o.dec("received"))
    }

    /** Fills in the amounts left out, and adds the result to [offsets] for the items that follow. */
    private fun link(d: Draft, index: Int, links: List<Reimburses>, expenses: Map<Long, Txn>, offsets: MutableList<Offset>, book: Book): Draft {
        require(links.isEmpty() || d.txn.kind == Kind.REIMBURSEMENT) { "Only a reimbursement can have `reimburses`" }
        val key = if (d.txn.id != 0L) d.txn.id else -1L - index
        var left = d.txn.amount
        val own = links.map { l ->
            val e = requireNotNull(expenses[l.expense]) { "No transaction with id ${l.expense}" }
            val o = book.offset(
                d.txn, e, left, offsets.outstanding(e),
                l.amount?.let { Money.toMinor(it, book.account(e.accountId)!!.currency) }, l.received?.let { Money.toMinor(it, book.account(d.txn.accountId)!!.currency) },
            )
            left -= o.received
            offsets += o.copy(reimbursementId = key)
            o
        }
        return Draft(d.txn, d.payee, own, d.splits)
    }

    /** Applies the fields present in the JSON on top of [base]. */
    private fun JsonObject.toDraft(base: Txn, book: Book): Draft {
        val new = base.id == 0L
        val kind = str("type")?.let(::kind) ?: base.kind
        val card = str("card")?.ifBlank { null }?.let(book::findCard)
        val account = str("account")?.let(book::findAccount)
            ?: book.account(card?.accountId)
            ?: book.account(base.accountId)
            ?: book.account(repo.prefs.lastAccount)?.takeIf { !it.archived }
            ?: book.activeAccounts.firstOrNull()
            ?: throw IllegalArgumentException("There is no account yet; create one with save_account")
        val date = date("date") ?: base.date
        val payee = str("payee")
        val kept = base.categoryId?.takeIf { (kind == Kind.INCOME) == (base.kind == Kind.INCOME) }
        val categoryId = when {
            kind == Kind.TRANSFER -> if ("category" in this) str("category")?.ifBlank { null }?.let { book.findCategory(it, false).id } else base.categoryId.takeIf { base.kind == Kind.TRANSFER }
            "category" in this -> str("category")?.ifBlank { null }?.let { book.findCategory(it, kind == Kind.INCOME).id }
            else -> kept
                ?: (payee ?: book.payee(base.payeeId)?.name?.takeIf { kind != base.kind })?.let { book.usualCategory(it, kind) }
        }
        val awaiting = bool("awaiting_reimbursement")
        require(awaiting != true || kind == Kind.EXPENSE) { "Only an expense can be awaiting reimbursement" }
        val cardId = if ("card" in this) card?.id else base.cardId?.takeIf { book.card(it)?.accountId == account.id }
        val personId = if ("person" in this) str("person")?.ifBlank { null }?.let { book.findPerson(it)?.id }
        else if (card != null && card.id != base.cardId) card.personId else base.personId
        val tripId = when {
            "trip" in this -> str("trip")?.ifBlank { null }?.let { book.findTrip(it).id }
            // Moving money and salaries go on during a holiday.
            new && (kind == Kind.EXPENSE || kind == Kind.REIMBURSEMENT) -> book.tripOn(date)?.id
            else -> base.tripId
        }
        require("splits" !in this || kind == Kind.EXPENSE) { "Only an expense can be split" }
        val t = base.copy(tripId = tripId, pending = str("status")?.let(::pending) ?: base.pending, externalRef = if ("external_ref" in this) str("external_ref") else base.externalRef, cardId = cardId, personId = personId, awaiting = awaiting ?: base.awaiting, kind = kind, date = date, accountId = account.id, categoryId = categoryId, autoCategory = "category" !in this && (kept == null || base.autoCategory), note = str("note") ?: base.note)

        if (kind == Kind.TRANSFER) {
            require(str("currency")?.uppercase().let { it == null || it == account.currency }) { "A transfer's amount is in the source account's currency; use to_amount for the other side" }
            val to = str("to_account")?.let(book::findAccount) ?: book.account(base.toAccountId) ?: throw IllegalArgumentException("to_account is required for a transfer")
            val amount = dec("amount")?.let { Money.toMinor(it, account.currency) } ?: base.amount
            val fee = if ("fee" in this) dec("fee")?.let { Money.toMinor(it, account.currency) } else base.fee
            require(str("category").isNullOrBlank() || (fee ?: 0) > 0) { "A transfer has no category, except for its fee" }
            val unchanged = !new && to.id == base.toAccountId && account.id == base.accountId && amount == base.amount && fee == base.fee
            val toAmount = dec("to_amount")?.let { Money.toMinor(it, to.currency) }
                ?: base.toAmount.takeIf { unchanged }
                ?: book.convert(amount - (fee ?: 0), account.currency, to.currency, date)
                ?: throw IllegalArgumentException("No ${account.currency}-${to.currency} exchange rate; give to_amount")
            return Draft(t.copy(amount = amount, toAccountId = to.id, toAmount = toAmount, fee = fee))
        }

        require("fee" !in this) { "Only a transfer has a fee" }
        val oldCurrency = base.origCurrency ?: book.account(base.accountId)?.currency
        val currency = str("currency")?.uppercase() ?: if (new) account.currency else oldCurrency!!
        require(Money.isValid(currency)) { "Unknown currency $currency" }
        val entered = dec("amount")?.let { Money.toMinor(it, currency) }
            ?: (base.origAmount ?: base.amount).also { require(currency == oldCurrency) { "Give amount when changing currency" } }
        val splits = (this["splits"] as? JsonArray)?.map { e ->
            val s = requireNotNull(e as? JsonObject) { "splits must be a list of objects" }
            Split(
                amount = Money.toMinor(requireNotNull(s.dec("amount")) { "splits: amount is required" }, currency),
                categoryId = if ("category" in s) s.str("category")?.ifBlank { null }?.let { book.findCategory(it, false).id } else categoryId,
                personId = if ("person" in s) s.str("person")?.ifBlank { null }?.let { book.findPerson(it)?.id } else personId,
            )
        }
        if (currency == account.currency) return Draft(t.copy(amount = entered, origAmount = null, origCurrency = null), payee, splits = splits)
        val unchanged = !new && account.id == base.accountId && currency == oldCurrency && entered == base.origAmount
        val charged = dec("account_amount")?.let { Money.toMinor(it, account.currency) }
            ?: base.amount.takeIf { unchanged }
            ?: book.convert(entered, currency, account.currency, date)
            ?: throw IllegalArgumentException("No $currency-${account.currency} exchange rate; give account_amount")
        return Draft(t.copy(amount = charged, origAmount = entered, origCurrency = currency), payee, splits = splits)
    }

    private suspend fun delete(a: JsonObject): JsonObject {
        val ids = (a["ids"] as? JsonArray)?.map { requireNotNull((it as? JsonPrimitive)?.content?.toLongOrNull()) { "ids must be integers" } }
        require(!ids.isNullOrEmpty()) { "ids is required" }
        val found = repo.txns(ids)
        val missing = ids - found.map { it.id }.toSet()
        require(missing.isEmpty()) { "No transactions with ids $missing. Nothing was deleted." }
        val json = repo.currentBook().let { found.json(it, links(it)) }
        repo.delete(ids)
        return buildJsonObject { put("deleted", json) }
    }

    private suspend fun summarize(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val trip = a.str("trip")?.let(book::findTrip)
        val given = a.date("from")
        require(given != null || trip != null) { "from is required, unless trip is given" }
        val ofTrip = trip?.let { repo.ofTrip(it.id).first() }.orEmpty()
        val from = given ?: ofTrip.minOfOrNull { it.date } ?: LocalDate.now()
        val to = a.date("to") ?: maxOf(LocalDate.now(), ofTrip.maxOfOrNull { it.date } ?: LocalDate.now())
        val kind = a.str("type")?.let(::kind) ?: Kind.EXPENSE
        require(kind == Kind.EXPENSE || kind == Kind.INCOME) { "type must be expense or income; reimbursements are part of expense" }
        val by: (Spending) -> String = when (val g = a.str("group_by") ?: "category") {
            "category" -> { s -> book.topOf(s.categoryId)?.name ?: "Uncategorised" }
            "subcategory" -> { s -> book.path(s.categoryId) ?: "Uncategorised" }
            "payee" -> { s -> book.payee(s.txn.payeeId)?.name ?: "No payee" }
            "month" -> { s -> s.txn.date.toString().take(7) }
            "account" -> { s -> book.account(s.txn.accountId)!!.name }
            "person" -> { s -> book.personName(s.personId) }
            "card" -> { s -> book.card(s.txn.cardId)?.label ?: "No card" }
            "trip" -> { s -> book.trip(s.txn.tripId)?.name ?: "No trip" }
            else -> throw IllegalArgumentException("Unknown group_by $g")
        }
        val account = a.str("account")?.let(book::findAccount)
        val card = a.str("card")?.let(book::findCard)?.id
        val whose = a.whose(book)
        val currency = account?.currency ?: book.home
        val txns = repo.between(from, to).first().filter { (account == null || it.accountId == account.id) && (card == null || it.cardId == card) && (trip == null || it.tripId == trip.id) }
        val items = (if (kind == Kind.EXPENSE) book.spending(txns, repo.offsets().first(), repo.splits().first(), currency)
        else txns.filter { it.kind == kind }.map { Spending(it, book.amountIn(currency, it), 0) }).filter { whose(it.personId) }
        val total = SpendingSum.of(items)
        val groups = items.groupBy(by).map { (k, v) -> Triple(k, SpendingSum.of(v), v.distinctBy { it.txn.id }.size) }
        fun JsonObjectBuilder.put(s: SpendingSum) {
            put("total", s.net.dec(currency))
            if (kind == Kind.EXPENSE) { put("gross", s.gross.dec(currency)); put("reimbursed", s.reimbursed.dec(currency)) }
        }
        return buildJsonObject {
            put("from", from.toString()); put("to", to.toString()); put("currency", currency)
            put(total)
            if (total.unconverted > 0) put("left_out_for_lack_of_exchange_rate", total.unconverted)
            putJsonArray("groups") {
                (if (a.str("group_by") == "month") groups.sortedBy { it.first } else groups.sortedByDescending { it.second.net }).forEach { (k, sum, n) ->
                    addJsonObject { put("name", k); put(sum); put("count", n) }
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
        val links = links(after)
        return buildJsonObject {
            put("applied", apply)
            result.batchId?.let { put("import_batch", it) }
            RowStatus.entries.forEach { s -> put(s.name.lowercase(), result.rows.count { it.status == s }) }
            put("app_balance", result.balance.dec(account.currency))
            a.dec("closing_balance")?.let { put("bank_minus_app", (Money.toMinor(it, account.currency) - result.balance).dec(account.currency)) }
            if (result.pending != 0L) put("pending_not_in_balance", result.pending.dec(account.currency))
            val details = !apply || a.bool("details") == true
            val open = setOf(RowStatus.POSSIBLE_DUPLICATE, RowStatus.NEEDS_DECISION)
            if (apply) {
                put("new_ids", result.rows.indices.filter { result.rows[it].status == RowStatus.NEW }.mapNotNull(result.ids::get).json())
                putJsonArray("problems") { result.rows.forEachIndexed { i, p -> if (p.status in open) add(p.json(i, null, after, links)) } }
                priceChanges(result.ids.values)
                put("balances", after.balancesOf(repo.txns(result.ids.values.take(900)) + result.rows.mapNotNull { it.draft?.txn }))
            }
            warnings(after, result.rows.mapIndexedNotNull { i, p -> p.draft?.txn?.takeIf { p.status == RowStatus.NEW }?.let { (result.ids[i] ?: i.toLong()) to it } }, if (apply) "Transactions" else "Rows")
            if (details) putJsonArray("rows") { result.rows.forEachIndexed { i, p -> add(p.json(i, result.ids[i], after, links)) } }
            put("in_app_but_not_on_statement", if (details) result.missing.json(after, links) else result.missing.map { it.id }.json())
        }
    }

    /** New prices of subscriptions that show from [ids], which were just saved. */
    private suspend fun JsonObjectBuilder.priceChanges(ids: Collection<Long>) {
        val saved = ids.toSet()
        val news = repo.recurring().first().filter { it.change != null && it.change.at.id in saved }
        if (news.isNotEmpty()) putJsonArray("price_changes") { news.forEach { add(it.json()) } }
    }

    private fun Recurring.json() = buildJsonObject {
        put("name", name); put("every", cadence.label); put("currency", currency)
        if (price != null) put("price", price.dec(currency)) else { put("varies", true); put("last_amount", latest.dec(currency)) }
        change?.let { c -> put("price_change", buildJsonObject { put("from", c.from.dec(currency)); put("to", c.to.dec(currency)); put("since", c.at.date.toString()) }) }
        put("last_charge", last.date.toString()); put("next_expected", next.toString()); put("charges", charges.size)
    }

    private suspend fun listRecurring(): JsonObject {
        val book = repo.currentBook()
        val all = repo.recurring().first()
        return buildJsonObject {
            val total = Sum.of(all) { book.convert(it.cadence.perMonth(it.latest), it.currency, book.home, LocalDate.now()) }
            put("per_month", total.total.dec(book.home)); put("currency", book.home)
            if (total.unconverted > 0) put("left_out_for_lack_of_exchange_rate", total.unconverted)
            putJsonArray("recurring") { all.forEach { add(it.json()) } }
        }
    }

    private suspend fun listTrips(): JsonObject {
        val book = repo.currentBook()
        val offsets = repo.offsets().first()
        val splits = repo.splits().first()
        return buildJsonObject { putJsonArray("trips") { book.trips.forEach { t -> add(t.json(book, repo.ofTrip(t.id).first(), offsets, splits)) } } }
    }

    private fun Trip.json(book: Book, txns: List<Txn>, offsets: List<Offset>, splits: List<Split>) = buildJsonObject {
        put("id", id); put("name", name)
        startDate?.let { put("from", it.toString()) }; endDate?.let { put("to", it.toString()) }
        val cost = book.costOf(txns, offsets, splits)
        put("transactions", txns.size); put("total", cost.total.net.dec(book.home)); put("currency", book.home)
        if (cost.total.reimbursed != 0L) { put("gross", cost.total.gross.dec(book.home)); put("reimbursed", cost.total.reimbursed.dec(book.home)) }
        if (cost.total.unconverted > 0) put("left_out_for_lack_of_exchange_rate", cost.total.unconverted)
        put("paid_by_currency", buildJsonObject { cost.currencies.forEach { (c, amount) -> put(c, amount.dec(c)) } })
        put("by_category", buildJsonObject {
            cost.items.groupBy { book.topOf(it.categoryId)?.name ?: "Uncategorised" }.mapValues { SpendingSum.of(it.value).net }.toList().sortedByDescending { it.second }.forEach { (k, v) -> put(k, v.dec(book.home)) }
        })
    }

    private suspend fun saveTrip(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val old = a.long("id")?.let { requireNotNull(book.trip(it)) { "No trip with id $it" } }
        fun day(name: String, before: LocalDate?) = if (name in a && a.str(name).isNullOrBlank()) null else a.date(name) ?: before
        val id = repo.save(Trip(old?.id ?: 0, a.str("name") ?: old?.name ?: throw IllegalArgumentException("name is required"), day("from", old?.startDate), day("to", old?.endDate)))
        return repo.currentBook().let { it.trip(id)!!.json(it, repo.ofTrip(id).first(), repo.offsets().first(), repo.splits().first()) }
    }

    /** What is worth knowing but no reason to refuse; [txns] by the number they are known by. */
    private fun JsonObjectBuilder.warnings(book: Book, txns: List<Pair<Long, Txn>>, what: String = "Transactions") {
        val early = txns.flatMap { (id, t) -> book.openedAfter(t).map { it to id } }.groupBy({ it.first }, { it.second })
        if (early.isNotEmpty()) putJsonArray("warnings") {
            early.forEach { (a, ids) ->
                add("$what ${ids.take(20).joinToString()}${if (ids.size > 20) " and ${ids.size - 20} more" else ""}: dated before the opening balance of ${a.name} (${a.openingDate}), which may already include them")
            }
        }
    }

    private suspend fun recordCheckpoint(a: JsonObject): JsonObject {
        val account = repo.currentBook().findAccount(a.need("account"))
        val date = requireNotNull(a.date("date")) { "date is required" }
        repo.record(Checkpoint(accountId = account.id, date = date, balance = Money.toMinor(requireNotNull(a.dec("balance")) { "balance is required" }, account.currency)))
        return balance(account.id, date)
    }

    private suspend fun balance(accountId: Long, date: LocalDate): JsonObject {
        val book = repo.currentBook()
        val ledger = repo.ledger(accountId).first()
        val checks = repo.checks(accountId).first()
        val account = ledger.account
        fun Long.money() = dec(account.currency)
        val check = checks.find { it.checkpoint.date == date }
        return buildJsonObject {
            put("account", account.name); put("date", date.toString()); put("currency", account.currency)
            put("app_balance", ledger.balanceOn(date).money())
            ledger.pendingOn(date).takeIf { it != 0L }?.let { put("pending_not_in_balance", it.money()) }
            if (check != null) { put("bank_balance", check.checkpoint.balance.money()); put("bank_minus_app", check.difference.money()); put("matches", check.matches) }
            (if (check != null) check.since else checks.find { it.matches && it.checkpoint.date < date }?.checkpoint)?.let { put("last_match_before", it.date.toString()) }
            put("opening_balance", account.opening.money()); account.openingDate?.let { put("opening_date", it.toString()) }
            if (account.openingDate?.let { date < it } == true) putJsonArray("warnings") { add("$date is before the opening balance, so the app can't know the balance on that day") }
            if (check != null && !check.matches) {
                put("transactions_since_total", check.entries.size)
                putJsonArray("transactions_since") {
                    check.entries.take(200).forEach { e ->
                        addJsonObject {
                            put("id", e.txn.id); put("date", e.date.toString()); put("amount", e.amount.money())
                            (book.payee(e.txn.payeeId)?.name ?: e.txn.note.ifEmpty { null })?.let { put("text", it) }
                            if (e.txn.kind == Kind.TRANSFER) put("type", "transfer")
                            if (e.txn.pending) put("status", "pending")
                        }
                    }
                }
            }
            val others = checks.filter { it !== check }
            if (others.isNotEmpty()) putJsonArray("other_checkpoints") {
                others.take(24).forEach { c -> addJsonObject { put("date", c.checkpoint.date.toString()); put("bank_balance", c.checkpoint.balance.money()); put("bank_minus_app", c.difference.money()) } }
            }
        }
    }

    private suspend fun listImports(): JsonObject {
        val book = repo.currentBook()
        val imports = repo.imports().first()
        return buildJsonObject {
            putJsonArray("imports") {
                imports.forEach { i ->
                    addJsonObject {
                        put("import_batch", i.batch.id); put("account", book.account(i.batch.accountId)!!.name)
                        put("imported_at", Instant.ofEpochMilli(i.batch.createdAt).atZone(ZoneId.systemDefault()).toLocalDateTime().withNano(0).toString())
                        put("from", i.firstDay.toString()); put("to", i.lastDay.toString())
                        put("new", i.created); put("matched", i.total - i.created)
                    }
                }
            }
        }
    }

    private suspend fun undoImport(a: JsonObject): JsonObject {
        val batch = requireNotNull(a.long("import_batch")) { "import_batch is required" }
        val apply = a.bool("apply") ?: false
        val plan = if (apply) repo.undoImport(batch) else repo.undoPlan(batch)
        val after = repo.currentBook()
        return buildJsonObject {
            put("applied", apply); put("import_batch", batch)
            put("deleted", plan.deleted.size); put("restored", plan.restored.size)
            put("deleted_ids", plan.deleted.map { it.id }.json()); put("restored_ids", plan.restored.map { it.id }.json())
            if (plan.edited.isNotEmpty()) put("edited_since_ids", plan.edited.json())
            if (apply) put("balances", after.balancesOf(plan.deleted + plan.restored))
        }
    }

    private fun List<Long>.json() = buildJsonArray { this@json.forEach { add(it) } }

    private fun Book.balancesOf(txns: Collection<Txn>): JsonObject {
        val touched = txns.flatMap { listOfNotNull(it.accountId, it.toAccountId) }.toSet()
        return buildJsonObject { balances.filter { it.account.id in touched }.forEach { put(it.account.name, "${it.balance.dec(it.account.currency)} ${it.account.currency}") } }
    }

    private fun pending(status: String): Boolean = when (status.lowercase()) {
        "pending" -> true
        "posted" -> false
        else -> throw IllegalArgumentException("Unknown status $status; use pending or posted")
    }

    private fun JsonObject.toRow(account: Account, book: Book): StatementRow {
        val amount = Money.toMinor(requireNotNull(dec("amount")) { "amount is required" }, account.currency)
        val other = str("other_account")?.let(book::findAccount)
        val currency = str("original_currency")?.uppercase()?.takeIf { it != account.currency }
        require(currency == null || Money.isValid(currency)) { "Unknown currency $currency" }
        val decision = str("transaction")
        val fee = dec("fee")?.let { Money.toMinor(it, (if (amount < 0) account else other ?: account).currency) }?.takeIf { it != 0L }
        require(fee == null || other != null) { "fee is only for a transfer, which needs other_account" }
        require(fee == null || fee > 0) { "fee must be positive" }
        val card = str("card")?.let(book::findCard)
        require(card == null || card.accountId == account.id) { "${card?.label} is not a card of ${account.name}" }
        val reimbursement = str("type")?.let { require(it == "reimbursement") { "type can only be reimbursement; the sign of amount tells the rest" }; true } ?: false
        require(!reimbursement || (amount > 0 && other == null)) { "A reimbursement is money in, and not from another account of the user" }
        return StatementRow(
            date = requireNotNull(date("date")) { "date is required" }, amount = amount, text = need("text"),
            origAmount = currency?.let { c -> Money.toMinor(requireNotNull(dec("original_amount")) { "original_amount is required with original_currency" }, c) },
            origCurrency = currency, payee = str("payee"),
            categoryId = str("category")?.ifBlank { null }?.takeIf { other == null || fee != null }?.let { book.findCategory(it, amount > 0 && !reimbursement && other == null).id },
            reimbursement = reimbursement, fee = fee,
            otherAccountId = other?.id, otherAmount = other?.let { o -> dec("other_amount")?.let { Money.toMinor(it, o.currency) } },
            txnId = decision?.takeIf { it != "new" }?.let { requireNotNull(it.toLongOrNull()) { "transaction must be an id or \"new\"" } },
            isNew = decision == "new", cardId = card?.id, person = str("person")?.let { StatementRow.Who(book.findPerson(it)?.id) },
            externalRef = str("external_ref")?.trim()?.ifEmpty { null }, pending = str("status")?.let(::pending) ?: false,
        )
    }

    private fun RowPlan.json(index: Int, id: Long?, book: Book, links: Links) = buildJsonObject {
        put("row", index); put("status", status.name.lowercase()); put("text", row.text)
        put("date", row.date.toString())
        if (row.pending) put("pending", true)
        if (status == RowStatus.EXACT_DUPLICATE) candidates.firstOrNull()?.let { put("transaction", it.id) }
        draft?.let { d ->
            val t = d.txn
            (id ?: t.id.takeIf { it != 0L })?.let { put("transaction", it) }
            put("type", t.kind.name.lowercase())
            put("amount", t.amount.dec(book.account(t.accountId)!!.currency))
            if (t.kind == Kind.TRANSFER) {
                put("from_account", book.account(t.accountId)!!.name); put("to_account", book.account(t.toAccountId)!!.name)
                put("to_amount", t.toAmount!!.dec(book.account(t.toAccountId)!!.currency))
                t.fee?.let { put("fee", it.dec(book.account(t.accountId)!!.currency)) }
            } else {
                put("payee", d.payee); put("category", book.path(t.categoryId))
            }
            if (book.people.isNotEmpty()) put("person", book.personName(t.personId))
            row.rule?.let { put("rule", it.id) }
            book.card(t.cardId)?.let { put("card", it.label) }
            if (status == RowStatus.MATCHED && t.date != row.date) put("date_in_app", t.date.toString())
            if (status == RowStatus.MATCHED && t.note.isNotEmpty()) put("note", t.note)
        }
        reason?.let { put("reason", it); put("candidates", candidates.json(book, links)) }
    }

    private fun Rule.json(book: Book) = buildJsonObject {
        put("id", id); put("text", text)
        book.account(accountId)?.let { put("account", it.name) }
        moneyIn?.let { put("direction", if (it) "in" else "out") }
        book.payee(payeeId)?.let { put("payee", it.name) }
        book.path(categoryId)?.let { put("category", it) }
        kind?.let { put("type", it.name.lowercase()) }
        book.account(otherAccountId)?.let { put("other_account", it.name) }
        if (setsPerson) put("person", book.personName(personId))
    }

    private suspend fun saveRule(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val old = a.long("id")?.let { id -> requireNotNull(book.rules.find { it.id == id }) { "No rule with id $id" } }
        /** What a field says: its value, null if it is empty, or what the rule has if it is left out. */
        fun <T> field(name: String, before: T?, parse: (String) -> T?): T? = if (name in a) a.str(name)?.ifBlank { null }?.let(parse) else before
        val kind = field("type", old?.kind, ::kind)
        val moneyIn = field("direction", old?.moneyIn) { d -> when (d) { "in" -> true; "out" -> false; "any" -> null; else -> throw IllegalArgumentException("Unknown direction $d; use in, out or any") } }
        // Turning a rule into one for transfers leaves nothing to say about these.
        val transfer = kind == Kind.TRANSFER && old?.kind != Kind.TRANSFER
        val income = when { kind != null -> kind == Kind.INCOME; else -> moneyIn }
        val rule = Rule(
            id = old?.id ?: 0, text = a.str("text") ?: old?.text ?: throw IllegalArgumentException("text is required"),
            accountId = field("account", old?.accountId) { book.findAccount(it).id }, moneyIn = moneyIn, payeeId = old?.payeeId?.takeIf { !transfer },
            categoryId = field("category", old?.categoryId?.takeIf { !transfer }) { book.findCategory(it, income).id }, kind = kind,
            otherAccountId = field("other_account", old?.otherAccountId) { book.findAccount(it).id },
            setsPerson = if ("person" in a) !a.str("person").isNullOrBlank() else old?.setsPerson ?: false,
            personId = field("person", old?.personId) { book.findPerson(it)?.id },
        )
        val draft = RuleDraft(rule, a.str("payee"))
        val effect = repo.preview(draft)
        val apply = a.bool("apply") ?: false
        val past = when (val u = a["update_past"]) {
            null, JsonNull -> emptySet()
            is JsonArray -> u.mapTo(HashSet()) { requireNotNull((it as? JsonPrimitive)?.content?.toLongOrNull()) { "update_past must be \"all\" or a list of ids" } }
            else -> { require(a.str("update_past") == "all") { "update_past must be \"all\" or a list of ids" }; effect.changes.mapTo(HashSet()) { it.old.id } }
        }
        val saved = if (apply) repo.save(draft, past) else null
        val after = repo.currentBook()
        return buildJsonObject {
            put("applied", apply)
            if (saved != null) {
                put("rule", after.rules.first { it.id == saved.id }.json(after))
                put("changed_ids", saved.before.map { it.id }.json())
            } else {
                put("would_change", effect.changes.size)
                putJsonArray("changes") { effect.changes.take(200).forEach { add(it.json(book)) } }
            }
            put("kept_category_set_by_hand", effect.kept.take(200).map { it.id }.json())
        }
    }

    private fun RuleChange.json(book: Book) = buildJsonObject {
        put("id", old.id); put("date", old.date.toString()); put("amount", "${old.amount.dec(book.account(old.accountId)!!.currency)} ${book.account(old.accountId)!!.currency}")
        if (old.note.isNotEmpty()) put("note", old.note)
        fun change(what: String, from: String?, to: String?) { if (from != to) put(what, buildJsonObject { put("from", from); put("to", to) }) }
        change("payee", book.payee(old.payeeId)?.name, payee)
        change("category", book.path(old.categoryId), book.path(new.categoryId))
        change("type", old.kind.name.lowercase(), new.kind.name.lowercase())
        change("person", book.personName(old.personId), book.personName(new.personId))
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

    /** The filter on person. */
    private fun JsonObject.whose(book: Book): (Long?) -> Boolean {
        val anyone = "person" !in this
        val person = str("person")?.let(book::findPerson)?.id
        return { id -> anyone || id == person }
    }

    private suspend fun savePerson(a: JsonObject): JsonObject {
        val old = a.str("person")?.let { requireNotNull(repo.currentBook().findPerson(it)) { "\"${Book.ME}\" can't be renamed" } }
        val id = repo.savePerson(old?.id, a.need("name"))
        return buildJsonObject { put("id", id); put("name", repo.currentBook().personName(id)) }
    }

    private suspend fun saveCard(a: JsonObject): JsonObject {
        val book = repo.currentBook()
        val old = a.long("id")?.let { requireNotNull(book.card(it)) { "No card with id $it" } }
        val id = repo.save(
            Card(
                id = old?.id ?: 0,
                accountId = a.str("account")?.let(book::findAccount)?.id ?: old?.accountId ?: throw IllegalArgumentException("account is required"),
                personId = if ("person" in a) a.str("person")?.ifBlank { null }?.let { book.findPerson(it)?.id } else old?.personId,
                label = a.str("label") ?: old?.label ?: throw IllegalArgumentException("label is required"),
                last4 = a.str("last4") ?: old?.last4 ?: "",
                archived = a.bool("archived") ?: old?.archived ?: false,
            ),
        )
        return repo.currentBook().let { it.card(id)!!.json(it) }
    }

    private fun Card.json(book: Book) = buildJsonObject {
        put("id", id); put("label", label)
        if (last4.isNotEmpty()) put("last4", last4)
        put("account", book.account(accountId)!!.name); put("person", book.personName(personId))
        if (archived) put("archived", true)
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
                openingDate = a.date("opening_date") ?: old?.openingDate,
                archived = a.bool("archived") ?: old?.archived ?: false,
                type = when (val t = a.str("type")) { null -> old?.type ?: AccountType.REGULAR; "credit_card" -> AccountType.CREDIT_CARD; "regular" -> AccountType.REGULAR; else -> throw IllegalArgumentException("Unknown type $t; use regular or credit_card") },
                statementDay = (a.long("statement_day") ?: old?.statementDay?.toLong())?.coerceIn(0, 99)?.toInt(), dueDay = (a.long("due_day") ?: old?.dueDay?.toLong())?.coerceIn(0, 99)?.toInt(),
            ),
        )
        val bill = repo.bills().first()[id]
        val (account, balance) = repo.currentBook().balances.first { it.account.id == id }
        return buildJsonObject {
            put("id", id); put("name", account.name); put("currency", account.currency)
            put("balance", balance.dec(account.currency)); account.openingDate?.let { put("opening_date", it.toString()) }; put("archived", account.archived)
            if (account.type == AccountType.CREDIT_CARD) { put("type", "credit_card"); account.statementDay?.let { put("statement_day", it) }; account.dueDay?.let { put("due_day", it) } }
            bill?.let { put("statement", it.json(account)) }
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

    private fun Book.outstanding(expenses: List<Txn>, offsets: List<Offset>): Sum =
        Sum.of(expenses) { t -> account(t.accountId)?.let { convert(offsets.outstanding(t), it.currency, home, t.date) } }

    /** Links between reimbursements and expenses, with the currency of each linked expense's account, and the import behind each transaction. */
    private class Links(val offsets: List<Offset>, val currencies: Map<Long, String>, val imports: Map<Long, Long>, val splits: Map<Long, List<Split>>)

    private suspend fun links(book: Book): Links {
        val offsets = repo.offsets().first()
        val expenses = offsets.map { it.expenseId }.distinct().chunked(500).flatMap { repo.txns(it) }
        return Links(offsets, expenses.associate { it.id to book.account(it.accountId)!!.currency }, repo.importOf(), repo.splits().first().groupBy { it.txnId })
    }

    private fun List<Txn>.json(book: Book, links: Links) = buildJsonArray {
        val offsets = links.offsets
        val byExpense = offsets.groupBy { it.expenseId }
        val byReimbursement = offsets.groupBy { it.reimbursementId }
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
                t.fee?.let { put("fee", it.dec(currency)); put("category", book.path(t.categoryId)) }
                if (t.kind != Kind.TRANSFER) { put("payee", book.payee(t.payeeId)?.name); put("category", book.path(t.categoryId)) }
                links.splits[t.id]?.let { parts ->
                    putJsonArray("splits") {
                        parts.forEach { s -> addJsonObject { put("amount", s.amount.dec(t.origCurrency ?: currency)); put("category", book.path(s.categoryId)); if (book.people.isNotEmpty()) put("person", book.personName(s.personId)) } }
                    }
                }
                book.trip(t.tripId)?.let { put("trip", it.name) }
                if (book.people.isNotEmpty()) put("person", book.personName(t.personId))
                book.card(t.cardId)?.let { put("card", it.label) }
                if (t.autoCategory) put("automatic_category", true)
                if (t.note.isNotEmpty()) put("note", t.note)
                if (t.pending) put("status", "pending")
                t.externalRef?.let { put("external_ref", it) }
                t.toExternalRef?.let { put("to_external_ref", it) }
                links.imports[t.id]?.let { put("import_batch", it) }
                byExpense[t.id]?.let { list ->
                    put("reimbursed", list.sumOf { it.amount }.dec(currency)); put("reimbursed_by", buildJsonArray { list.forEach { add(it.reimbursementId) } })
                }
                if (t.awaiting) { put("awaiting_reimbursement", true); put("outstanding", offsets.outstanding(t).dec(currency)) }
                if (t.kind == Kind.REIMBURSEMENT) {
                    val list = byReimbursement[t.id].orEmpty()
                    putJsonArray("reimburses") {
                        list.forEach { o -> addJsonObject { put("expense", o.expenseId); put("amount", o.amount.dec(links.currencies[o.expenseId] ?: currency)); put("received", o.received.dec(currency)) } }
                    }
                    put("unlinked_amount", (t.amount - list.sumOf { it.received }).dec(currency))
                }
            }
        }
    }

    private companion object {
        const val TXN_FIELDS = """
            "type":{"type":"string","enum":["expense","income","transfer","reimbursement"],"description":"Default expense. reimbursement: money that came back for something spent; it has an expense category and reduces spending"},
            "amount":{"type":["string","number"],"description":"Positive decimal, e.g. \"12.50\", in `currency`"},
            "currency":{"type":"string","description":"ISO 4217 code of the purchase; default the account's currency. Converted automatically if different"},
            "account_amount":{"type":["string","number"],"description":"Amount actually charged in the account's currency, if known, when `currency` differs"},
            "date":{"type":"string","description":"YYYY-MM-DD; default today"},
            "card":{"type":"string","description":"Card label or last four digits, if paid by card. Sets the account and the person; empty for none"},
            "person":{"type":"string","description":"Who spent or received it, if not the card's holder: name or id, \"Me\" for the user, who is the default"},
            "account":{"type":"string","description":"Account name or id; default the card's, or else the one used last. For a transfer, the source"},
            "payee":{"type":"string","description":"Who was paid or, for income, who paid: a clean name such as \"Lidl\", not the raw text of a bank statement. Created if new; empty for none"},
            "category":{"type":"string","description":"\"Food\", \"Food/Groceries\", \"Groceries\" or an id. If omitted, the one last used with the payee. For a transfer, that of its fee"},
            "to_account":{"type":"string","description":"Transfers only: destination account"},
            "to_amount":{"type":["string","number"],"description":"Transfers between currencies: amount received; default converted automatically"},
            "note":{"type":"string","description":"Anything worth adding, such as what was bought"},
            "external_ref":{"type":"string","description":"The bank's own id for it, unique in the account; a statement with the same one then matches this transaction. Empty for none"},
            "status":{"type":"string","enum":["pending","posted"],"description":"Default posted"},
            "fee":{"type":["string","number"],"description":"Transfers only: what it cost, in the source account's currency. It is part of `amount`, which is all that left the account, and counts as spending in `category`. 0 for none"},
            "splits":{"type":"array","description":"Expenses only: divides it across categories or people. The amounts, in `currency`, must add up to `amount`. Replaces the current parts; [] makes it whole again. If only the amount changes, the parts change in proportion","items":{"type":"object","properties":{
                "amount":{"type":["string","number"]},"category":{"type":"string","description":"Default the transaction's"},"person":{"type":"string","description":"Whom this part was for; default the transaction's"}},
                "required":["amount"],"additionalProperties":false}},
            "trip":{"type":"string","description":"Trip name or id; empty for none. Default for a new expense: the trip whose dates include it"},
            "awaiting_reimbursement":{"type":"boolean","description":"Expenses only: someone will pay this back. What isn't paid back stays outstanding until this is set to false"},
            "reimburses":{"type":"array","description":"Reimbursements only: the expenses this money is for. Replaces the current list; [] unlinks all. Whatever isn't linked reduces the reimbursement's own category in the month received","items":{"type":"object","properties":{
                "expense":{"type":"integer","description":"Transaction id"},
                "amount":{"type":["string","number"],"description":"What this takes off the expense, in the currency of the expense's account; default as much as possible"},
                "received":{"type":["string","number"],"description":"Only if the money came into an account in another currency: the part of it used for this expense, in that currency"}},
                "required":["expense"],"additionalProperties":false}}"""
    }
}

private fun kind(s: String): Kind = Kind.entries.find { it.name.equals(s, ignoreCase = true) }
    ?: throw IllegalArgumentException("Unknown type $s; use expense, income, transfer or reimbursement")

private fun Book.findAccount(ref: String): Account = accounts.find { it.name.equals(ref.trim(), ignoreCase = true) }
    ?: ref.toLongOrNull()?.let(::account)
    ?: throw IllegalArgumentException("No account \"$ref\"; accounts are: ${activeAccounts.joinToString { it.name }}")

/** Null for the user. */
private fun Book.findPerson(ref: String): Person? {
    if (ref.trim().equals(Book.ME, ignoreCase = true)) return null
    return people.find { it.name.equals(ref.trim(), ignoreCase = true) } ?: person(ref.toLongOrNull())
        ?: throw IllegalArgumentException("No person \"$ref\"; people are: ${(listOf(Book.ME) + people.map { it.name }).joinToString()}. Add someone with save_person")
}

/** By label, last four digits (also at the end of a masked number) or id. Errors don't repeat [ref], which could be a whole card number. */
private fun Book.findCard(ref: String): Card {
    val s = ref.trim()
    cards.find { it.label.equals(s, ignoreCase = true) }?.let { return it }
    val digits = s.takeLast(4).takeIf { it.length == 4 && it.all(Char::isDigit) }
    val matches = cards.filter { digits != null && it.last4 == digits }.let { all -> all.filter { !it.archived }.ifEmpty { all } }
    if (matches.size == 1) return matches.single()
    val options = cards.filter { !it.archived }.joinToString { c -> c.label + if (c.last4.isEmpty()) "" else " (${c.last4})" }
    require(matches.isEmpty()) { "Several cards end in these digits; use the label. Cards are: $options" }
    return card(s.toLongOrNull()) ?: throw IllegalArgumentException("No such card; cards are: ${options.ifEmpty { "none yet, add one with save_card" }}")
}

private fun Book.findTrip(ref: String): Trip = trips.find { it.name.equals(ref.trim(), ignoreCase = true) } ?: trip(ref.toLongOrNull())
    ?: throw IllegalArgumentException("No trip \"$ref\"; " + if (trips.isEmpty()) "add one with save_trip" else "trips are: ${trips.joinToString { it.name }}")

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

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.need(key: String): String = requireNotNull(str(key)) { "$key is required" }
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
