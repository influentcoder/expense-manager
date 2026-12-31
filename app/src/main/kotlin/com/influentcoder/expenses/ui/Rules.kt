package com.influentcoder.expenses.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Rule
import com.influentcoder.expenses.data.RuleChange
import com.influentcoder.expenses.data.RuleDraft
import com.influentcoder.expenses.data.RuleEffect
import kotlinx.coroutines.delay

/** "Lidl · Food/Groceries" */
private fun Rule.outcome(book: Book): String = listOfNotNull(
    book.payee(payeeId)?.name, book.path(categoryId), kind?.let { label(it) + book.account(otherAccountId)?.let { a -> " with ${a.name}" }.orEmpty() },
    book.personName(personId).takeIf { setsPerson },
).joinToString(" · ")

private fun Rule.scope(book: Book): String =
    listOfNotNull(book.account(accountId)?.name, direction(moneyIn).takeIf { moneyIn != null && (kind == null || kind == Kind.TRANSFER) }).joinToString(", ")

private fun direction(moneyIn: Boolean?) = when (moneyIn) { null -> "Money in or out"; true -> "Money in"; false -> "Money out" }

@Composable
fun RulesScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Rules", onBack) }
        item {
            Text(
                "Rules fill in imported transactions. If several match, the one with the longest text applies. A category you set by hand never changes.",
                Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
            )
        }
        items(book.rules, key = { it.id }) { r ->
            val scope = r.scope(book)
            Item(r.text, { vm.rule = r }) { Text(r.outcome(book) + if (scope.isEmpty()) "" else "\nOnly: $scope") }
        }
        item { OutlinedButton({ vm.rule = Rule(text = "") }, Modifier.padding(16.dp)) { Text("Add rule") } }
    }
}

/** Edits a rule above a list of what it would change. Nothing does until the button is tapped. */
@Composable
fun RuleScreen(vm: MainViewModel, book: Book, original: Rule, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    var rule by remember { mutableStateOf(original) }
    var payee by remember { mutableStateOf(book.payee(original.payeeId)?.name ?: "") }
    var effect by remember { mutableStateOf<RuleEffect?>(null) }
    var problem by remember { mutableStateOf("") }
    var skipped by remember { mutableStateOf(emptySet<Long>()) }
    var choosingPayee by remember { mutableStateOf(false) }
    var choosingCategory by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val transfer = rule.kind == Kind.TRANSFER
    val draft = RuleDraft(rule, if (transfer) "" else payee)

    LaunchedEffect(rule, payee, book) {
        effect = null // A preview of something else must not be applied.
        delay(150)
        try { effect = vm.repo.preview(draft); problem = "" } catch (e: IllegalArgumentException) { problem = e.message.orEmpty() }
    }
    val changes = effect?.changes.orEmpty()
    val chosen = changes.mapTo(HashSet()) { it.old.id } - skipped

    fun save() {
        onBack()
        vm.launch({ vm.rule = rule }) {
            val saved = vm.repo.save(draft, chosen)
            vm.offerUndo(if (chosen.isEmpty()) "Rule saved" else "Rule saved, ${chosen.size} changed") { vm.repo.undo(saved) }
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        TitleBar(if (original.id == 0L) "New rule" else "Edit rule", onBack)
        LazyColumn(Modifier.weight(1f)) {
            item {
                Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        rule.text, { rule = rule.copy(text = it.take(200)) }, Modifier.fillMaxWidth(), label = { Text("When the bank's text has") }, singleLine = true,
                        supportingText = { Text("Whole words, in any case. Leave out numbers and places that vary") }, keyboardOptions = KeyboardOptions(KeyboardCapitalization.Characters),
                    )
                    Choice("Account", book.account(rule.accountId)?.name ?: "any", listOf("Any" to { rule = rule.copy(accountId = null) }) + book.activeAccounts.map { it.name to { rule = rule.copy(accountId = it.id) } })
                    if (rule.kind == null || transfer) Choice("Direction", direction(rule.moneyIn).lowercase(), listOf(null, false, true).map { direction(it) to { rule = rule.copy(moneyIn = it) } })
                    SectionLabel("Then set")
                    if (!transfer) {
                        OutlinedButton({ choosingPayee = true }, Modifier.fillMaxWidth()) { Text("Payee: ${payee.ifEmpty { "leave open" }}") }
                        OutlinedButton({ choosingCategory = true }, Modifier.fillMaxWidth()) { Text("Category: ${book.path(rule.categoryId) ?: "leave open"}") }
                    }
                    Choice("Type", rule.kind?.let(::label) ?: "leave open", (listOf(null) + Kind.entries).map { k -> (k?.let(::label) ?: "Leave open") to { rule = rule.with(k, book) } })
                    if (transfer) Choice("Other account", book.account(rule.otherAccountId)?.name ?: "choose", book.activeAccounts.filter { it.id != rule.accountId }.map { it.name to { rule = rule.copy(otherAccountId = it.id) } })
                    if (book.people.isNotEmpty()) Choice(
                        "Person", if (rule.setsPerson) book.personName(rule.personId) else "leave open",
                        listOf("Leave open" to { rule = rule.copy(setsPerson = false, personId = null) }) +
                            (listOf(null) + book.people.map { it.id }).map { id -> book.personName(id) to { rule = rule.copy(setsPerson = true, personId = id) } },
                    )
                }
            }
            item {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
                    SectionLabel("Past transactions")
                    val kept = effect?.kept.orEmpty().size
                    if (problem.isNotEmpty()) Text(if (rule.text.isBlank()) "Enter the text to look for." else problem, color = if (rule.text.isBlank()) colors.onSurfaceVariant else colors.error)
                    else if (effect != null) Text(
                        when {
                            transfer -> "These stay as they are, as the other account may have its side already."
                            changes.isEmpty() -> "None would change."
                            else -> "Ticked ones change when you save."
                        } + if (kept > 0) " In $kept, the category stays, as it was set by hand." else "",
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            items(changes, key = { it.old.id }) { c -> ChangeRow(c, book, c.old.id in chosen) { skipped = if (c.old.id in skipped) skipped - c.old.id else skipped + c.old.id } }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), Arrangement.SpaceBetween) {
            if (original.id != 0L) TextButton({
                onBack()
                vm.launch { val old = vm.repo.deleteRule(original.id); vm.offerUndo("Rule deleted") { vm.repo.save(RuleDraft(old.copy(id = 0))) } }
            }) { Text("Delete") } else TextButton(onBack) { Text("Cancel") }
            Button(::save, enabled = effect != null) { Text(if (chosen.isEmpty()) "Save rule" else "Save and change ${chosen.size}") }
        }
    }
    if (choosingPayee) PayeePicker(book, payee, rule.kind ?: if (rule.moneyIn == true) Kind.INCOME else Kind.EXPENSE, { choosingPayee = false }) { payee = it; choosingPayee = false }
    if (choosingCategory) CategoryPicker(book, rule.sides(), "Leave open", { choosingCategory = false }) { rule = rule.copy(categoryId = it); choosingCategory = false }
}

/** With another type, and without what no longer goes with it. */
private fun Rule.with(k: Kind?, book: Book): Rule {
    val income = book.category(categoryId)?.income
    return copy(
        kind = k, moneyIn = if (k == null || k == Kind.TRANSFER) moneyIn else k != Kind.EXPENSE, otherAccountId = otherAccountId.takeIf { k == Kind.TRANSFER },
        categoryId = categoryId.takeIf { k == null || (k != Kind.TRANSFER && income == (k == Kind.INCOME)) },
    )
}

@Composable
private fun ChangeRow(c: RuleChange, book: Book, ticked: Boolean, onToggle: () -> Unit) {
    val (old, new) = c.old to c.new
    val was = book.payee(old.payeeId)?.name ?: old.note.ifEmpty { "No payee" }
    fun change(from: String, to: String) = if (from == to) null else "$from → $to"
    val currency = book.account(old.accountId)?.currency ?: book.home
    Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(ticked, { onToggle() })
        Column(Modifier.weight(1f)) {
            Text(if (new.payeeId != old.payeeId || c.payee != book.payee(old.payeeId)?.name) "$was → ${c.payee}" else was)
            val others = listOfNotNull(
                change(book.path(old.categoryId) ?: "Uncategorised", book.path(new.categoryId) ?: "Uncategorised"), change(label(old.kind), label(new.kind)),
                change(book.personName(old.personId), book.personName(new.personId)),
            )
            Text((listOf(dayLabel(old.date)) + others).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(Money.format(old.amount, currency), Modifier.padding(start = 12.dp))
    }
}

private fun Rule.sides() = when {
    kind != null -> listOf(kind == Kind.INCOME)
    moneyIn != null -> listOf(moneyIn)
    else -> listOf(false, true)
}

/** Expense categories, income ones or both, as [income] says. [none] offers to have none. */
@Composable
fun CategoryPicker(book: Book, income: List<Boolean>, none: String?, onDismiss: () -> Unit, onPick: (Long?) -> Unit) {
    AlertDialog(
        onDismiss, confirmButton = {}, dismissButton = { TextButton(onDismiss) { Text("Cancel") } }, title = { Text("Category") },
        text = {
            LazyColumn {
                if (none != null) item { Item(none, { onPick(null) }) }
                items(income.flatMap { book.topLevel(it) }.flatMap { listOf(it) + book.subs(it.id) }, key = { it.id }) { c -> Item("${c.emoji} ${book.path(c.id)}", { onPick(c.id) }) }
            }
        },
    )
}
