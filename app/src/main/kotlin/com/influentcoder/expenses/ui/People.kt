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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Card
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.NameInNotes
import com.influentcoder.expenses.data.Person

/** "Anna's Visa ··1234 · Anna" */
fun Card.title(book: Book): String =
    listOfNotNull(if (last4.isEmpty()) label else "$label ··$last4", book.personName(personId).takeIf { book.people.isNotEmpty() }).joinToString(" · ")

@Composable
fun PeopleScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val names by remember { vm.repo.namesInNotes() }.collectAsStateWithLifecycle(emptyList())
    var previewing by remember { mutableStateOf(false) }
    if (previewing) return NamesScreen(vm, book, names) { previewing = false }

    var person by remember { mutableStateOf<Person?>(null) }
    var card by remember { mutableStateOf<Card?>(null) }
    val likely = names.filter { it.looksLikeName || book.people.any { p -> p.name.equals(it.name, true) } }.sumOf { it.txns.size }
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("People and cards", onBack) }
        if (likely > 0) item { Item("Names in notes", { previewing = true }) { Text("$likely notes end in a name in brackets. Tap to preview turning them into people") } }
        item { SectionLabel("People", Modifier.padding(horizontal = 16.dp)) }
        item { Text(Book.ME, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyLarge) }
        items(book.people, key = { "person ${it.id}" }) { p -> Item(p.name, { person = p }) }
        item { OutlinedButton({ person = Person(name = "") }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { Text("Add person") } }
        item { SectionLabel("Cards", Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) }
        items(book.cards.sortedBy { it.archived }, key = { "card ${it.id}" }) { c ->
            Item(c.title(book), { card = c }) { Text(listOfNotNull(book.account(c.accountId)?.name, "archived".takeIf { c.archived }).joinToString(" · ")) }
        }
        item { OutlinedButton({ card = Card(accountId = 0, label = "") }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { Text("Add card") } }
    }
    person?.let { PersonDialog(vm, book, it) { person = null } }
    card?.let { CardDialog(vm, book, it) { card = null } }
}

@Composable
private fun PersonDialog(vm: MainViewModel, book: Book, person: Person, onDismiss: () -> Unit) {
    val new = person.id == 0L
    var name by remember { mutableStateOf(person.name) }
    val same = book.people.find { it.id != person.id && it.name.equals(name.trim(), true) }?.name ?: Book.ME.takeIf { name.trim().equals(it, true) }
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.imePadding(), title = { Text(if (new) "New person" else "Edit person") },
        confirmButton = {
            TextButton({ onDismiss(); vm.launch { vm.repo.savePerson(person.id.takeIf { !new }, name) } }, enabled = name.isNotBlank() && !(new && same != null)) {
                Text(if (same != null && !new) "Merge" else "Save")
            }
        },
        dismissButton = { if (!new) TextButton({ onDismiss(); vm.launch { vm.repo.deletePerson(person.id) } }) { Text("Delete") } },
        text = {
            OutlinedTextField(
                name, { name = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true,
                supportingText = same?.let { { Text(if (new) "$it already exists" else "Moves everything to $it. This can't be undone") } },
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words),
            )
        },
    )
}

@Composable
private fun CardDialog(vm: MainViewModel, book: Book, card: Card, onDismiss: () -> Unit) {
    val new = card.id == 0L
    var label by remember { mutableStateOf(card.label) }
    var last4 by remember { mutableStateOf(card.last4) }
    var accountId by remember { mutableStateOf(card.accountId.takeIf { !new }) }
    var personId by remember { mutableStateOf(card.personId) }
    val result = accountId?.let { card.copy(accountId = it, personId = personId, label = label, last4 = last4) }?.takeIf { label.isNotBlank() && last4.length in listOf(0, 4) }
    fun save(c: Card) { onDismiss(); vm.launch { vm.repo.save(c) } }
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.imePadding(), title = { Text(if (new) "New card" else "Edit card") },
        confirmButton = { TextButton({ result?.let(::save) }, enabled = result != null) { Text("Save") } },
        dismissButton = {
            if (!new) Row {
                TextButton({ onDismiss(); vm.launch { vm.repo.deleteCard(card.id) } }) { Text("Delete") }
                TextButton({ save(card.copy(archived = !card.archived)) }) { Text(if (card.archived) "Restore" else "Archive") }
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(label, { label = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Label") }, singleLine = true, keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words))
                OutlinedTextField(
                    last4, { s -> if (s.length <= 4 && s.all { it in '0'..'9' }) last4 = s }, Modifier.fillMaxWidth(), label = { Text("Last 4 digits") }, singleLine = true,
                    supportingText = { Text("Optional. Matches the card on bank statements") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Choice("Account", book.account(accountId)?.name ?: "choose", book.activeAccounts.map { it.name to { accountId = it.id } })
                Choice("Person", book.personName(personId), (listOf(null) + book.people.map { it.id }).map { id -> book.personName(id) to { personId = id } })
            }
        },
    )
}

@Composable
private fun Choice(label: String, value: String, options: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth()) { Text("$label: $value") }
        DropdownMenu(open, { open = false }) { options.forEach { (name, pick) -> DropdownMenuItem({ Text(name) }, { pick(); open = false }) } }
    }
}

/** Shows exactly what would change. Nothing does until the button is tapped. */
@Composable
private fun NamesScreen(vm: MainViewModel, book: Book, names: List<NameInNotes>, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    fun known(n: NameInNotes) = book.people.find { it.name.equals(n.name, true) }?.name ?: Book.ME.takeIf { it.equals(n.name, true) }
    val skipped = remember { mutableStateMapOf<String, Boolean>() }
    val targets = remember { mutableStateMapOf<String, String>() }
    fun ticked(n: NameInNotes) = !(skipped[n.name] ?: !(n.looksLikeName || known(n) != null))
    fun target(n: NameInNotes) = targets[n.name] ?: known(n) ?: n.name
    val picked = names.filter(::ticked)
    val count = picked.sumOf { it.txns.size }

    fun apply() {
        val changes = picked.map { it to target(it) }
        vm.launch {
            val created = vm.repo.assignNames(changes)
            vm.offerUndo(if (count == 1) "Changed 1 note" else "Changed $count notes") { vm.repo.restoreNames(changes.map { it.first }, created) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TitleBar("Names in notes", onBack)
        Text(
            if (names.isEmpty()) "No notes end in a name in brackets." else "Nothing changes until you apply. Untick what isn't a person.",
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyColumn(Modifier.weight(1f)) {
            names.forEach { n ->
                item(key = n.name) {
                    var open by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().clickable { skipped[n.name] = ticked(n) }.padding(start = 8.dp, end = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(ticked(n), { skipped[n.name] = !it })
                        Text("(${n.name}) · ${n.txns.size}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (ticked(n)) Box {
                            val to = target(n)
                            val new = to != Book.ME && book.people.none { it.name.equals(to, true) }
                            AssistChip({ open = true }, { Text(if (new) "New: $to" else "→ $to") })
                            DropdownMenu(open, { open = false }) {
                                (listOf(Book.ME) + book.people.map { it.name } + n.name).distinctBy { it.lowercase() }.forEach { o -> DropdownMenuItem({ Text(o) }, { targets[n.name] = o; open = false }) }
                            }
                        }
                    }
                }
                items(n.txns, key = { it.id }) { t ->
                    val colors = MaterialTheme.colorScheme
                    Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 20.dp, bottom = 10.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text(t.note, Modifier.weight(1f), textDecoration = if (ticked(n)) TextDecoration.LineThrough else null, color = colors.onSurfaceVariant)
                            Text("${dayLabel(t.date)} · ${Money.format(t.amount, book.account(t.accountId)?.currency ?: book.home)}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        if (ticked(n)) Text(NameInNotes.strip(t.note).ifEmpty { "(no note)" } + " · " + target(n))
                    }
                }
            }
        }
        if (names.isNotEmpty()) Button(::apply, Modifier.fillMaxWidth().padding(12.dp), enabled = count > 0) { Text(if (count == 1) "Apply to 1 transaction" else "Apply to $count transactions") }
    }
}
