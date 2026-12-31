package com.influentcoder.expenses.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.influentcoder.expenses.R
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import kotlinx.coroutines.flow.first

/** Brings the parts of a stored expense into the form. */
@Composable
fun StoredSplits(vm: MainViewModel, entry: Entry, book: Book) {
    val t = entry.original?.takeIf { it.kind == Kind.EXPENSE } ?: return
    LaunchedEffect(entry, book.accounts.isEmpty()) {
        if (book.accounts.isNotEmpty()) entry.loadSplits(vm.repo.splits().first().filter { it.txnId == t.id }, book)
    }
}

@Composable
fun SplitChip(entry: Entry, book: Book) {
    var open by remember { mutableStateOf(false) }
    val n = entry.parts.size
    FilterChip(n > 0, { if (n == 0) entry.addPart(); open = true }, { Text(if (n == 0) "Split" else "Split in ${n + 1}") })
    if (open) SplitSheet(entry, book) { entry.dropEmptyParts(book); open = false }
}

/** The first part is what the others leave, so the total always adds up. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SplitSheet(entry: Entry, book: Book, onDismiss: () -> Unit) {
    val currency = entry.currency(book)
    val rest = entry.rest(book)
    ModalBottomSheet(onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(Modifier.fillMaxHeight(0.9f).imePadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Split ${Money.format(entry.minor(book), currency)}", style = MaterialTheme.typography.titleLarge)
                Button(onDismiss) { Text("Done") }
            }
            LazyColumn(Modifier.padding(top = 8.dp)) {
                item {
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.SpaceBetween) {
                        Text("The rest")
                        Text(Money.format(rest, currency), color = if (rest > 0 || entry.amount.isEmpty()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                    }
                    PartChips(book, entry.categoryId, entry.restPerson, entry::pickCategory) { entry.restPerson = it }
                }
                itemsIndexed(entry.parts, key = { _, p -> p.key }) { i, p ->
                    HorizontalDivider(Modifier.padding(vertical = 12.dp))
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        OutlinedTextField(
                            p.amount, { entry.changePart(i, p.copy(amount = it)) }, Modifier.width(180.dp), singleLine = true, label = { Text("Amount") }, suffix = { Text(currency) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        )
                        IconButton({ entry.removePart(i) }) { Icon(painterResource(R.drawable.ic_close), "Remove part") }
                    }
                    PartChips(book, p.categoryId, p.personId, { entry.changePart(i, p.copy(categoryId = it)) }) { entry.changePart(i, p.copy(personId = it)) }
                }
                item { OutlinedButton({ entry.addPart() }, Modifier.padding(vertical = 16.dp)) { Text("Add part") } }
            }
        }
    }
}

@Composable
private fun PartChips(book: Book, category: Long?, person: Long?, onCategory: (Long) -> Unit, onPerson: (Long?) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    var choosingPerson by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip({ choosing = true }, { Text(book.category(category)?.let { "${it.emoji} ${it.name}" } ?: "Category") })
        if (book.people.isNotEmpty()) AssistChip({ choosingPerson = true }, { Text("For ${book.personName(person)}") })
    }
    if (choosing) CategoryPicker(book, listOf(false), null, { choosing = false }) { id -> id?.let(onCategory); choosing = false }
    if (choosingPerson) AlertDialog(
        { choosingPerson = false }, confirmButton = {}, dismissButton = { TextButton({ choosingPerson = false }) { Text("Cancel") } }, title = { Text("Who was this for?") },
        text = { Column { (listOf(null) + book.people.map { it.id }).forEach { id -> Item(book.personName(id), { onPerson(id); choosingPerson = false }) } } },
    )
}

/** What a transfer cost, which is part of the amount. */
@Composable
fun FeeChip(entry: Entry, book: Book) {
    var open by remember { mutableStateOf(false) }
    val currency = entry.currency(book)
    val fee = entry.feeMinor(book)
    FilterChip(fee > 0, { open = true }, { Text(if (fee > 0) "Fee ${Money.format(fee, currency)}" else "Fee") })
    if (!open) return
    var choosing by remember { mutableStateOf(false) }
    AlertDialog(
        { open = false }, modifier = Modifier.imePadding(), title = { Text("Transfer fee") }, confirmButton = { TextButton({ open = false }) { Text("Done") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    entry.fee, { entry.fee = it }, Modifier.fillMaxWidth(), label = { Text("Fee") }, suffix = { Text(currency) }, singleLine = true,
                    supportingText = { Text("Part of the amount that leaves the account, and counted as spending") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedButton({ choosing = true }, Modifier.fillMaxWidth()) { Text("Category: ${book.path(entry.categoryId) ?: "same as last time"}") }
            }
        },
    )
    if (choosing) CategoryPicker(book, listOf(false), "Same as last time", { choosing = false }) { entry.feeCategory(it); choosing = false }
}
