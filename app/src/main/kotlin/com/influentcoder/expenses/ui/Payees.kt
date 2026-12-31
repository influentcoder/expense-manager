package com.influentcoder.expenses.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.PayeeInfo

/** Names starting with [text] come first; within each group, the most used do. */
private fun Book.payeesMatching(text: String): List<PayeeInfo> {
    val s = text.trim()
    return payees.filter { it.payee.name.contains(s, ignoreCase = true) }.sortedByDescending { it.payee.name.startsWith(s, ignoreCase = true) }
}

/** Picks a payee or types a new one, which is only created when the transaction is saved. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PayeePicker(book: Book, current: String, kind: Kind, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val typed = text.trim()
    val matches = remember(book, text) { book.payeesMatching(text) }
    val exact = book.payee(typed)
    val focus = remember { FocusRequester() }
    ModalBottomSheet(onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(Modifier.fillMaxHeight(0.9f).imePadding().padding(horizontal = 16.dp)) {
            OutlinedTextField(
                text, { text = it.take(100) }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                label = { Text(if (kind == Kind.INCOME || kind == Kind.REIMBURSEMENT) "Who paid you?" else "Who did you pay?") },
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions { if (typed.isEmpty()) onDismiss() else onPick(exact?.payee?.name ?: typed) },
            )
            LazyColumn {
                if (typed.isEmpty() && current.isNotEmpty()) item(key = "none") { Item("No payee", { onPick("") }) }
                items(matches, key = { it.payee.id }) { p ->
                    val category = book.category(book.usualCategory(p.payee.name, kind))
                    Item(p.payee.name, { onPick(p.payee.name) }, trailing = category?.let { { Text("${it.emoji} ${it.name}") } })
                }
                // Last, so that a payee that already exists is the easier one to pick.
                if (typed.isNotEmpty() && exact == null) item(key = "new") { Item("Add \"$typed\"", { onPick(typed) }) }
            }
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
    }
}

@Composable
fun PayeesScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    var editing by remember { mutableStateOf<PayeeInfo?>(null) }
    val sorted = remember(book) { book.payees.sortedBy { it.payee.name.lowercase() } }
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Payees", onBack) }
        if (sorted.isEmpty()) item {
            Text("Payees appear here once you use them on a transaction.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(sorted, key = { it.payee.id }) { p ->
            val usual = listOfNotNull(p.expenseCategoryId, p.incomeCategoryId).mapNotNull { book.category(it)?.name }
            val uses = when (p.uses) { 0 -> "Not used"; 1 -> "1 transaction"; else -> "${p.uses} transactions" }
            Item(p.payee.name, { editing = p }) { Text((listOf(uses) + usual).joinToString(" · ")) }
        }
    }
    editing?.let { PayeeDialog(vm, book, it) { editing = null } }
}

@Composable
private fun PayeeDialog(vm: MainViewModel, book: Book, info: PayeeInfo, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(info.payee.name) }
    val other = book.payee(name)?.payee?.takeIf { it.id != info.payee.id }
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.imePadding(),
        title = { Text("Edit payee") },
        confirmButton = {
            TextButton({ onDismiss(); vm.launch { vm.repo.renamePayee(info.payee.id, name) } }, enabled = name.isNotBlank()) {
                Text(if (other != null) "Merge" else "Save")
            }
        },
        dismissButton = {
            if (info.uses == 0) TextButton({ onDismiss(); vm.launch { vm.repo.deletePayee(info.payee.id) } }) { Text("Delete") }
        },
        text = {
            OutlinedTextField(
                name, { name = it.take(100) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true,
                supportingText = other?.let { { Text("Moves everything to ${it.name}. This can't be undone") } },
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words),
            )
        },
    )
}
