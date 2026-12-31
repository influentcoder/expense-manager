package com.influentcoder.expenses.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.data.AccountBalance
import com.influentcoder.expenses.data.AccountType
import com.influentcoder.expenses.data.BalanceCheck
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Checkpoint
import com.influentcoder.expenses.data.Ledger
import com.influentcoder.expenses.data.Money
import java.time.LocalDate
import kotlin.math.abs

/** "✓ matches bank, 30 Nov" */
fun BalanceCheck.label(currency: String): String = "${verdict(difference, currency)}, ${dayLabel(checkpoint.date)}"

private fun verdict(difference: Long, currency: String) = when {
    difference == 0L -> "✓ matches bank"
    else -> "bank has ${Money.format(abs(difference), currency)} ${if (difference > 0) "more" else "less"}"
}

/** An account next to what the bank says about it. */
@Composable
fun AccountScreen(vm: MainViewModel, b: AccountBalance, book: Book, onBack: () -> Unit) {
    val (a, balance) = b
    BackHandler { if (vm.check != null) vm.check = null else onBack() }
    val checks by remember(a.id) { vm.repo.checks(a.id) }.collectAsStateWithLifecycle(emptyList())
    val bills by remember { vm.repo.bills() }.collectAsStateWithLifecycle(null)
    val open = checks.find { it.checkpoint.date == vm.check }
    if (open != null) return CheckScreen(vm, open, book, a.currency) { vm.check = null }

    var editing by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar(a.name) { vm.check = null; onBack() } }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(Money.format(balance, a.currency), style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Opening balance ${Money.format(a.opening, a.currency)}" + (a.openingDate?.let { ", ${dayLabel(it)}" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                )
            }
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                Button({ recording = true }) { Text("Check with bank") }
                OutlinedButton({ editing = true }) { Text("Edit account") }
            }
        }
        if (a.type == AccountType.CREDIT_CARD) item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(4.dp)) {
                SectionLabel("Credit card")
                Figure("Owed now", Money.format(maxOf(0, -balance), a.currency))
                val bill = bills?.get(a.id)
                if (bills == null) Unit
                else if (bill == null) Text(if (a.statementDay == null) "Set the statement and due days under Edit account to see what to pay, and when." else "The last statement is from before the opening balance.", color = colors.onSurfaceVariant)
                else {
                    Figure("Statement of ${dayLabel(bill.statementDate)}", Money.format(bill.billed, a.currency))
                    if (bill.paid > 0) Figure("Paid since", Money.format(bill.paid, a.currency))
                    if (bill.left > 0) Figure("To pay" + (bill.dueDate?.let { " by ${dayLabel(it)}" } ?: ""), Money.format(bill.left, a.currency), if (bill.isOverdue(LocalDate.now())) colors.error else colors.primary)
                    else Text("✓ Nothing left to pay", color = colors.primary)
                    Text("Next statement: ${dayLabel(bill.nextStatement)}. A payment is a transfer to this account.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        item { SectionLabel("Balance checks", Modifier.padding(start = 16.dp, top = 12.dp)) }
        if (checks.isEmpty()) item {
            Text("Enter the balance from a bank statement to see whether everything is here.", Modifier.padding(horizontal = 16.dp), color = colors.onSurfaceVariant)
        }
        items(checks, key = { it.checkpoint.id }) { c ->
            Item(
                dayLabel(c.checkpoint.date), { vm.check = c.checkpoint.date },
                detail = { Text(verdict(c.difference, a.currency), color = if (c.matches) Color.Unspecified else colors.error) },
                trailing = { Text(Money.format(c.checkpoint.balance, a.currency), style = MaterialTheme.typography.bodyLarge) },
            )
        }
    }
    if (editing) AccountDialog(a, book, { editing = false }) { new -> editing = false; vm.launch { vm.repo.save(new) } }
    if (recording) CheckDialog(vm, b, { recording = false }) { c -> recording = false; vm.launch { vm.repo.record(c); vm.check = c.date } }
}

@Composable
private fun CheckScreen(vm: MainViewModel, c: BalanceCheck, book: Book, currency: String, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar(dayLabel(c.checkpoint.date), onBack) }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(4.dp)) {
                Figure("Bank", Money.format(c.checkpoint.balance, currency))
                Figure("This app", Money.format(c.ledger, currency))
                if (c.matches) Text("✓ These match", color = colors.primary)
                else Figure("Difference", Money.format(c.difference, currency), colors.error)
                TextButton({
                    onBack()
                    vm.launch {
                        vm.repo.deleteCheckpoint(c.checkpoint.id)
                        vm.offerUndo("Balance check deleted") { vm.repo.record(c.checkpoint) }
                    }
                }) { Text("Delete this check") }
            }
        }
        item {
            val since = c.since?.let { "Since ${dayLabel(it.date)}, when it last matched" } ?: "No earlier check matches, so this is everything up to then"
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                SectionLabel("Transactions: ${c.entries.size}")
                Text(since, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (!c.matches) Text("Look for one that is missing, double or has another amount than at the bank.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        items(c.entries, key = { it.txn.id }) { e ->
            val t = e.txn
            val name = book.payee(t.payeeId)?.name ?: t.note.ifEmpty { if (t.toAccountId != null) "Transfer" else book.category(t.categoryId)?.name ?: "Uncategorised" }
            Item(
                name, { vm.edit(t) }, detail = { Text(dayLabel(e.date) + if (t.pending) " · pending, not counted" else "") },
                trailing = { Text(Money.format(e.amount, currency), style = MaterialTheme.typography.bodyLarge) },
            )
        }
    }
}

@Composable
private fun Figure(label: String, value: String, color: Color = Color.Unspecified) = Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
    Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, style = MaterialTheme.typography.titleMedium, color = color)
}

@Composable
private fun CheckDialog(vm: MainViewModel, b: AccountBalance, onDismiss: () -> Unit, onSave: (Checkpoint) -> Unit) {
    val a = b.account
    val ledger by remember { vm.repo.ledger(a.id) }.collectAsStateWithLifecycle(null as Ledger?)
    var date by remember { mutableStateOf(LocalDate.now()) }
    var amount by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    val minor = amount.trim().ifEmpty { null }?.let { runCatching { Money.toMinor(it.replace(',', '.').toBigDecimal(), a.currency) }.getOrNull() }
    val ours = ledger?.balanceOn(date)
    val early = a.openingDate?.let { date < it } == true
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.imePadding(), title = { Text("Check with bank") },
        confirmButton = { TextButton({ minor?.let { onSave(Checkpoint(accountId = a.id, date = date, balance = it)) } }, enabled = minor != null) { Text("Save") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton({ picking = true }, Modifier.fillMaxWidth()) { Text("At the end of: ${dayLabel(date)}") }
                OutlinedTextField(
                    amount, { amount = it }, Modifier.fillMaxWidth(), label = { Text("Balance at the bank") }, singleLine = true, isError = amount.isNotBlank() && minor == null,
                    supportingText = { Text(if (b.balance < 0) "Negative if you owe money, as on a credit card" else "Without pending transactions") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
                if (ours != null) Text("This app: ${Money.format(ours, a.currency)}" + if (minor != null) "\n${verdict(minor - ours, a.currency).replaceFirstChar(Char::uppercase)}" else "")
                if (early) Text("This is before the opening balance (${dayLabel(a.openingDate)}), so the two can't be compared.", color = MaterialTheme.colorScheme.error)
            }
        },
    )
    if (picking) DayPicker(date, { picking = false }) { date = it; picking = false }
}
