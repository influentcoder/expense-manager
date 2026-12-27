package com.influentcoder.expenses.data

import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

/** The one place that reads and writes the ledger, shared by the UI and the AI tools. */
class Repo(private val dao: ExpenseDao, val prefs: Prefs, scope: CoroutineScope) {
    private val fresh: Flow<Book> = flow {
        dao.seed(Seed.accounts(prefs.home.value), Seed.categories)
        emitAll(combine(prefs.home, dao.accounts(), dao.categories(), dao.rates(), ::Book))
    }.flowOn(Dispatchers.Default)

    /** Null until the first load. Kept hot for the life of the process, so screens open with data. */
    val book = fresh.stateIn(scope, SharingStarted.Eagerly, null)

    /** Reads through to the database: unlike [book], sure to include a write that just finished. */
    suspend fun currentBook(): Book = fresh.first()

    fun between(from: LocalDate, to: LocalDate): Flow<List<Txn>> = dao.between(from, to)
    fun frequentCategories(): Flow<List<Long>> = dao.frequentCategories(LocalDate.now().minusDays(60), 6)
    suspend fun txns(ids: List<Long>): List<Txn> = dao.txns(ids)

    /** Inserts or updates all or nothing, and returns the ids in order. */
    suspend fun save(txns: List<Txn>): List<Long> {
        val book = currentBook()
        val ids = dao.upsert(txns.map { validate(it, book) })
        return txns.mapIndexed { i, t -> if (t.id != 0L) t.id else ids[i] }
    }

    suspend fun save(t: Txn): Long = save(listOf(t)).single()
    suspend fun delete(ids: List<Long>) = dao.deleteTxns(ids)

    suspend fun save(a: Account): Long {
        val book = currentBook()
        val account = a.copy(name = a.name.trim())
        require(account.name.isNotEmpty()) { "Account name is empty" }
        require(Money.isValid(account.currency)) { "Unknown currency ${account.currency}" }
        require(book.accounts.none { it.id != a.id && it.name.equals(account.name, true) }) { "An account named ${account.name} already exists" }
        if (a.id == 0L) return dao.insert(account)
        val old = requireNotNull(book.account(a.id)) { "No account with id ${a.id}" }
        require(old.currency == a.currency || !dao.accountInUse(a.id)) { "${old.name} has transactions, so its currency can't change" }
        dao.update(account)
        return a.id
    }

    suspend fun save(c: Category): Long {
        val book = currentBook()
        val parent = c.parentId?.let { requireNotNull(book.category(it)) { "No category with id $it" } }
        require(parent == null || parent.parentId == null) { "Categories have only two levels" }
        require(c.parentId == null || c.id == 0L || book.categories.none { it.parentId == c.id }) { "A category with sub-categories can't become one" }
        val category = c.copy(name = c.name.trim(), emoji = c.emoji.trim().ifEmpty { "🏷️" }, income = parent?.income ?: c.income)
        require(category.name.isNotEmpty() && '/' !in category.name) { "Category names can't be empty or contain /" }
        require(book.categories.none { it.id != c.id && it.parentId == c.parentId && it.income == category.income && it.name.equals(category.name, true) }) {
            "A category named ${category.name} already exists there"
        }
        if (c.id == 0L) return dao.insert(category)
        requireNotNull(book.category(c.id)) { "No category with id ${c.id}" }
        dao.update(category)
        return c.id
    }

    /** Keeps history only for currencies the user holds, so the table stays small and quick to load. */
    suspend fun putRates(rates: List<Rate>) {
        val book = currentBook()
        val held = book.accounts.map { it.currency } + book.home
        dao.putRates(rates, forget = rates.map { it.currency } - held.toSet())
    }

    private fun validate(t: Txn, book: Book): Txn {
        val account = requireNotNull(book.account(t.accountId)) { "No account with id ${t.accountId}" }
        require(t.amount > 0) { "Amount must be greater than zero" }
        if (t.kind == Kind.TRANSFER) {
            val to = requireNotNull(book.account(t.toAccountId)) { "A transfer needs a destination account" }
            require(to.id != account.id) { "A transfer needs two different accounts" }
            val toAmount = if (to.currency == account.currency) t.amount else t.toAmount
            require(toAmount != null && toAmount > 0) { "A transfer between currencies needs the amount received" }
            return t.copy(toAmount = toAmount, categoryId = null, origAmount = null, origCurrency = null, note = t.note.trim())
        }
        t.categoryId?.let {
            val c = requireNotNull(book.category(it)) { "No category with id $it" }
            require(c.income == (t.kind == Kind.INCOME)) { "${c.name} is an ${if (c.income) "income" else "expense"} category" }
        }
        val foreign = t.origCurrency != null && t.origCurrency != account.currency
        require(!foreign || (Money.isValid(t.origCurrency) && (t.origAmount ?: 0) > 0)) { "Invalid original amount" }
        return t.copy(
            toAccountId = null, toAmount = null, note = t.note.trim(),
            origAmount = t.origAmount.takeIf { foreign }, origCurrency = t.origCurrency.takeIf { foreign },
        )
    }
}
