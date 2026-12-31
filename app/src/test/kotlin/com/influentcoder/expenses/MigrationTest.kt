package com.influentcoder.expenses

import android.database.sqlite.SQLiteDatabase
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Offset
import com.influentcoder.expenses.data.Prefs
import com.influentcoder.expenses.data.AccountType
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.data.SpendingSum
import com.influentcoder.expenses.data.spending
import com.influentcoder.expenses.data.Rule
import com.influentcoder.expenses.data.RuleDraft
import com.influentcoder.expenses.data.RowStatus
import com.influentcoder.expenses.data.StatementRow
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Opens databases as earlier versions of the app left them. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class MigrationTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun create(version: Int, vararg rows: String) {
        val schema = Json.parseToJsonElement(File("schemas/${ExpenseDb::class.java.name}/$version.json").readText()).jsonObject.getValue("database").jsonObject
        val file = context.getDatabasePath(ExpenseDb.NAME).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            schema.getValue("entities").jsonArray.map { it.jsonObject }.forEach { e ->
                val table = e.getValue("tableName").jsonPrimitive.content
                fun run(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", table))
                run(e.getValue("createSql").jsonPrimitive.content)
                e["indices"]?.jsonArray?.forEach { run(it.jsonObject.getValue("createSql").jsonPrimitive.content) }
            }
            schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            rows.forEach(db::execSQL)
            db.version = version
        }
    }

    @Test fun `version 1 keeps its data and gains payees`() = runBlocking {
        create(
            1,
            "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000), (2, 'N26', 'EUR', 0)",
            "INSERT INTO category(id, name, emoji, income) VALUES (1, 'Food', '🍽️', 0)",
            "INSERT INTO txn(id, kind, date, accountId, amount, categoryId, note, viaAi, createdAt) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 1, 'Kopi', 1, 5)",
            "INSERT INTO txn(id, kind, date, accountId, amount, toAccountId, toAmount, note, createdAt) VALUES (8, 'TRANSFER', '2026-12-28', 1, 1500, 2, 1000, '', 6)",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        assertEquals(listOf("DBS" to 7250L, "N26" to 1000L), repo.currentBook().balances.map { it.account.name to it.balance })
        val day = LocalDate.of(2026, 12, 28)
        val old = repo.between(day, day).first().single { it.id == 7L }
        assertEquals(listOf<Any?>("Kopi", true, 1L, null), listOf(old.note, old.viaAi, old.categoryId, old.payeeId))
        repo.save(Draft(old, "Ya Kun"))
        assertEquals("Ya Kun" to 1L, repo.currentBook().payees.single().let { it.payee.name to it.expenseCategoryId })
    }

    @Test fun `version 2 keeps its payees and gains statements`() = runBlocking {
        create(
            2,
            "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000)",
            "INSERT INTO payee(id, name) VALUES (3, 'Ya Kun')",
            "INSERT INTO txn(id, kind, date, accountId, amount, payeeId, note, createdAt) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 3, '', 5)",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        val row = StatementRow(LocalDate.of(2026, 12, 29), -1250, "YA KUN KAYA")
        val result = repo.importStatement(1, listOf(row), null, apply = true)
        assertEquals(mapOf(0 to 7L) to 8750L, result.ids to result.balance)
        assertEquals(1, repo.currentBook().payees.single().uses)
    }

    @Test fun `version 3 keeps refunds as income`() = runBlocking {
        create(
            3,
            "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000)",
            "INSERT INTO category(id, name, emoji, income) VALUES (1, 'Food', '', 0), (2, 'Refund', '', 1)",
            "INSERT INTO txn(id, kind, date, accountId, amount, categoryId, note, createdAt) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 1, '', 5), (8, 'INCOME', '2026-12-29', 1, 250, 2, '', 5)",
            "INSERT INTO bank_line(accountId, txnId, date, amount, text) VALUES (1, 7, '2026-12-28', -1250, 'KIOSK')",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        val day = LocalDate.of(2026, 12, 28)
        val txns = repo.between(day, day.plusDays(1)).first().associateBy { it.id }
        assertEquals(listOf(Kind.EXPENSE, Kind.INCOME), listOf(7L, 8L).map { txns.getValue(it).kind })
        assertEquals(listOf(7L), repo.onStatement(day, day).first())
        repo.save(Draft(txns.getValue(8).copy(kind = Kind.REIMBURSEMENT, categoryId = 1), offsets = listOf(Offset(8, 7, 250, 250))))
        assertEquals("the balance doesn't change", 9000L, repo.currentBook().balances.single().balance)
    }

    @Test fun `version 4 keeps what is linked to transactions, which are moved to a new table`() = runBlocking {
        create(
            4,
            "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000)",
            "INSERT INTO category(id, name, emoji, income) VALUES (1, 'Food', '', 0)",
            "INSERT INTO payee(id, name) VALUES (3, 'Ya Kun')",
            "INSERT INTO txn(id, kind, date, accountId, amount, categoryId, payeeId, note, viaAi, createdAt, awaiting) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 1, 3, 'Kopi (Anna)', 1, 5, 1), " +
                "(8, 'REIMBURSEMENT', '2026-12-29', 1, 250, 1, NULL, '', 0, 6, 0)",
            "INSERT INTO bank_line(accountId, txnId, date, amount, text) VALUES (1, 7, '2026-12-28', -1250, 'KIOSK')",
            "INSERT INTO reimbursement(reimbursementId, expenseId, received, amount) VALUES (8, 7, 250, 250)",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        val day = LocalDate.of(2026, 12, 28)
        assertEquals(listOf(Offset(8, 7, 250, 250)), repo.offsets().first())
        assertEquals(listOf(7L), repo.onStatement(day, day).first())
        val t = repo.between(day, day).first().single()
        assertEquals(listOf<Any?>("Kopi (Anna)", true, true, 1L, 3L, 5L, null, null), listOf(t.note, t.viaAi, t.awaiting, t.categoryId, t.payeeId, t.createdAt, t.personId, t.cardId))
        assertEquals(9000L, repo.currentBook().balances.single().balance)
        repo.assignNames(repo.namesInNotes().first().map { it to it.name })
        assertEquals("and so does the conversion", listOf(7L) to 1, repo.onStatement(day, day).first() to repo.offsets().first().size)
    }

    @Test fun `version 5 keeps its imports, which are then posted and can't be undone`() = runBlocking {
        create(
            5,
            "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000)",
            "INSERT INTO person(id, name) VALUES (2, 'Anna')",
            "INSERT INTO card(id, accountId, personId, label, last4) VALUES (4, 1, 2, 'Visa', '1234')",
            "INSERT INTO txn(id, kind, date, accountId, amount, note, createdAt, personId, cardId) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 'Kopi', 5, 2, 4), (8, 'REIMBURSEMENT', '2026-12-29', 1, 250, '', 6, 2, NULL)",
            "INSERT INTO bank_line(accountId, txnId, date, amount, text) VALUES (1, 7, '2026-12-28', -1250, 'KIOSK')",
            "INSERT INTO reimbursement(reimbursementId, expenseId, received, amount) VALUES (8, 7, 250, 250)",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        val day = LocalDate.of(2026, 12, 28)
        val t = repo.between(day, day).first().single()
        assertEquals(listOf<Any?>(2L, 4L, false, null), listOf(t.personId, t.cardId, t.pending, t.externalRef))
        assertEquals(1 to listOf(7L), repo.offsets().first().size to repo.onStatement(day, day).first())
        val row = StatementRow(day, -1250, "KIOSK", externalRef = "R1")
        assertEquals(RowStatus.EXACT_DUPLICATE, repo.importStatement(1, listOf(row), null, apply = true).rows.single().status)
        assertEquals(emptyList<Any>() to 9000L, repo.imports().first() to repo.currentBook().balances.single().balance)
    }

    @Test fun `version 6 dates opening balances by the first transaction`() = runBlocking {
        create(
            6,
            "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000), (2, 'Cash', 'SGD', 0), (3, 'Unused', 'SGD', 500)",
            "INSERT INTO txn(id, kind, date, accountId, amount, note, createdAt) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, '', 5)",
            "INSERT INTO txn(id, kind, date, accountId, amount, toAccountId, toAmount, note, createdAt) VALUES (8, 'TRANSFER', '2026-12-29', 1, 100, 2, 100, '', 5)",
            "INSERT INTO import_batch(id, accountId, createdAt) VALUES (1, 1, 5)",
            "INSERT INTO bank_line(accountId, txnId, date, amount, text, batchId) VALUES (1, 7, '2026-12-30', -1250, 'KIOSK', 1)",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        val book = repo.currentBook()
        assertEquals(listOf(LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 29), null), book.accounts.map { it.openingDate })
        assertEquals(listOf(8650L, 100L, 500L), book.balances.map { it.balance })
        assertEquals(1, repo.imports().first().size)
        assertEquals("by the bank's date", listOf(9900L, 8650L), listOf(29, 30).map { repo.ledger(1).first().balanceOn(LocalDate.of(2026, 12, it)) })
    }

    @Test fun `version 7 gets rules, and takes every category as set by hand`() = runBlocking {
        create(
            7,
            "INSERT INTO account(id, name, currency, opening, openingDate) VALUES (1, 'DBS', 'SGD', 10000, '2026-12-01')",
            "INSERT INTO category(id, name, emoji, income) VALUES (4, 'Food', 'x', 0), (5, 'Fun', 'y', 0)",
            "INSERT INTO txn(id, kind, date, accountId, amount, categoryId, note, viaAi, createdAt) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 4, 'KIOSK EAST', 1, 5), (8, 'EXPENSE', '2026-12-28', 1, 900, NULL, 'KIOSK EAST', 1, 5)",
            "INSERT INTO checkpoint(accountId, date, balance) VALUES (1, '2026-12-28', 7850)",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        assertEquals(true, repo.checks(1).first().single().matches)
        val effect = repo.preview(RuleDraft(Rule(text = "Kiosk", categoryId = 5)))
        assertEquals(listOf(8L) to listOf(7L), effect.changes.map { it.old.id } to effect.kept.map { it.id })
    }

    @Test fun `version 8 keeps everything, with regular accounts and nothing split`() = runBlocking {
        create(
            8,
            "INSERT INTO account(id, name, currency, opening, openingDate) VALUES (1, 'DBS', 'SGD', 10000, '2026-12-01'), (2, 'Cash', 'SGD', 0, NULL)",
            "INSERT INTO category(id, name, emoji, income) VALUES (4, 'Food', 'x', 0)",
            "INSERT INTO payee(id, name) VALUES (3, 'Kiosk')",
            "INSERT INTO txn(id, kind, date, accountId, amount, categoryId, payeeId, note, createdAt, autoCategory) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 4, 3, '', 5, 1)",
            "INSERT INTO txn(id, kind, date, accountId, amount, toAccountId, toAmount, note, createdAt) VALUES (8, 'TRANSFER', '2026-12-29', 1, 100, 2, 100, '', 5)",
            "INSERT INTO txn(id, kind, date, accountId, amount, categoryId, note, createdAt) VALUES (9, 'REIMBURSEMENT', '2026-12-30', 1, 250, 4, '', 5)",
            "INSERT INTO reimbursement(reimbursementId, expenseId, received, amount) VALUES (9, 7, 250, 250)",
            "INSERT INTO import_batch(id, accountId, createdAt) VALUES (1, 1, 5)",
            "INSERT INTO bank_line(accountId, txnId, date, amount, text, batchId) VALUES (1, 7, '2026-12-30', -1250, 'KIOSK', 1)",
            "INSERT INTO rule(id, text, payeeId) VALUES (1, 'KIOSK', 3)",
        )
        val repo = Repo(ExpenseDb.open(context).dao(), Prefs(context), CoroutineScope(Dispatchers.Default))
        val book = repo.currentBook()
        assertEquals(listOf(8900L, 100L), book.balances.map { it.balance })
        assertEquals(listOf(AccountType.REGULAR, AccountType.REGULAR), book.accounts.map { it.type })
        assertEquals(listOf(1, 1, 1), listOf(repo.offsets().first().size, repo.imports().first().size, book.rules.size))
        assertEquals(true, repo.txns(listOf(7)).single().autoCategory)
        assertEquals(1000L, SpendingSum.of(book.spending(repo.txns(listOf(7, 8, 9)), repo.offsets().first(), repo.splits().first(), "SGD")).net)
    }
}
