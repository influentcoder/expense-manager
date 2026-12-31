package com.influentcoder.expenses.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.AccountBalance
import com.influentcoder.expenses.data.AccountType
import com.influentcoder.expenses.data.BalanceCheck
import com.influentcoder.expenses.data.CardBill
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Money
import java.time.LocalDate

@Composable
fun AccountsScreen(vm: MainViewModel, book: Book) {
    book.balances.find { it.account.id == vm.account }?.let { return AccountScreen(vm, it, book) { vm.account = null } }
    var editing by remember { mutableStateOf<Account?>(null) }
    val checks by remember { vm.repo.latestChecks() }.collectAsStateWithLifecycle(emptyMap())
    val bills by remember { vm.repo.bills() }.collectAsStateWithLifecycle(emptyMap())
    val total = remember(book) { book.totalBalance(LocalDate.now()) }
    val (archived, active) = book.balances.partition { it.account.archived }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(Modifier.padding(20.dp)) {
                Text("Total", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                Text(Money.format(total.total, book.home), style = MaterialTheme.typography.headlineMedium)
                MissingRates(total)
            }
        }
        items(active, key = { it.account.id }) { AccountRow(it, book, checks[it.account.id], bills[it.account.id]) { vm.account = it.account.id } }
        item { OutlinedButton({ editing = Account(name = "", currency = book.home) }, Modifier.padding(20.dp)) { Text("Add account") } }
        if (archived.isNotEmpty()) item { SectionLabel("Archived", Modifier.padding(horizontal = 20.dp)) }
        items(archived, key = { it.account.id }) { AccountRow(it, book, checks[it.account.id], null) { vm.account = it.account.id } }
    }
    editing?.let { AccountDialog(it, book, { editing = null }) { a -> editing = null; vm.launch { vm.repo.save(a) } } }
}

@Composable
private fun AccountRow(b: AccountBalance, book: Book, check: BalanceCheck?, bill: CardBill?, onClick: () -> Unit) {
    val (a, balance) = b
    Item(
        a.name, onClick,
        detail = {
            Column {
                if (bill != null && bill.left > 0) Text(bill.label(a.currency), color = if (bill.isOverdue(LocalDate.now())) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                Text(if (check == null) a.currency else "${a.currency} · ${check.label(a.currency)}", color = if (check?.matches == false) MaterialTheme.colorScheme.error else Color.Unspecified)
            }
        },
        trailing = {
            Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                Text(Money.format(balance, a.currency), style = MaterialTheme.typography.bodyLarge)
                if (a.currency != book.home) book.convert(balance, a.currency, book.home, LocalDate.now())?.let {
                    Text("≈ " + Money.format(it, book.home), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
    )
}

/** "€52.00 to pay by 28 Jan" */
fun CardBill.label(currency: String): String = "${Money.format(left, currency)} to pay" + (dueDate?.let { " by ${dayLabel(it)}" } ?: "")

@Composable
private fun DayField(label: String, value: String, ok: Boolean, modifier: Modifier, onChange: (String) -> Unit) = OutlinedTextField(
    value, { s -> if (s.length <= 2 && s.all { it in '0'..'9' }) onChange(s) }, modifier, label = { Text(label) }, singleLine = true, isError = !ok,
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
)

@Composable
fun AccountDialog(account: Account, book: Book, onDismiss: () -> Unit, onSave: (Account) -> Unit) {
    var name by remember { mutableStateOf(account.name) }
    var currency by remember { mutableStateOf(account.currency) }
    var opening by remember { mutableStateOf(if (account.opening == 0L) "" else Money.toDecimal(account.opening, account.currency).toPlainString()) }
    var date by remember { mutableStateOf(account.openingDate) }
    var type by remember { mutableStateOf(account.type) }
    var statementDay by remember { mutableStateOf(account.statementDay?.toString() ?: "") }
    var dueDay by remember { mutableStateOf(account.dueDay?.toString() ?: "") }
    val card = type == AccountType.CREDIT_CARD
    fun isDay(s: String) = s.isEmpty() || s.toInt() in 1..31
    val daysOk = !card || (isDay(statementDay) && isDay(dueDay) && (dueDay.isEmpty() || statementDay.isNotEmpty()))
    var dating by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    val minor = if (opening.isBlank()) 0 else runCatching { Money.toMinor(opening.trim().replace(',', '.').toBigDecimal(), currency) }.getOrNull()
    val result = minor?.let { account.copy(name = name, currency = currency, opening = it, openingDate = date, type = type, statementDay = statementDay.toIntOrNull(), dueDay = dueDay.toIntOrNull()) }?.takeIf { name.isNotBlank() && daysOk }
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.imePadding(),
        title = { Text(if (account.id == 0L) "New account" else "Edit account") },
        confirmButton = { TextButton({ result?.let(onSave) }, enabled = result != null) { Text("Save") } },
        dismissButton = {
            if (account.id != 0L) TextButton({ onSave(account.copy(archived = !account.archived)) }) { Text(if (account.archived) "Restore" else "Archive") }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true, keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words))
                Choice("Type", if (card) "credit card" else "regular", listOf("Regular" to { type = AccountType.REGULAR }, "Credit card" to { type = AccountType.CREDIT_CARD }))
                if (card) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        DayField("Statement day", statementDay, isDay(statementDay), Modifier.weight(1f)) { statementDay = it }
                        DayField("Due day", dueDay, isDay(dueDay), Modifier.weight(1f)) { dueDay = it }
                    }
                    Text("Days of the month, as on your card's statement.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedButton({ choosing = true }, Modifier.fillMaxWidth()) { Text("Currency: $currency") }
                OutlinedTextField(
                    opening, { opening = it }, Modifier.fillMaxWidth(), label = { Text("Opening balance") }, isError = minor == null, singleLine = true,
                    supportingText = { Text("Negative if you owe money, as on a credit card") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
                OutlinedButton({ dating = true }, Modifier.fillMaxWidth()) { Text("At the start of: " + (date?.let(::dayLabel) ?: "first transaction")) }
            }
        },
    )
    if (dating) DayPicker(date ?: LocalDate.now(), { dating = false }) { date = it; dating = false }
    if (choosing) CurrencyPicker(book, { choosing = false }) { currency = it; choosing = false }
}
