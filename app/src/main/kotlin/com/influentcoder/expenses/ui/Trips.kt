package com.influentcoder.expenses.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Draft
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Sum
import com.influentcoder.expenses.data.SpendingSum
import com.influentcoder.expenses.data.Trip
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.data.costOf
import java.time.LocalDate

private fun Trip.days(): String = if (startDate == null || endDate == null) "No dates" else listOf(startDate, endDate).distinct().joinToString(" to ") { dayLabel(it) }

@Composable
fun TripChip(entry: Entry, book: Book) {
    if (book.trips.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val trip = book.trip(entry.tripId(book))
    Box {
        FilterChip(trip != null, { open = true }, { Text(trip?.name ?: "Trip", maxLines = 1, overflow = TextOverflow.Ellipsis) })
        DropdownMenu(open, { open = false }) {
            (listOf(null) + book.trips.take(12)).forEach { t -> DropdownMenuItem({ Text(t?.name ?: "No trip") }, { entry.pickTrip(t?.id); open = false }) }
        }
    }
}

@Composable
fun TripsScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    book.trip(vm.trip)?.let { return TripScreen(vm, it, book) { vm.trip = null } }
    BackHandler(onBack = onBack)
    var adding by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Trips", onBack) }
        if (book.trips.isEmpty()) item {
            Text("A trip adds up a holiday across categories and currencies.", Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(book.trips, key = { it.id }) { t -> Item(t.name, { vm.trip = t.id }) { Text(t.days()) } }
        item { OutlinedButton({ adding = true }, Modifier.padding(16.dp)) { Text("Add trip") } }
    }
    if (adding) TripDialog(Trip(name = ""), { adding = false }) { t -> adding = false; vm.launch { vm.trip = vm.repo.save(t) } }
}

@Composable
private fun TripScreen(vm: MainViewModel, trip: Trip, book: Book, onBack: () -> Unit) {
    val txns by remember(trip.id) { vm.repo.ofTrip(trip.id) }.collectAsStateWithLifecycle(emptyList())
    val offsets by remember { vm.repo.offsets() }.collectAsStateWithLifecycle(emptyList())
    val splits by remember { vm.repo.splits() }.collectAsStateWithLifecycle(emptyList())
    val cost = remember(txns, offsets, splits, book) { book.costOf(txns, offsets, splits) }
    var editing by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    BackHandler { if (adding) adding = false else onBack() }
    if (adding) return AddToTrip(vm, trip, book) { adding = false }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar(trip.name, onBack) }
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text(Money.format(cost.total.net, book.home), style = MaterialTheme.typography.headlineMedium)
                if (cost.total.reimbursed != 0L) Text("${Money.format(cost.total.gross, book.home)} gross · ${Money.format(cost.total.reimbursed, book.home)} back", color = quiet, style = MaterialTheme.typography.bodySmall)
                if (cost.currencies.size > 1 || cost.currencies.any { it.first != book.home }) Text("Paid: " + cost.currencies.joinToString(" · ") { (c, amount) -> Money.format(amount, c) }, color = quiet)
                Text(trip.days(), color = quiet, style = MaterialTheme.typography.bodySmall)
                MissingRates(Sum(0, cost.total.unconverted))
            }
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                Button({ adding = true }) { Text("Add transactions") }
                OutlinedButton({ editing = true }) { Text("Edit trip") }
            }
        }
        val categories = cost.items.groupBy { book.topOf(it.categoryId)?.id }.mapValues { SpendingSum.of(it.value).net }.toList().sortedByDescending { it.second }
        items(categories, key = { "category ${it.first}" }) { (id, net) ->
            val c = book.category(id)
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), Arrangement.SpaceBetween) {
                Text("${c?.emoji ?: "❔"}  ${c?.name ?: "Uncategorised"}")
                Text(Money.format(net, book.home))
            }
        }
        if (txns.isNotEmpty()) item { SectionLabel("Transactions: ${txns.size}", Modifier.padding(start = 20.dp, top = 12.dp)) }
        items(txns, key = { it.id }) { t -> TxnRow(t, book, false, offsets.filter { it.expenseId == t.id }.sumOf { it.amount }.takeIf { it > 0 }, splits.count { it.txnId == t.id }, day = true) { vm.edit(t) } }
    }
    if (editing) TripDialog(trip, { editing = false }, onDelete = {
        editing = false
        onBack()
        vm.launch {
            vm.repo.deleteTrip(trip.id)
            vm.offerUndo("Trip deleted") {
                val id = vm.repo.save(trip.copy(id = 0))
                vm.repo.save(vm.repo.txns(txns.map { it.id }.take(900)).map { Draft(it.copy(tripId = id)) })
            }
        }
    }) { t -> editing = false; vm.launch { vm.repo.save(t) } }
}

/** Expenses of the trip's days, or else of the last two months, that aren't part of a trip yet. */
@Composable
private fun AddToTrip(vm: MainViewModel, trip: Trip, book: Book, onBack: () -> Unit) {
    val today = LocalDate.now()
    // Flights and hotels are paid well before.
    val from = trip.startDate?.minusMonths(6) ?: today.minusDays(60)
    val found by remember(trip) { vm.repo.between(from, trip.endDate?.plusDays(14) ?: today) }.collectAsStateWithLifecycle(emptyList())
    val candidates = remember(found) { found.filter { it.tripId == null && it.kind != Kind.INCOME && (it.kind != Kind.TRANSFER || it.fee != null) } }
    fun during(t: Txn) = trip.startDate != null && t.date >= trip.startDate && t.date <= trip.endDate
    var toggled by remember { mutableStateOf(emptySet<Long>()) }
    fun ticked(t: Txn) = during(t) != (t.id in toggled)
    val chosen = candidates.filter(::ticked)
    Column(Modifier.fillMaxSize()) {
        TitleBar("Add to ${trip.name}", onBack)
        LazyColumn(Modifier.weight(1f)) {
            if (candidates.isEmpty()) item { Text("Nothing to add.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            listOf("During the trip" to candidates.filter(::during), "Before and after" to candidates.filter { !during(it) }).forEach { (title, list) ->
                if (list.isNotEmpty()) item(key = title) { SectionLabel(if (trip.startDate == null) "Recent" else title, Modifier.padding(start = 20.dp, top = 12.dp)) }
                items(list, key = { it.id }) { t ->
                    fun toggle() { toggled = if (t.id in toggled) toggled - t.id else toggled + t.id }
                    Row(Modifier.fillMaxWidth().clickable(onClick = ::toggle).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(ticked(t), { toggle() })
                        Column(Modifier.weight(1f)) {
                            Text(book.title(t), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(dayLabel(t.date) + if (t.fee != null) " · transfer fee" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        // Of a transfer, only the fee is a cost of the trip.
                        Text(Money.format(t.fee ?: t.paid, t.origCurrency ?: book.currency(t)), Modifier.padding(horizontal = 12.dp))
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), Arrangement.End) {
            Button({
                onBack()
                vm.launch {
                    vm.repo.save(chosen.map { Draft(it.copy(tripId = trip.id)) })
                    vm.offerUndo("Added ${chosen.size}") { vm.repo.save(chosen.map { Draft(it) }) }
                }
            }, enabled = chosen.isNotEmpty()) { Text("Add ${chosen.size}") }
        }
    }
}

@Composable
private fun TripDialog(trip: Trip, onDismiss: () -> Unit, onDelete: (() -> Unit)? = null, onSave: (Trip) -> Unit) {
    var name by remember { mutableStateOf(trip.name) }
    var start by remember { mutableStateOf(trip.startDate) }
    var end by remember { mutableStateOf(trip.endDate) }
    var picking by remember { mutableStateOf(0) }
    val valid = name.isNotBlank() && (start == null) == (end == null) && (start == null || start!! <= end)
    AlertDialog(
        onDismiss, modifier = Modifier.imePadding(), title = { Text(if (trip.id == 0L) "New trip" else "Edit trip") },
        confirmButton = { TextButton({ onSave(trip.copy(name = name, startDate = start, endDate = end)) }, enabled = valid) { Text("Save") } },
        dismissButton = { if (onDelete != null) TextButton(onDelete) { Text("Delete") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true, keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words))
                OutlinedButton({ picking = 1 }, Modifier.fillMaxWidth()) { Text("First day: ${start?.let(::dayLabel) ?: "none"}") }
                OutlinedButton({ picking = 2 }, Modifier.fillMaxWidth()) { Text("Last day: ${end?.let(::dayLabel) ?: "none"}") }
                Text("With dates, what you enter during the trip is added to it by itself.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    )
    if (picking > 0) DayPicker((if (picking == 1) start else end ?: start) ?: LocalDate.now(), { picking = 0 }) {
        if (picking == 1) { start = it; if (end == null || end!! < it) end = it } else { end = it; if (start == null || start!! > it) start = it }
        picking = 0
    }
}
