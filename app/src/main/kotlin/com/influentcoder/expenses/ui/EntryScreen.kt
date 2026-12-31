package com.influentcoder.expenses.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.R
import com.influentcoder.expenses.data.Account
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Category
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Type an amount, tap a category: saved. The other order works too, finishing with ✓.
 * Account, date, currency and note all have defaults and sit one tap away.
 */
@Composable
fun EntryScreen(vm: MainViewModel, entry: Entry, book: Book) {
    LaunchedEffect(entry, book) { entry.load(book) }
    val isNew = entry.original == null
    var openCategory by remember(entry, entry.kind) { mutableStateOf<Long?>(null) }
    BackHandler(openCategory != null) { openCategory = null }
    StoredLinks(vm, entry)

    fun pick(id: Long) {
        openCategory = null
        entry.pickCategory(id)
        if (isNew) vm.save(entry, book) // Does nothing until there is an amount.
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (vm.edited === entry) IconButton(vm::closeEditor) { Icon(painterResource(R.drawable.ic_close), "Close") }
            KindSelector(entry, book, Modifier.weight(1f))
            if (entry.original != null) IconButton({ vm.delete(entry.original) }) { Icon(painterResource(R.drawable.ic_delete), "Delete") }
        }
        Amounts(entry, book)
        Details(vm, entry, book)
        PaidBack(vm, entry, book)
        // At the bottom, next to the keypad, to stay within reach of a thumb.
        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp), Alignment.BottomStart) {
            if (entry.kind == Kind.TRANSFER) TransferAccounts(entry, book)
            else Categories(vm, entry, book, openCategory, { openCategory = it }, ::pick)
        }
        Keypad(entry, book, onSave = { vm.save(entry, book) })
    }
}

private fun label(k: Kind) = when (k) {
    Kind.EXPENSE -> "Expense"
    Kind.INCOME -> "Income"
    Kind.TRANSFER -> "Transfer"
    Kind.REIMBURSEMENT -> "Money back"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KindSelector(entry: Entry, book: Book, modifier: Modifier) {
    SingleChoiceSegmentedButtonRow(modifier) {
        Kind.entries.forEachIndexed { i, k ->
            SegmentedButton(
                selected = entry.kind == k, onClick = { entry.changeKind(k, book) },
                shape = SegmentedButtonDefaults.itemShape(i, Kind.entries.size), icon = {},
                contentPadding = PaddingValues(horizontal = 6.dp),
            ) { Text(label(k), maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(8.sp, 14.sp, 0.5.sp)) }
        }
    }
}

@Composable
private fun Amounts(entry: Entry, book: Book) {
    var choosing by remember { mutableStateOf(false) }
    val currency = entry.currency(book)
    val other = entry.secondCurrency(book)
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (entry.kind == Kind.TRANSFER) currency else "$currency ▾",
                Modifier.clip(RoundedCornerShape(12.dp)).clickable(enabled = entry.kind != Kind.TRANSFER, onClickLabel = "Change currency") { choosing = true }
                    .padding(horizontal = 10.dp, vertical = 12.dp),
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AmountText(entry.amount.ifEmpty { "0" }, 48, active = !entry.editingSecond && entry.amount.isNotEmpty()) { entry.editingSecond = false }
        }
        if (other != null) {
            val value = entry.second?.let(::localized) ?: entry.secondMinor(book)?.let { "≈ " + localized(Money.toDecimal(it, other).toPlainString()) } ?: "enter amount"
            AmountText("$value $other", 20, active = entry.editingSecond) { entry.editingSecond = true }
        }
    }
    if (choosing) CurrencyPicker(book, onDismiss = { choosing = false }) { entry.changeCurrency(it, book); choosing = false }
}

@Composable
private fun AmountText(text: String, size: Int, active: Boolean, onClick: () -> Unit) {
    val color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        localized(text), Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp),
        color = color, fontSize = size.sp, lineHeight = (size * 1.2).sp, maxLines = 1,
    )
}

private fun localized(s: String) = s.replace('.', DecimalFormatSymbols.getInstance().decimalSeparator)

@Composable
private fun Details(vm: MainViewModel, entry: Entry, book: Book) {
    var editingNote by remember { mutableStateOf(false) }
    var choosingPayee by remember { mutableStateOf(false) }
    Chips {
        if (entry.kind == Kind.REIMBURSEMENT) LinksChip(vm, entry, book)
        if (entry.kind != Kind.TRANSFER) {
            AssistChip({ choosingPayee = true }, { Text(entry.payee.ifEmpty { "Payee" }, maxLines = 1, overflow = TextOverflow.Ellipsis) })
            AccountChip(entry, book)
        }
        if (book.people.isNotEmpty()) PersonChip(entry, book)
        if (entry.original?.pending == true) FilterChip(entry.pending, { entry.pending = !entry.pending }, { Text("Pending") })
        DateChip(entry)
        AssistChip({ editingNote = true }, { Text(entry.note.ifEmpty { "Note" }, maxLines = 1, overflow = TextOverflow.Ellipsis) })
        if (entry.kind == Kind.EXPENSE && entry.original == null) AwaitingChip(entry)
    }
    if (choosingPayee) PayeePicker(book, entry.payee, entry.kind, { choosingPayee = false }) { entry.changePayee(it, book); choosingPayee = false }
    if (editingNote) NoteDialog(entry.note, onDismiss = { editingNote = false }) { entry.note = it; editingNote = false }
}

/** Wraps where there is room for a second row, and scrolls on small screens. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(content: @Composable () -> Unit) {
    val spacing = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
    if (LocalConfiguration.current.screenHeightDp >= 700) FlowRow(Modifier.fillMaxWidth(), spacing) { content() }
    else Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), spacing) { content() }
}

@Composable
private fun PersonChip(entry: Entry, book: Book) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip({ open = true }, { Text(book.personName(entry.personId)) }, Modifier.semantics { contentDescription = "Person: ${book.personName(entry.personId)}" })
        DropdownMenu(open, { open = false }) {
            (listOf(null) + book.people.map { it.id }).forEach { id -> DropdownMenuItem({ Text(book.personName(id)) }, { entry.pickPerson(id); open = false }) }
        }
    }
}

@Composable
private fun AccountChip(entry: Entry, book: Book) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip({ open = true }, { Text(book.card(entry.cardId)?.label ?: entry.account(book)?.name ?: "Account") })
        DropdownMenu(open, { open = false }) {
            book.activeAccounts.forEach { a ->
                DropdownMenuItem({ Text(if (a.currency == book.home) a.name else "${a.name} · ${a.currency}") }, { entry.changeAccount(a.id); open = false })
                book.activeCards.filter { it.accountId == a.id }.forEach { c ->
                    DropdownMenuItem({ Text("💳 " + c.title(book)) }, { entry.pickCard(c); open = false }, Modifier.padding(start = 16.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateChip(entry: Entry) {
    var open by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val today = LocalDate.now()
    Box {
        AssistChip({ open = true }, { Text(dayLabel(entry.date ?: today)) })
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("Today") }, { entry.date = null; open = false })
            DropdownMenuItem({ Text("Yesterday") }, { entry.date = today.minusDays(1); open = false })
            DropdownMenuItem({ Text("Pick a date…") }, { picking = true; open = false })
        }
    }
    if (picking) {
        val state = rememberDatePickerState((entry.date ?: today).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton({
                    state.selectedDateMillis?.let { entry.date = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                    picking = false
                }) { Text("OK") }
            },
        ) { DatePicker(state) }
    }
}

@Composable
private fun NoteDialog(initial: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.imePadding(),
        confirmButton = { TextButton({ onDone(text) }) { Text("Done") } },
        text = {
            OutlinedTextField(
                text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Note") }, singleLine = true,
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions { onDone(text) },
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferAccounts(entry: Entry, book: Book) {
    val from = entry.account(book)
    Column(Modifier.verticalScroll(rememberScrollState())) {
        listOf("From" to from?.id, "To" to entry.toAccountId).forEachIndexed { i, (label, selected) ->
            SectionLabel(label)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                book.activeAccounts.filter { i == 0 || it.id != from?.id }.forEach { a: Account ->
                    FilterChip(selected == a.id, { if (i == 0) entry.changeAccount(a.id) else entry.changeToAccount(a.id) }, { Text(a.name) })
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (book.activeAccounts.size < 2) Text("Add a second account to make transfers.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Categories(vm: MainViewModel, entry: Entry, book: Book, open: Long?, onOpen: (Long) -> Unit, onPick: (Long) -> Unit) {
    val frequentIds by remember(vm) { vm.repo.frequentCategories() }.collectAsStateWithLifecycle(emptyList())
    val frequent = if (entry.kind == Kind.EXPENSE) frequentIds.mapNotNull(book::category).filter { !it.archived } else emptyList()
    val parent = book.category(open)
    val tiles = if (parent != null) listOf(parent) + book.subs(parent.id) else book.topLevel(entry.kind == Kind.INCOME)
    val selectedTop = book.topOf(entry.categoryId)
    Column {
        if (parent == null && frequent.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                frequent.forEach { c -> FilterChip(entry.categoryId == c.id, { onPick(c.id) }, { Text("${c.emoji} ${c.name}") }) }
            }
        }
        LazyVerticalGrid(GridCells.Fixed(4), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(tiles, key = { it.id }) { c ->
                val inside = parent == null && selectedTop?.id == c.id
                // A top-level tile names the sub-category chosen inside it.
                val shown = if (inside) book.category(entry.categoryId)!! else c
                CategoryTile(shown, if (c.id == parent?.id) "All ${c.name}" else shown.name, selected = inside || entry.categoryId == c.id) {
                    if (parent == null && book.subs(c.id).isNotEmpty()) onOpen(c.id) else onPick(c.id)
                }
            }
        }
    }
}

@Composable
private fun CategoryTile(c: Category, label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.clip(RoundedCornerShape(16.dp)).background(if (selected) colors.primaryContainer else colors.surfaceContainer)
            .clickable(onClick = onClick).height(72.dp).fillMaxWidth().padding(4.dp),
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        Text(c.emoji, fontSize = 22.sp)
        Text(
            label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (selected) colors.onPrimaryContainer else colors.onSurface,
        )
    }
}

@Composable
private fun Keypad(entry: Entry, book: Book, onSave: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    fun tap() = haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
    val colors = MaterialTheme.colorScheme
    val ready = entry.toTxn(book) != null

    @Composable
    fun RowScope.digit(c: Char) = Key({ tap(); entry.press(c, book) }) { Text(localized(c.toString()), fontSize = 26.sp) }

    Row(Modifier.fillMaxWidth().height(232.dp).padding(bottom = 8.dp), Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(3f), Arrangement.spacedBy(6.dp)) {
            listOf("123", "456", "789").forEach { row -> Row(Modifier.weight(1f), Arrangement.spacedBy(6.dp)) { row.forEach { digit(it) } } }
            Row(Modifier.weight(1f), Arrangement.spacedBy(6.dp)) {
                digit('.')
                digit('0')
                Key({ tap(); entry.backspace() }, onLongClick = { tap(); entry.clear() }) { Icon(painterResource(R.drawable.ic_backspace), "Backspace") }
            }
        }
        Row(Modifier.weight(1f)) {
            Key(
                { tap(); onSave() }, color = if (ready) colors.primary else colors.surfaceContainer, enabled = ready,
            ) { Icon(painterResource(R.drawable.ic_check), "Save", tint = if (ready) colors.onPrimary else colors.outline) }
        }
    }
}

@Composable
private fun RowScope.Key(
    onClick: () -> Unit, onLongClick: (() -> Unit)? = null, color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    enabled: Boolean = true, content: @Composable () -> Unit,
) {
    Box(
        Modifier.weight(1f).fillMaxSize().clip(RoundedCornerShape(16.dp)).background(color)
            .combinedClickable(enabled = enabled, onLongClick = onLongClick, onClick = onClick),
        Alignment.Center,
    ) { content() }
}
