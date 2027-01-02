package com.influentcoder.expenses.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.R
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Spending
import com.influentcoder.expenses.data.SpendingSum
import com.influentcoder.expenses.data.Sum
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.data.spending
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.map

private val monthFormat = DateTimeFormatter.ofPattern("MMMM yyyy")

/** One bar of the breakdown; a null [id] stands for uncategorised. */
/** Which person's transactions to show; [id] is null for the user. */
class Whose private constructor(private val everyone: Boolean, val id: Long?) {
    constructor(id: Long?) : this(false, id)

    operator fun contains(t: Txn) = has(t.personId)
    fun has(person: Long?) = everyone || person == id

    companion object { val Everyone = Whose(true, null) }
}

private class Slice(val id: Long?, val emoji: String, val name: String, val net: Long)

@Composable
fun ActivityScreen(vm: MainViewModel, book: Book) {
    when (vm.page) {
        Page.Trips -> return TripsScreen(vm, book) { vm.page = null }
        Page.Recurring -> return RecurringScreen(vm, book) { vm.page = null }
        null -> {}
    }
    var month by remember { mutableStateOf(YearMonth.now()) }
    var filter by remember(month, vm.byPerson, vm.whose) { mutableStateOf<Slice?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val loaded by remember(month) { vm.repo.between(month.atDay(1), month.atEndOfMonth()) }.collectAsStateWithLifecycle(null)
    val confirmed by remember(month) { vm.repo.onStatement(month.atDay(1), month.atEndOfMonth()).map { it.toSet() } }.collectAsStateWithLifecycle(emptySet())
    val offsets by remember { vm.repo.offsets() }.collectAsStateWithLifecycle(emptyList())
    val splits by remember { vm.repo.splits() }.collectAsStateWithLifecycle(emptyList())
    val parts = remember(splits) { splits.groupBy { it.txnId } }
    val allAwaiting by remember { vm.repo.awaiting() }.collectAsStateWithLifecycle(emptyList())
    val whose = vm.whose
    val byPerson = vm.byPerson && book.people.isNotEmpty()
    val awaiting = remember(allAwaiting, whose) { allAwaiting.filter { it in whose } }
    val paidBack = remember(offsets) { offsets.groupBy { it.expenseId }.mapValues { (_, v) -> v.sumOf { it.amount } } }
    var showAwaiting by remember { mutableStateOf(false) }
    if (showAwaiting) return AwaitingScreen(vm, awaiting, offsets, book) { showAwaiting = false }
    val everything = loaded ?: return Column { MonthHeader(month) { month = it } }
    val txns = remember(everything, whose, parts) { everything.filter { t -> t in whose || parts[t.id].orEmpty().any { whose.has(it.personId) } } }
    fun group(s: Spending): Long? = if (byPerson) s.personId ?: 0 else book.topOf(s.categoryId)?.id

    val spending = remember(txns, book, offsets, splits, whose) { book.spending(txns, offsets, splits).filter { whose.has(it.personId) } }
    val spent = remember(spending) { SpendingSum.of(spending) }
    val income = remember(txns, book) { Sum.of(txns.filter { it.kind == Kind.INCOME && it in whose }, book::homeAmount) }
    val slices = remember(spending, byPerson) {
        spending.groupBy { group(it) }
            .map { (id, v) ->
                val net = SpendingSum.of(v).net
                if (byPerson) Slice(id, "👤", book.personName(id), net)
                else book.category(id).let { Slice(id, it?.emoji ?: "❔", it?.name ?: "Uncategorised", net) }
            }
            .sortedByDescending { it.net }
    }
    val days = remember(spending, filter) {
        val f = filter
        val shown = if (f == null) txns else spending.filter { group(it) == f.id }.map { it.txn }.distinct()
        shown.groupBy { it.date }.toList()
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "month") { MonthHeader(month) { month = it } }
        if (book.people.isNotEmpty()) item(key = "people") { People(vm, book) }
        item(key = "totals") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.SpaceBetween, Alignment.Bottom) {
                Column {
                    Text(if (spent.reimbursed != 0L) "Spent, net" else "Spent", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                    Text(Money.format(spent.net, book.home), style = MaterialTheme.typography.headlineMedium)
                    if (spent.reimbursed != 0L) Text(
                        "${Money.format(spent.gross, book.home)} gross · ${Money.format(spent.reimbursed, book.home)} reimbursed",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                    )
                    MissingRates(Sum(0, spent.unconverted + income.unconverted))
                }
                if (income.total > 0) Column(horizontalAlignment = Alignment.End) {
                    Text("Income", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                    Text(Money.format(income.total, book.home), style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        item(key = "news") { PriceNews(vm) { vm.page = Page.Recurring } }
        item(key = "pages") {
            Row(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(8.dp)) { Page.entries.forEach { p -> AssistChip({ vm.page = p }, { Text(p.label) }) } }
        }
        if (awaiting.isNotEmpty()) item(key = "awaiting") { AwaitingRow(awaiting, offsets, book) { showAwaiting = true } }
        items(if (expanded) slices else slices.take(4), key = { "slice ${it.id}" }, contentType = { "slice" }) { s ->
            SliceRow(s, spent.net, book.home, dimmed = filter != null && filter?.id != s.id) { filter = if (filter?.id == s.id && filter != null) null else s }
        }
        if (slices.size > 4) item(key = "more") {
            TextButton({ expanded = !expanded }, Modifier.padding(horizontal = 8.dp)) { Text(if (expanded) "Show fewer" else "Show ${slices.size - 4} more") }
        }
        if (txns.isEmpty()) item(key = "empty") {
            Text("Nothing recorded this month.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            // Nothing was ever saved here, so this may be a new phone.
            if (vm.repo.prefs.lastAccount == 0L) TextButton({ vm.open(Tab.Settings); vm.backup = true }, Modifier.padding(horizontal = 8.dp)) { Text("Restore a backup") }
        }
        days.forEach { (day, list) ->
            item(key = day.toString(), contentType = "day") { SectionLabel(dayLabel(day), Modifier.padding(start = 20.dp, top = 12.dp)) }
            items(list, key = { it.id }, contentType = { "txn" }) { t -> TxnRow(t, book, t.id in confirmed, paidBack[t.id], parts[t.id].orEmpty().size) { vm.edit(t) } }
        }
    }
}

@Composable
private fun People(vm: MainViewModel, book: Book) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp), Arrangement.spacedBy(8.dp)) {
        FilterChip(vm.byPerson, { vm.byPerson = !vm.byPerson }, { Text("By person") })
        Spacer(Modifier.width(8.dp))
        FilterChip(vm.whose === Whose.Everyone, { vm.whose = Whose.Everyone }, { Text("Everyone") })
        (listOf(null) + book.people.map { it.id }).forEach { id ->
            FilterChip(vm.whose !== Whose.Everyone && vm.whose.id == id, { vm.whose = Whose(id) }, { Text(book.personName(id)) })
        }
    }
}

@Composable
private fun MonthHeader(month: YearMonth, onChange: (YearMonth) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        IconButton({ onChange(month.minusMonths(1)) }) { Icon(painterResource(R.drawable.ic_left), "Previous month") }
        Text(month.format(monthFormat), Modifier.clip(RoundedCornerShape(12.dp)).clickable { onChange(YearMonth.now()) }.padding(12.dp), style = MaterialTheme.typography.titleMedium)
        IconButton({ onChange(month.plusMonths(1)) }) { Icon(painterResource(R.drawable.ic_right), "Next month") }
    }
}

@Composable
private fun SliceRow(s: Slice, total: Long, currency: String, dimmed: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val text = if (dimmed) colors.outline else colors.onSurface
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(s.emoji, Modifier.width(36.dp), fontSize = 20.sp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text(s.name, color = text, style = MaterialTheme.typography.bodyMedium)
                Text(Money.format(s.net, currency), color = text, style = MaterialTheme.typography.bodyMedium)
            }
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(colors.surfaceContainerHigh)) {
                val share = if (total > 0) (s.net.toFloat() / total).coerceIn(0f, 1f) else 0f
                Box(Modifier.fillMaxWidth(share).height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (dimmed) colors.outlineVariant else colors.primary))
            }
        }
    }
}

@Composable
fun TxnRow(t: Txn, book: Book, confirmed: Boolean, paidBack: Long?, parts: Int = 0, day: Boolean = false, onClick: () -> Unit) {
    val account = book.account(t.accountId) ?: return
    val category = book.category(t.categoryId)
    val to = book.account(t.toAccountId)
    val colors = MaterialTheme.colorScheme
    val payee = book.payee(t.payeeId)?.name
    val title = payee ?: t.note.ifEmpty { to?.let { "To ${it.name}" } ?: category?.name ?: "Uncategorised" }
    val detail = listOfNotNull(
        dayLabel(t.date).takeIf { day },
        "Money back".takeIf { t.kind == Kind.REIMBURSEMENT },
        category?.name?.takeIf { it != title && to == null },
        if (parts > 0) "split in $parts" else null,
        t.fee?.let { "${Money.format(it, account.currency)} fee" },
        t.note.takeIf { payee != null && it.isNotEmpty() },
        if (to != null) "${account.name} → ${to.name}" else book.card(t.cardId)?.label ?: account.name,
        book.person(t.personId)?.name,
        if (t.pending) "pending" else if (confirmed) "✓ bank" else "added by AI".takeIf { t.viaAi },
    ).joinToString(" · ")
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (to != null) "🔁" else category?.emoji ?: "❔", Modifier.width(36.dp), fontSize = 20.sp)
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.End) {
            val moneyIn = t.kind == Kind.INCOME || t.kind == Kind.REIMBURSEMENT
            val sign = if (moneyIn) "+" else ""
            Text(sign + Money.format(t.amount, account.currency), style = MaterialTheme.typography.bodyLarge, color = if (moneyIn) colors.primary else colors.onSurface)
            t.origAmount?.let { Text(Money.format(it, t.origCurrency!!), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            paidBack?.let { Text("${Money.format(it, account.currency)} back", style = MaterialTheme.typography.bodySmall, color = colors.primary) }
        }
    }
}
