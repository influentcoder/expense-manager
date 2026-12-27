package com.influentcoder.expenses.data

import android.content.Context
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.Transaction
import androidx.room3.ColumnTypeConverters
import androidx.room3.Update
import androidx.room3.Upsert
import androidx.sqlite.driver.AndroidSQLiteDriver
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

@Dao
abstract class ExpenseDao {
    @Query(
        """SELECT a.*, a.opening
             + COALESCE((SELECT SUM(CASE kind WHEN 'INCOME' THEN amount ELSE -amount END) FROM txn WHERE accountId = a.id), 0)
             + COALESCE((SELECT SUM(toAmount) FROM txn WHERE toAccountId = a.id), 0) AS balance
           FROM account a ORDER BY a.id""",
    )
    abstract fun accounts(): Flow<List<AccountBalance>>

    @Query("SELECT * FROM category ORDER BY id")
    abstract fun categories(): Flow<List<Category>>

    @Query("SELECT * FROM rate ORDER BY day")
    abstract fun rates(): Flow<List<Rate>>

    @Query("SELECT * FROM txn WHERE date BETWEEN :from AND :to ORDER BY date DESC, id DESC")
    abstract fun between(from: LocalDate, to: LocalDate): Flow<List<Txn>>

    @Query(
        """SELECT categoryId FROM txn WHERE categoryId IS NOT NULL AND kind = 'EXPENSE' AND date >= :since
           GROUP BY categoryId ORDER BY COUNT(*) DESC, MAX(id) DESC LIMIT :limit""",
    )
    abstract fun frequentCategories(since: LocalDate, limit: Int): Flow<List<Long>>

    @Query("SELECT * FROM txn WHERE id IN (:ids)")
    abstract suspend fun txns(ids: List<Long>): List<Txn>

    @Query("SELECT EXISTS(SELECT 1 FROM txn WHERE accountId = :id OR toAccountId = :id)")
    abstract suspend fun accountInUse(id: Long): Boolean

    @Query("SELECT COUNT(*) FROM account")
    abstract suspend fun accountCount(): Int

    @Upsert abstract suspend fun upsert(txns: List<Txn>): List<Long>
    @Insert abstract suspend fun insert(a: Account): Long
    @Update abstract suspend fun update(a: Account)
    @Insert abstract suspend fun insert(c: Category): Long
    @Update abstract suspend fun update(c: Category)
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract suspend fun putRates(r: List<Rate>)

    @Query("DELETE FROM rate WHERE currency IN (:currencies)")
    abstract suspend fun deleteRates(currencies: Collection<String>)

    /** Adds [rates], dropping older ones for the currencies in [forget]. */
    @Transaction
    open suspend fun putRates(rates: List<Rate>, forget: Collection<String>) {
        deleteRates(forget)
        putRates(rates)
    }

    @Query("DELETE FROM txn WHERE id IN (:ids)")
    abstract suspend fun deleteTxns(ids: List<Long>)

    @Transaction
    open suspend fun seed(accounts: List<Account>, categories: List<Pair<Category, List<Category>>>) {
        if (accountCount() > 0) return
        accounts.forEach { insert(it) }
        categories.forEach { (top, subs) ->
            val id = insert(top)
            subs.forEach { insert(it.copy(parentId = id, income = top.income)) }
        }
    }
}

@Database(entities = [Account::class, Category::class, Txn::class, Rate::class], version = 1)
@ColumnTypeConverters(Converters::class)
abstract class ExpenseDb : RoomDatabase() {
    abstract fun dao(): ExpenseDao

    companion object {
        const val NAME = "expenses.db"
        fun open(context: Context): ExpenseDb =
            Room.databaseBuilder<ExpenseDb>(context, NAME).setDriver(AndroidSQLiteDriver()).build()
    }
}

object Seed {
    fun accounts(currency: String) = listOf(Account(name = "Bank", currency = currency), Account(name = "Cash", currency = currency))

    val categories: List<Pair<Category, List<Category>>> = listOf(
        top("🍽️", "Food", "🛒 Groceries", "🍜 Restaurants", "☕ Coffee", "🥡 Takeaway"),
        top("🚆", "Transport", "🚇 Public transport", "🚕 Taxi", "⛽ Fuel", "🅿️ Parking"),
        top("🏠", "Home", "🔑 Rent", "💡 Utilities", "📶 Internet & phone", "🛋️ Furniture"),
        top("🛍️", "Shopping", "👕 Clothes", "💻 Electronics", "🎁 Gifts"),
        top("🩺", "Health", "👩‍⚕️ Doctor", "💊 Pharmacy", "🏋️ Fitness"),
        top("🎬", "Fun", "📺 Subscriptions", "🍻 Going out", "🎨 Hobbies"),
        top("✈️", "Travel", "🛫 Flights", "🏨 Hotels", "🗺️ Activities"),
        top("📦", "Other"),
        top("💼", "Salary", income = true),
        top("↩️", "Refund", income = true),
        top("📈", "Interest", income = true),
        top("💰", "Other income", income = true),
    )

    private fun top(emoji: String, name: String, vararg subs: String, income: Boolean = false) =
        Category(name = name, emoji = emoji, income = income) to
            subs.map { Category(name = it.substringAfter(' '), emoji = it.substringBefore(' ')) }
}
