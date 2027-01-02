package com.influentcoder.expenses.data

import android.content.Context
import androidx.room3.AutoMigration
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Embedded
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.Transaction
import androidx.room3.ColumnTypeConverters
import androidx.room3.Update
import androidx.room3.Upsert
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.sqlite.driver.AndroidSQLiteDriver
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

@Dao
abstract class ExpenseDao {
    @Query(
        """SELECT a.*, a.opening
             + COALESCE((SELECT SUM(CASE WHEN kind IN ('INCOME', 'REIMBURSEMENT') THEN amount ELSE -amount END) FROM txn WHERE accountId = a.id), 0)
             + COALESCE((SELECT SUM(toAmount) FROM txn WHERE toAccountId = a.id), 0) AS balance
           FROM account a ORDER BY a.id""",
    )
    abstract fun accounts(): Flow<List<AccountBalance>>

    @Query("SELECT * FROM category ORDER BY id")
    abstract fun categories(): Flow<List<Category>>

    @Query(
        """SELECT p.*, (SELECT COUNT(*) FROM txn WHERE payeeId = p.id) AS uses,
             (SELECT categoryId FROM txn WHERE payeeId = p.id AND kind IN ('EXPENSE', 'REIMBURSEMENT') AND categoryId IS NOT NULL
              ORDER BY date DESC, id DESC LIMIT 1) AS expenseCategoryId,
             (SELECT categoryId FROM txn WHERE payeeId = p.id AND kind = 'INCOME' AND categoryId IS NOT NULL
              ORDER BY date DESC, id DESC LIMIT 1) AS incomeCategoryId
           FROM payee p ORDER BY uses DESC, p.name""",
    )
    abstract fun payees(): Flow<List<PayeeInfo>>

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

    @Query("SELECT EXISTS(SELECT 1 FROM txn WHERE accountId = :id OR toAccountId = :id) OR EXISTS(SELECT 1 FROM checkpoint WHERE accountId = :id)")
    abstract suspend fun accountInUse(id: Long): Boolean

    @Query("SELECT MIN(date) FROM txn WHERE accountId = :id OR toAccountId = :id")
    abstract suspend fun firstDay(id: Long): LocalDate?

    @Query("SELECT * FROM txn WHERE accountId = :id OR toAccountId = :id")
    abstract fun ofAccount(id: Long): Flow<List<Txn>>

    /** When the bank booked what is on its statements. */
    @Query("SELECT txnId, date FROM bank_line WHERE accountId = :account AND pending = 0")
    abstract fun booked(account: Long): Flow<List<Booked>>

    @Query("SELECT * FROM checkpoint ORDER BY date")
    abstract fun checkpoints(): Flow<List<Checkpoint>>

    @Query("SELECT id FROM checkpoint WHERE accountId = :account AND date = :date")
    abstract suspend fun checkpointOn(account: Long, date: LocalDate): Long?

    @Upsert abstract suspend fun upsert(c: Checkpoint): Long

    @Query("DELETE FROM checkpoint WHERE id = :id")
    abstract suspend fun deleteCheckpoint(id: Long)

    @Query("SELECT COUNT(*) FROM account")
    abstract suspend fun accountCount(): Int

    @Upsert abstract suspend fun upsert(txns: List<Txn>): List<Long>
    @Insert abstract suspend fun insert(a: Account): Long
    @Update abstract suspend fun update(a: Account)
    @Insert abstract suspend fun insert(c: Category): Long
    @Update abstract suspend fun update(c: Category)
    @Insert abstract suspend fun insert(p: Payee): Long
    @Update abstract suspend fun update(p: Payee)
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract suspend fun putRates(r: List<Rate>)

    @Query("SELECT * FROM person ORDER BY name")
    abstract fun people(): Flow<List<Person>>

    @Query("SELECT * FROM trip ORDER BY COALESCE(startDate, '9999') DESC, id DESC")
    abstract fun trips(): Flow<List<Trip>>

    @Insert abstract suspend fun insert(t: Trip): Long
    @Update abstract suspend fun update(t: Trip)

    @Query("DELETE FROM trip WHERE id = :id")
    abstract suspend fun deleteTrip(id: Long)

    @Query("SELECT * FROM txn WHERE tripId = :id ORDER BY date DESC, id DESC")
    abstract fun ofTrip(id: Long): Flow<List<Txn>>

    @Query("SELECT * FROM split ORDER BY txnId, position")
    abstract fun splits(): Flow<List<Split>>

    @Query("SELECT * FROM split WHERE txnId IN (:ids) ORDER BY txnId, position")
    abstract suspend fun splitsOf(ids: List<Long>): List<Split>

    @Query("DELETE FROM split WHERE txnId = :id")
    abstract suspend fun deleteSplits(id: Long)

    @Insert abstract suspend fun insertSplits(splits: List<Split>)

    /** Replaces the parts of each transaction, by position; null leaves them as they are. */
    @Transaction
    open suspend fun putSplits(ids: List<Long>, splits: List<List<Split>?>) = splits.forEachIndexed { i, list ->
        if (list != null) {
            deleteSplits(ids[i])
            insertSplits(list.mapIndexed { n, s -> s.copy(txnId = ids[i], position = n) })
        }
    }

    /** The category that the fee of a transfer was last given. */
    @Query("SELECT categoryId FROM txn WHERE kind = 'TRANSFER' AND fee IS NOT NULL AND categoryId IS NOT NULL ORDER BY date DESC, id DESC LIMIT 1")
    abstract suspend fun feeCategory(): Long?

    @Query("SELECT * FROM rule ORDER BY text COLLATE NOCASE, id")
    abstract fun rules(): Flow<List<Rule>>

    @Insert abstract suspend fun insert(r: Rule): Long
    @Update abstract suspend fun update(r: Rule)

    @Query("DELETE FROM rule WHERE id = :id")
    abstract suspend fun deleteRule(id: Long)

    @Query("SELECT txnId, text FROM bank_line")
    abstract suspend fun printed(): List<Printed>

    /** Saves a rule, with a payee to create for it, and what it changes about [txns], which are all of that payee. */
    @Transaction
    open suspend fun save(r: Rule, newPayee: String?, txns: List<Txn>, splits: List<List<Split>?>): Pair<Long, Long?> {
        val payee = newPayee?.let { insert(Payee(name = it)) }
        val rule = if (payee == null) r else r.copy(payeeId = payee)
        val id = if (rule.id == 0L) insert(rule) else rule.id.also { update(rule) }
        upsert(if (payee == null) txns else txns.map { it.copy(payeeId = payee) })
        putSplits(txns.map { it.id }, splits)
        return id to payee
    }

    @Transaction
    open suspend fun undo(r: RuleSaved, before: List<Txn>, splits: List<List<Split>?>) {
        upsert(before)
        putSplits(before.map { it.id }, splits)
        if (r.previous != null) update(r.previous) else deleteRule(r.id)
        r.newPayee?.let { deletePayeeIfUnused(it) }
    }

    @Query("SELECT * FROM card ORDER BY accountId, id")
    abstract fun cards(): Flow<List<Card>>

    @Insert abstract suspend fun insert(p: Person): Long
    @Update abstract suspend fun update(p: Person)
    @Insert abstract suspend fun insert(c: Card): Long
    @Update abstract suspend fun update(c: Card)

    @Query("UPDATE txn SET personId = :to WHERE personId = :from")
    abstract suspend fun moveTxns(from: Long, to: Long?)

    @Query("UPDATE card SET personId = :to WHERE personId = :from")
    abstract suspend fun moveCards(from: Long, to: Long?)

    @Query("UPDATE split SET personId = :to WHERE personId = :from")
    abstract suspend fun movePersonSplits(from: Long, to: Long?)

    @Query("UPDATE rule SET personId = :to WHERE personId = :from")
    abstract suspend fun movePersonRules(from: Long, to: Long?)

    @Query("DELETE FROM person WHERE id = :id")
    abstract suspend fun deletePerson(id: Long)

    @Transaction
    open suspend fun mergePerson(from: Long, into: Long?) {
        moveTxns(from, into)
        moveCards(from, into)
        movePersonRules(from, into)
        movePersonSplits(from, into)
        deletePerson(from)
    }

    @Query("SELECT EXISTS(SELECT 1 FROM txn WHERE personId = :id) OR EXISTS(SELECT 1 FROM card WHERE personId = :id) OR EXISTS(SELECT 1 FROM rule WHERE personId = :id) OR EXISTS(SELECT 1 FROM split WHERE personId = :id)")
    abstract suspend fun personInUse(id: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM txn WHERE cardId = :id)")
    abstract suspend fun cardInUse(id: Long): Boolean

    @Query("DELETE FROM card WHERE id = :id")
    abstract suspend fun deleteCard(id: Long)

    @Query("SELECT * FROM txn WHERE note LIKE '%(%)' OR note LIKE '%(%) ' ORDER BY date DESC, id DESC")
    abstract fun notesInBrackets(): Flow<List<Txn>>

    /** Saves [txns] for the people named at the same position, null being the user. Returns the people it had to create. */
    @Transaction
    open suspend fun assign(txns: List<Txn>, names: List<String?>): List<Long> {
        val ids = people().first().associateTo(HashMap()) { it.name.lowercase() to it.id }
        val created = ArrayList<Long>()
        upsert(txns.zip(names) { t, name -> t.copy(personId = name?.let { n -> ids.getOrPut(n.lowercase()) { insert(Person(name = n)).also(created::add) } }) })
        return created
    }

    /**
     * Saves transactions along with what comes with them, by position: the name of a payee to create, the expenses it
     * reimburses and its parts (null leaves those as they are), and, if [lines] isn't empty, the statement row behind it. The lines
     * become part of [batch].
     */
    @Transaction
    open suspend fun save(txns: List<Txn>, newPayees: List<String?>, offsets: List<List<Offset>?>, splits: List<List<Split>?>, lines: List<BankLine> = emptyList(), batch: ImportBatch? = null): Saved {
        val created = HashMap<String, Long>()
        val complete = txns.zip(newPayees) { t, name ->
            if (name == null) t else t.copy(payeeId = created.getOrPut(name.lowercase()) { insert(Payee(name = name)) })
        }
        val ids = upsert(complete).zip(txns) { id, t -> if (t.id != 0L) t.id else id }
        offsets.forEachIndexed { i, list ->
            if (list != null) {
                deleteOffsets(ids[i])
                insertOffsets(list.map { it.copy(reimbursementId = ids[i]) })
            }
        }
        putSplits(ids, splits)
        val batchId = batch?.let { insert(it) }
        insert(lines.mapIndexed { i, l -> l.copy(txnId = ids[i], batchId = batchId, newTxn = Snapshot.of(complete[i])) })
        return Saved(ids, batchId)
    }

    @Insert abstract suspend fun insert(b: ImportBatch): Long

    @Query("SELECT * FROM txn WHERE externalRef IN (:refs) OR toExternalRef IN (:refs)")
    abstract suspend fun withRefs(refs: List<String>): List<Txn>

    @Query(
        """SELECT b.*, COUNT(*) AS total, SUM(CASE WHEN l.oldTxn IS NULL THEN 1 ELSE 0 END) AS created, MIN(l.date) AS firstDay, MAX(l.date) AS lastDay
           FROM import_batch b JOIN bank_line l ON l.batchId = b.id GROUP BY b.id ORDER BY b.id DESC""",
    )
    abstract fun imports(): Flow<List<ImportInfo>>

    @Query("SELECT id FROM import_batch")
    abstract suspend fun batchIds(): List<Long>

    @Query("SELECT txnId, MAX(batchId) AS batchId FROM bank_line WHERE batchId IS NOT NULL GROUP BY txnId")
    abstract suspend fun batches(): List<BatchOfTxn>

    @Query("SELECT * FROM bank_line WHERE batchId = :batch ORDER BY id")
    abstract suspend fun linesOf(batch: Long): List<BankLine>

    /** Rows of later imports that are about the same transactions. */
    @Query("SELECT later.* FROM bank_line later JOIN bank_line l ON l.txnId = later.txnId WHERE l.batchId = :batch AND later.id > l.id AND later.batchId IS NOT l.batchId")
    abstract suspend fun linesAfter(batch: Long): List<BankLine>

    @Query("DELETE FROM txn WHERE id IN (SELECT txnId FROM bank_line WHERE batchId = :batch AND oldTxn IS NULL)")
    abstract suspend fun deleteCreatedBy(batch: Long)

    @Query("DELETE FROM import_batch WHERE id = :batch")
    abstract suspend fun deleteBatch(batch: Long)

    @Query("DELETE FROM payee WHERE id = :id AND NOT EXISTS (SELECT 1 FROM txn WHERE payeeId = :id) AND NOT EXISTS (SELECT 1 FROM rule WHERE payeeId = :id)")
    abstract suspend fun deletePayeeIfUnused(id: Long)

    /** Removes a batch with its rows and the transactions it created, and saves [restored] over those it changed. */
    @Transaction
    open suspend fun undo(batch: Long, restored: List<Txn>, splits: List<List<Split>?>, payees: Collection<Long>) {
        deleteCreatedBy(batch)
        deleteBatch(batch)
        upsert(restored)
        putSplits(restored.map { it.id }, splits)
        payees.forEach { deletePayeeIfUnused(it) }
    }

    @Query("SELECT * FROM reimbursement")
    abstract fun offsets(): Flow<List<Offset>>

    @Query("DELETE FROM reimbursement WHERE reimbursementId = :id")
    abstract suspend fun deleteOffsets(id: Long)

    @Insert abstract suspend fun insertOffsets(offsets: List<Offset>)

    @Query(
        """SELECT * FROM txn t WHERE awaiting = 1 AND kind = 'EXPENSE'
             AND amount > COALESCE((SELECT SUM(amount) FROM reimbursement WHERE expenseId = t.id), 0)
           ORDER BY date DESC, id DESC""",
    )
    abstract fun awaiting(): Flow<List<Txn>>

    @Query("SELECT * FROM txn WHERE kind = 'INCOME' AND categoryId = :category ORDER BY date DESC, id DESC")
    abstract fun income(category: Long): Flow<List<Txn>>

    @Query("SELECT * FROM bank_line WHERE accountId = :account")
    abstract suspend fun bankLines(account: Long): List<BankLine>

    @Query("SELECT l.text, t.payeeId FROM bank_line l JOIN txn t ON t.id = l.txnId WHERE t.payeeId IS NOT NULL ORDER BY l.date, l.id")
    abstract suspend fun payeesOnStatements(): List<PayeeOnStatement>

    @Query("SELECT DISTINCT l.txnId FROM bank_line l JOIN txn t ON t.id = l.txnId WHERE l.pending = 0 AND t.date BETWEEN :from AND :to")
    abstract fun onStatement(from: LocalDate, to: LocalDate): Flow<List<Long>>

    @Insert abstract suspend fun insert(lines: List<BankLine>)

    @Query("UPDATE txn SET payeeId = :to WHERE payeeId = :from")
    abstract suspend fun movePayee(from: Long, to: Long)

    @Query("UPDATE rule SET payeeId = :to WHERE payeeId = :from")
    abstract suspend fun movePayeeRules(from: Long, to: Long)

    @Query("DELETE FROM payee WHERE id = :id")
    abstract suspend fun deletePayee(id: Long)

    @Transaction
    open suspend fun mergePayee(from: Long, into: Long) {
        movePayee(from, into)
        movePayeeRules(from, into)
        deletePayee(from)
    }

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

    @Query("SELECT * FROM bank_line WHERE txnId IN (:ids)")
    abstract suspend fun bankLinesOf(ids: List<Long>): List<BankLine>

    @Transaction
    open suspend fun delete(ids: List<Long>): Deleted {
        val gone = ids.toSet()
        val deleted = Deleted(txns(ids), bankLinesOf(ids), offsets().first().filter { it.reimbursementId in gone || it.expenseId in gone }, splitsOf(ids))
        deleteTxns(ids)
        return deleted
    }

    @Transaction
    open suspend fun restore(d: Deleted) {
        upsert(d.txns)
        // An import that was undone in the meantime is gone for good.
        val batches = batchIds().toSet()
        insert(d.lines.map { if (it.batchId in batches) it else it.copy(batchId = null) })
        insertOffsets(d.offsets)
        insertSplits(d.splits)
    }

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

/** Deleted transactions and what went with them, to be able to undo it. */
class Deleted(val txns: List<Txn>, val lines: List<BankLine>, val offsets: List<Offset>, val splits: List<Split>)

class Saved(val ids: List<Long>, val batchId: Long?)

/** An import, with how many rows it saved, how many of those became new transactions, and the days they cover. */
class ImportInfo(@Embedded val batch: ImportBatch, val total: Int, val created: Int, val firstDay: LocalDate, val lastDay: LocalDate)

class Booked(val txnId: Long, val date: LocalDate)

class BatchOfTxn(val txnId: Long, val batchId: Long)

class Printed(val txnId: Long, val text: String)

class PayeeOnStatement(val text: String, val payeeId: Long)

/** An opening balance used to be the one before the first transaction, so that is its date. */
class DateOpeningBalances : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) =
        connection.execSQL("UPDATE account SET openingDate = (SELECT MIN(date) FROM txn WHERE accountId = account.id OR toAccountId = account.id)")
}

@Database(
    entities = [Account::class, Checkpoint::class, Category::class, Payee::class, Person::class, Card::class, Txn::class, ImportBatch::class, BankLine::class, Offset::class, Rate::class, Rule::class, Trip::class, Split::class],
    version = ExpenseDb.VERSION,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7, spec = DateOpeningBalances::class), AutoMigration(from = 7, to = 8), AutoMigration(from = 8, to = 9)],
)
@ColumnTypeConverters(Converters::class)
abstract class ExpenseDb : RoomDatabase() {
    abstract fun dao(): ExpenseDao

    companion object {
        const val NAME = "expenses.db"

        /** A new one needs a stored backup in the tests, see BackupTest. */
        const val VERSION = 9

        /** [name] may also be the path of a copy. */
        fun open(context: Context, name: String = NAME): ExpenseDb =
            Room.databaseBuilder<ExpenseDb>(context, name).setDriver(AndroidSQLiteDriver()).build()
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
