package com.influentcoder.expenses.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.ImportInfo
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.data.UndoPlan
import java.time.Instant
import java.time.ZoneId

@Composable
fun ImportsScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val imports by remember { vm.repo.imports() }.collectAsStateWithLifecycle(null)
    var undoing by remember { mutableStateOf<Pair<ImportInfo, UndoPlan>?>(null) }
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Statement imports", onBack) }
        if (imports?.isEmpty() == true) item {
            Text("Statements you import with your AI assistant show up here, and can be undone.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(imports.orEmpty(), key = { it.batch.id }) { i ->
            val at = Instant.ofEpochMilli(i.batch.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
            Item(
                "${book.account(i.batch.accountId)?.name} · ${count(i.created, "new")}" + if (i.total > i.created) " · ${count(i.total - i.created, "matched")}" else "",
                { vm.launch { undoing = i to vm.repo.undoPlan(i.batch.id) } },
                detail = { Text(listOf(i.firstDay, i.lastDay).distinct().joinToString(" to ") { dayLabel(it) } + ". Imported: ${dayLabel(at)}") },
                trailing = { Text("Undo", color = MaterialTheme.colorScheme.primary) },
            )
        }
    }
    undoing?.let { (info, plan) ->
        AlertDialog(
            onDismissRequest = { undoing = null }, title = { Text("Undo this import?") },
            confirmButton = {
                TextButton({
                    undoing = null
                    vm.launch { vm.repo.undoImport(info.batch.id); vm.snackbar.showSnackbar("Import undone. You can import the statement again") }
                }) { Text("Undo import") }
            },
            dismissButton = { TextButton({ undoing = null }) { Text("Keep") } },
            text = { UndoDetails(plan, book) },
        )
    }
}

@Composable
private fun UndoDetails(plan: UndoPlan, book: Book) {
    val lost = plan.deleted.count { it.id in plan.edited }
    LazyColumn(Modifier.heightIn(max = 360.dp)) {
        if (lost > 0) item { Text("${count(lost, "transaction")} you changed since will be deleted too.", Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
        section("Will be deleted: ${plan.deleted.size}", plan.deleted, book)
        section("Will be put back as before: ${plan.restored.size}", plan.restored, book)
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.section(title: String, txns: List<Txn>, book: Book) {
    if (txns.isEmpty()) return
    item { Text(title, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.titleSmall) }
    items(txns, key = { it.id }) { t ->
        Column(Modifier.padding(vertical = 4.dp)) {
            Text(book.payee(t.payeeId)?.name ?: t.note.ifEmpty { book.account(t.toAccountId)?.let { "To ${it.name}" } ?: book.category(t.categoryId)?.name ?: "Uncategorised" })
            Text(
                "${dayLabel(t.date)} · ${Money.format(t.amount, book.account(t.accountId)?.currency ?: book.home)}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun count(n: Int, what: String) = if (what == "transaction" && n != 1) "$n transactions" else "$n $what"
