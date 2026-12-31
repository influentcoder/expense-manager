package com.influentcoder.expenses.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Offset
import com.influentcoder.expenses.data.Sum
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.data.outstanding
import java.time.LocalDate
import kotlinx.coroutines.flow.first

fun Book.title(t: Txn): String = account(t.toAccountId)?.let { "To ${it.name}" } ?: payee(t.payeeId)?.name ?: t.note.ifEmpty { category(t.categoryId)?.name ?: "Uncategorised" }
fun Book.currency(t: Txn): String = account(t.accountId)?.currency ?: home

/** Brings the links of a stored reimbursement into the form. */
@Composable
fun StoredLinks(vm: MainViewModel, entry: Entry) {
    val t = entry.original?.takeIf { it.kind == Kind.REIMBURSEMENT } ?: return
    LaunchedEffect(entry) {
        val offsets = vm.repo.offsets().first()
        val own = offsets.filter { it.reimbursementId == t.id }.associateBy { it.expenseId }
        entry.loadLinks(vm.repo.txns(own.keys.toList()).map { e -> own.getValue(e.id).let { Entry.Link(e, offsets.outstanding(e, t.id), it.amount, it.received) } })
    }
}

@Composable
fun LinksChip(vm: MainViewModel, entry: Entry, book: Book) {
    var open by remember { mutableStateOf(false) }
    val links = entry.links
    val text = when (links.size) { 0 -> "For which expense?"; 1 -> "For ${book.title(links[0].expense)}"; else -> "For ${links.size} expenses" }
    AssistChip({ open = true }, { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) })
    if (open) LinksSheet(vm, entry, book) { open = false }
}

/** Expenses still to be paid back first, then recent ones. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinksSheet(vm: MainViewModel, entry: Entry, book: Book, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val awaiting by remember { vm.repo.awaiting() }.collectAsStateWithLifecycle(emptyList())
    val recent by remember { vm.repo.between(LocalDate.now().minusDays(180), LocalDate.now().plusDays(1)) }.collectAsStateWithLifecycle(emptyList())
    val offsets by remember { vm.repo.offsets() }.collectAsStateWithLifecycle(emptyList())
    val linked = remember { entry.links.map { it.expense } } // Fixed while open, so that rows don't jump when tapped.
    val expenses = (linked + awaiting + recent.filter { it.kind == Kind.EXPENSE }).distinctBy { it.id }.filter {
        offsets.outstanding(it, entry.original?.id) > 0 && (book.title(it) + " " + it.note).contains(text.trim(), ignoreCase = true)
    }
    ModalBottomSheet(onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(Modifier.fillMaxHeight(0.9f).imePadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                OutlinedTextField(text, { text = it }, Modifier.weight(1f), label = { Text("Search expenses") }, singleLine = true)
                Button(onDismiss) { Text("Done") }
            }
            LazyColumn(Modifier.padding(top = 8.dp)) {
                if (expenses.isEmpty()) item { Text("No expenses found.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(expenses, key = { it.id }) { e -> LinkRow(entry, e, offsets.outstanding(e, entry.original?.id), book) }
            }
        }
    }
}

@Composable
private fun LinkRow(entry: Entry, e: Txn, outstanding: Long, book: Book) {
    val link = entry.links.find { it.expense.id == e.id }
    val currency = book.currency(e)
    fun toggle() = entry.changeLinks(if (link != null) entry.links - link else entry.links + Entry.Link(e, outstanding), book)
    Row(Modifier.fillMaxWidth().clickable(onClick = ::toggle).heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(link != null, { toggle() })
        Column(Modifier.weight(1f)) {
            Text(book.title(e), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(dayLabel(e.date), "awaiting".takeIf { e.awaiting }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (link == null) Text(Money.format(outstanding, currency), Modifier.padding(horizontal = 8.dp))
        else {
            var typed by remember(e.id) { mutableStateOf(link.amount?.let { Money.toDecimal(it, currency).toPlainString() } ?: "") }
            OutlinedTextField(
                typed,
                { s ->
                    typed = s
                    val amount = Entry.parse(s.trim().replace(',', '.'), currency).takeIf { it > 0 }
                    entry.changeLinks(entry.links.map { if (it.expense.id == e.id) Entry.Link(e, outstanding, amount) else it }, book)
                },
                Modifier.width(150.dp), singleLine = true, label = { Text("of ${Money.format(outstanding, currency)}", maxLines = 1) }, placeholder = { Text("All") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }
    }
}

@Composable
fun AwaitingChip(entry: Entry) =
    FilterChip(entry.awaiting, { entry.awaiting = !entry.awaiting }, { Text("Awaiting") }, Modifier.semantics { contentDescription = "Awaiting reimbursement" })

/** On a stored expense: what came back, and the way to record more. */
@Composable
fun PaidBack(vm: MainViewModel, entry: Entry, book: Book) {
    val t = entry.original?.takeIf { it.kind == Kind.EXPENSE && entry.kind == Kind.EXPENSE } ?: return
    val offsets by remember { vm.repo.offsets() }.collectAsStateWithLifecycle(emptyList())
    val left = offsets.outstanding(t)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        AwaitingChip(entry)
        if (left < t.amount) Text("${Money.format(t.amount - left, book.currency(t))} back", color = MaterialTheme.colorScheme.primary)
        if (left > 0) TextButton({ vm.recordPaidBack(t, left, book) }) { Text("Record money back") }
    }
}

private fun outstanding(expenses: List<Txn>, offsets: List<Offset>, book: Book) =
    Sum.of(expenses) { book.convert(offsets.outstanding(it), book.currency(it), book.home, it.date) }

@Composable
fun AwaitingRow(expenses: List<Txn>, offsets: List<Offset>, book: Book, onClick: () -> Unit) {
    val total = remember(expenses, offsets, book) { outstanding(expenses, offsets, book) }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 12.dp), Arrangement.SpaceBetween) {
        Text("Awaiting reimbursement (${expenses.size})", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        Text(Money.format(total.total, book.home), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun AwaitingScreen(vm: MainViewModel, expenses: List<Txn>, offsets: List<Offset>, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val total = remember(expenses, offsets, book) { outstanding(expenses, offsets, book) }
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Awaiting reimbursement", onBack) }
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text(Money.format(total.total, book.home), style = MaterialTheme.typography.headlineMedium)
                MissingRates(total)
            }
        }
        items(expenses, key = { it.id }) { t ->
            val left = offsets.outstanding(t)
            val currency = book.currency(t)
            Item(
                book.title(t), { vm.edit(t) }, trailing = { Text(Money.format(left, currency), style = MaterialTheme.typography.bodyLarge) },
                detail = { Text(listOfNotNull(dayLabel(t.date), "of ${Money.format(t.amount, currency)}".takeIf { left != t.amount }).joinToString(" · ")) },
            )
        }
    }
}

/** Turns income that was really money back into reimbursements, for the transactions ticked. */
@Composable
fun RefundsScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val categories = remember(book) { book.categories.filter { it.income } }
    var from by remember { mutableStateOf(categories.find { it.name.equals("Refund", true) } ?: categories.firstOrNull()) }
    val income by remember(from) { vm.repo.income(from?.id ?: 0) }.collectAsStateWithLifecycle(emptyList())
    var ticked by remember(from) { mutableStateOf(emptySet<Long>()) }
    var choosing by remember { mutableStateOf(false) }
    val chosen = income.filter { it.id in ticked }

    fun convert(category: Long) {
        choosing = false
        ticked = emptySet()
        vm.launch {
            vm.repo.save(chosen.map { Draft(it.copy(kind = Kind.REIMBURSEMENT, categoryId = category, autoCategory = false)) })
            vm.offerUndo("Converted ${chosen.size}") { vm.repo.save(chosen.map { Draft(it) }) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TitleBar("Convert refunds", onBack)
        Text(
            "Money back lowers spending in the category you choose, in the month it arrived. To count it against a certain expense instead, open it afterwards and link it.",
            Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
        )
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
            categories.forEach { c -> FilterChip(from?.id == c.id, { from = c }, { Text("${c.emoji} ${c.name}") }) }
        }
        LazyColumn(Modifier.weight(1f)) {
            if (income.isEmpty()) item { Text("No income in this category.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(income, key = { it.id }) { t ->
                fun toggle() { ticked = if (t.id in ticked) ticked - t.id else ticked + t.id }
                Row(Modifier.fillMaxWidth().clickable(onClick = ::toggle).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(t.id in ticked, { toggle() })
                    Column(Modifier.weight(1f)) {
                        Text(book.title(t), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(dayLabel(t.date), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(Money.format(t.amount, book.currency(t)), Modifier.padding(horizontal = 12.dp))
                }
            }
        }
        if (income.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(12.dp), Arrangement.SpaceBetween) {
            TextButton({ ticked = if (chosen.size == income.size) emptySet() else income.mapTo(HashSet()) { it.id } }) { Text(if (chosen.size == income.size) "Select none" else "Select all") }
            Button({ choosing = true }, enabled = chosen.isNotEmpty()) { Text("Convert ${chosen.size}…") }
        }
    }
    if (choosing) AlertDialog(
        { choosing = false }, confirmButton = {}, dismissButton = { TextButton({ choosing = false }) { Text("Cancel") } },
        title = { Text("Money back for") },
        text = {
            LazyColumn {
                items(book.topLevel(income = false).flatMap { listOf(it) + book.subs(it.id) }, key = { it.id }) { c ->
                    Item("${c.emoji} ${book.path(c.id)}", { convert(c.id) })
                }
            }
        },
    )
}
