package com.influentcoder.expenses.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Card
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Offset
import com.influentcoder.expenses.data.Split
import com.influentcoder.expenses.data.StatementRow
import com.influentcoder.expenses.data.tripOn
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.data.offset
import java.time.LocalDate

/**
 * State of the entry form, for a new transaction or for editing [original].
 *
 * There are up to two amounts: the one entered, and, when another currency is involved, the one
 * that reaches the account. The second follows the exchange rate until it is typed over.
 */
class Entry(val original: Txn? = null, lastAccount: Long = 0) {
    var kind by mutableStateOf(original?.kind ?: Kind.EXPENSE)
    var accountId by mutableStateOf(original?.accountId ?: lastAccount)
    var toAccountId by mutableStateOf(original?.toAccountId)
    var cardId by mutableStateOf(original?.cardId)
        private set

    /** Null for the user. */
    var personId by mutableStateOf(original?.personId)
        private set

    /** True while the person is the card's holder, not one that was picked. */
    private var personFromCard = false
    var categoryId by mutableStateOf(original?.categoryId)
        private set
    var payee by mutableStateOf("")
        private set
    var date: LocalDate? by mutableStateOf(original?.date) // null: today, whenever that is at save time
    var note by mutableStateOf(original?.note ?: "")

    /** Purchase currency when it isn't the account's. */
    var foreign by mutableStateOf(original?.origCurrency)
    var amount by mutableStateOf("")
        private set

    /** Null while it follows the exchange rate. */
    var second by mutableStateOf<String?>(null)
        private set
    var editingSecond by mutableStateOf(false)

    var pending by mutableStateOf(original?.pending ?: false)
    var awaiting by mutableStateOf(original?.awaiting ?: false)

    /** An expense this money is for. Without an [amount], in the expense's currency, it covers as much as it can. */
    class Link(val expense: Txn, val outstanding: Long, val amount: Long? = null, val received: Long? = null)

    var links by mutableStateOf(emptyList<Link>())
        private set
    private var linksChanged = false

    /** True while the amount is what the linked expenses add up to, not one that was typed. */
    private var amountFromLinks = false

    /** Parts besides the first, which gets what they leave of the amount and has the category of the form. */
    data class Part(val key: Int, val amount: String = "", val categoryId: Long? = null, val personId: Long? = null)

    var parts by mutableStateOf(emptyList<Part>())
        private set
    private var partsChanged = false
    private var firstFor by mutableStateOf<StatementRow.Who?>(null)

    /** Whom the first part is for: whoever paid, unless told otherwise. */
    var restPerson: Long?
        get() = firstFor.let { if (it == null) personId else it.id }
        set(id) { firstFor = StatementRow.Who(id); partsChanged = true }

    /** Transfers only: what it cost, as typed. The category is then that of the fee. */
    var fee by mutableStateOf("")

    private var trip by mutableStateOf(original?.tripId)
    private var tripPicked by mutableStateOf(original != null)

    private var loaded = original == null

    /** True while the category is one that came with the payee, not one that was picked. */
    private var guessed = false

    /** True while nobody has looked at a category that the app worked out. Saving another one, guessed or not, is a choice. */
    private var untouched = original?.autoCategory == true

    /** Fills in what only the book knows: the payee's name, and amounts, which depend on the account's currency. */
    fun load(book: Book) {
        val t = original
        if (loaded || t == null) return
        loaded = true
        payee = book.payee(t.payeeId)?.name ?: ""
        personFromCard = book.card(t.cardId)?.let { it.personId == t.personId } ?: false
        val currency = book.account(t.accountId)?.currency ?: return
        amount = text(t.origAmount ?: t.amount, t.origCurrency ?: currency)
        fee = t.fee?.let { text(it, currency) } ?: ""
        second = when {
            t.origCurrency != null -> text(t.amount, currency)
            t.kind == Kind.TRANSFER -> book.account(t.toAccountId)?.let { text(t.toAmount!!, it.currency) }
            else -> null
        }
    }

    fun account(book: Book): Account? = book.account(accountId)?.takeIf { !it.archived || original != null } ?: book.activeAccounts.firstOrNull()

    fun currency(book: Book): String =
        foreign?.takeIf { kind != Kind.TRANSFER } ?: account(book)?.currency ?: book.home

    fun secondCurrency(book: Book): String? {
        val other = if (kind == Kind.TRANSFER) book.account(toAccountId)?.currency else account(book)?.currency
        return other?.takeIf { it != currency(book) }
    }

    fun minor(book: Book): Long = parse(amount, currency(book))

    /** The second amount, typed or converted; null if there is no exchange rate to convert with. */
    fun secondMinor(book: Book): Long? {
        val to = secondCurrency(book) ?: return null
        return second?.let { parse(it, to) } ?: book.convert(minor(book) - feeMinor(book), currency(book), to, date ?: LocalDate.now())
    }

    fun feeMinor(book: Book): Long = if (kind == Kind.TRANSFER) parse(fee.trim().replace(',', '.'), currency(book)) else 0
    fun feeCategory(id: Long?) { categoryId = id }

    /** Shows the parts that are stored, unless they were changed here already. */
    fun loadSplits(stored: List<Split>, book: Book) {
        val t = original
        if (partsChanged || parts.isNotEmpty() || stored.size < 2 || t == null) return
        val currency = t.origCurrency ?: book.account(t.accountId)?.currency ?: return
        firstFor = StatementRow.Who(stored[0].personId)
        parts = stored.drop(1).mapIndexed { i, s -> Part(i, text(s.amount, currency), s.categoryId, s.personId) }
    }

    fun rest(book: Book): Long = minor(book) - parts.sumOf { it.minor(book) }
    private fun Part.minor(book: Book) = parse(amount.trim().replace(',', '.'), currency(book))

    fun addPart() = change(parts + Part((parts.maxOfOrNull { it.key } ?: -1) + 1, categoryId = categoryId, personId = restPerson))
    fun changePart(i: Int, p: Part) = change(parts.mapIndexed { n, old -> if (n == i) p else old })
    fun removePart(i: Int) = change(parts.filterIndexed { n, _ -> n != i })
    fun dropEmptyParts(book: Book) { if (parts.any { it.minor(book) == 0L }) change(parts.filter { it.minor(book) != 0L }) }
    private fun change(new: List<Part>) {
        parts = new
        partsChanged = true
    }

    private fun splits(book: Book): List<Split>? = when {
        kind != Kind.EXPENSE -> null
        parts.isEmpty() -> if (partsChanged && original != null) emptyList() else null
        else -> listOf(Split(amount = rest(book), categoryId = categoryId, personId = restPerson)) + parts.map { Split(amount = it.minor(book), categoryId = it.categoryId, personId = it.personId) }
    }

    /** New spending during a trip is part of it, unless told otherwise. */
    fun tripId(book: Book): Long? = if (tripPicked) trip else book.tripOn(date ?: LocalDate.now())?.id.takeIf { kind == Kind.EXPENSE || kind == Kind.REIMBURSEMENT }
    fun pickTrip(id: Long?) {
        trip = id
        tripPicked = true
    }

    fun press(key: Char, book: Book) {
        val digits = Money.digits(if (editingSecond) secondCurrency(book) ?: return else currency(book))
        val old = if (editingSecond) second ?: "" else amount
        set(append(old, key, digits))
    }

    fun backspace() = set((if (editingSecond) second ?: "" else amount).dropLast(1))
    fun clear() = set("")

    private fun set(s: String) {
        if (editingSecond) {
            second = s.ifEmpty { null }
        } else {
            amountFromLinks = false
            amount = s
            second = null
        }
    }

    /** Shows the links that are stored, unless they were changed here already. */
    fun loadLinks(stored: List<Link>) { if (!linksChanged) links = stored }

    fun changeLinks(new: List<Link>, book: Book) {
        links = new
        linksChanged = true
        val currency = account(book)?.currency
        if (foreign == null && currency != null && (amount.isEmpty() || amountFromLinks)) {
            val total = new.sumOf { l ->
                l.received ?: book.account(l.expense.accountId)?.let { book.convert(l.amount ?: l.outstanding, it.currency, currency, date ?: LocalDate.now()) } ?: 0
            }
            amount = if (total > 0) text(total, currency) else ""
            amountFromLinks = true
        }
        guessCategory(book)
    }

    /** Spreads the money over the linked expenses, in order. Null if the links didn't change. */
    private fun offsets(t: Txn, book: Book): List<Offset>? {
        if (kind != Kind.REIMBURSEMENT || (!linksChanged && links.isEmpty())) return null
        var left = t.amount
        return links.map { l -> book.offset(t, l.expense, left, l.outstanding, l.amount, l.received).also { left -= it.received } }
    }

    fun pickCategory(id: Long) {
        categoryId = id
        guessed = false
        untouched = false
    }

    /** Brings along the category last used with this payee, unless one was picked already. */
    fun changePayee(name: String, book: Book) {
        payee = name
        guessCategory(book)
    }

    private fun guessCategory(book: Book) {
        if (categoryId != null && !guessed) return
        categoryId = links.firstOrNull()?.expense?.categoryId?.takeIf { kind == Kind.REIMBURSEMENT } ?: book.usualCategory(payee, kind)
        guessed = categoryId != null
    }

    fun changeKind(k: Kind, book: Book) {
        if (k == kind) return
        kind = k
        if (k == Kind.TRANSFER) dropCard()
        categoryId = null
        guessCategory(book)
        resetSecond()
    }

    /** The card decides the account and the person, who can still be changed. */
    fun pickCard(card: Card) {
        changeAccount(card.accountId)
        cardId = card.id
        personId = card.personId
        personFromCard = true
    }

    fun pickPerson(id: Long?) {
        personId = id
        personFromCard = false
    }

    private fun dropCard() {
        cardId = null
        if (personFromCard) pickPerson(null)
    }

    fun changeAccount(id: Long) {
        dropCard()
        accountId = id
        if (toAccountId == id) toAccountId = null
        resetSecond()
    }

    fun changeToAccount(id: Long) {
        toAccountId = id
        resetSecond()
    }

    fun changeCurrency(code: String, book: Book) {
        foreign = code.takeIf { it != account(book)?.currency }
        val decimals = Money.digits(code)
        if (amount.substringAfter('.', "").length > decimals) {
            amount = if (decimals == 0) amount.substringBefore('.') else amount.substringBefore('.') + "." + amount.substringAfter('.').take(decimals)
        }
        resetSecond()
    }

    private fun resetSecond() {
        second = null
        editingSecond = false
    }

    /** A warning if the opening balance may include this already. */
    fun openedAfter(book: Book): String? {
        val day = date ?: LocalDate.now()
        val accounts = listOfNotNull(account(book), book.account(toAccountId).takeIf { kind == Kind.TRANSFER })
        val a = accounts.find { a -> a.openingDate?.let { day < it } == true } ?: return null
        return "Before the opening balance of ${a.name} (${dayLabel(a.openingDate!!)}), which may already include this"
    }

    fun toDraft(book: Book): Draft? = toTxn(book)?.let { Draft(it, payee, offsets(it, book), splits(book)) }

    /** Null while something needed is missing. */
    fun toTxn(book: Book): Txn? {
        val account = account(book) ?: return null
        val entered = minor(book).takeIf { it > 0 } ?: return null
        val converted = if (secondCurrency(book) != null) secondMinor(book)?.takeIf { it > 0 } ?: return null else null
        val base = original ?: Txn(kind = kind, date = LocalDate.now(), accountId = 0, amount = 0)
        val t = base.copy(kind = kind, date = date ?: LocalDate.now(), accountId = account.id, note = note, tripId = tripId(book), pending = pending, awaiting = awaiting && kind == Kind.EXPENSE, personId = personId, cardId = cardId?.takeIf { book.card(it)?.accountId == account.id })
        if (kind == Kind.TRANSFER) {
            val to = book.account(toAccountId)?.takeIf { it.id != account.id } ?: return null
            val cost = feeMinor(book).takeIf { it > 0 }
            return t.copy(amount = entered, toAccountId = to.id, toAmount = converted ?: entered, fee = cost, categoryId = categoryId.takeIf { cost != null })
        }
        return t.copy(
            amount = converted ?: entered,
            categoryId = categoryId, autoCategory = untouched && categoryId == original?.categoryId,
            origAmount = entered.takeIf { converted != null },
            origCurrency = currency(book).takeIf { converted != null },
        )
    }

    companion object {
        fun paidBack(expense: Txn, outstanding: Long, book: Book, account: Long) = Entry(lastAccount = account).apply {
            changeKind(Kind.REIMBURSEMENT, book)
            changeLinks(listOf(Link(expense, outstanding)), book)
            pickPerson(expense.personId)
        }

        fun append(old: String, key: Char, decimals: Int): String = when {
            key == '.' -> if (decimals == 0 || '.' in old) old else old.ifEmpty { "0" } + "."
            '.' in old -> if (old.substringAfter('.').length < decimals) old + key else old
            old == "0" -> key.toString()
            old.length >= 10 -> old
            else -> old + key
        }

        fun parse(s: String, currency: String): Long =
            s.removeSuffix(".").toBigDecimalOrNull()?.let { runCatching { Money.toMinor(it, currency) }.getOrNull() } ?: 0

        private fun text(minor: Long, currency: String): String = Money.toDecimal(minor, currency).toPlainString()
    }
}
