package com.influentcoder.expenses

import android.database.sqlite.SQLiteDatabase
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Prefs
import com.influentcoder.expenses.data.Repo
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
}
