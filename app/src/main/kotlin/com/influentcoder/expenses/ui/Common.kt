package com.influentcoder.expenses.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Sum
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Currency

private val sameYear = DateTimeFormatter.ofPattern("EEE d MMM")
private val otherYear = DateTimeFormatter.ofPattern("d MMM yyyy")

fun dayLabel(d: LocalDate): String {
    val today = LocalDate.now()
    return when {
        d == today -> "Today"
        d == today.minusDays(1) -> "Yesterday"
        d.year == today.year -> d.format(sameYear)
        else -> d.format(otherYear)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DayPicker(day: LocalDate, onDismiss: () -> Unit, onPick: (LocalDate) -> Unit) {
    val state = rememberDatePickerState(day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton({ onPick(state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() } ?: day) }) { Text("OK") } },
    ) { DatePicker(state) }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** A tappable list row. */
@Composable
fun Item(
    title: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null, detail: @Composable (() -> Unit)? = null,
) = ListItem(
    modifier.clickable(onClick = onClick), supportingContent = detail, trailingContent = trailing,
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
) { Text(title) }

@Composable
fun MissingRates(sum: Sum) {
    if (sum.unconverted > 0) Text(
        "${sum.unconverted} left out: no exchange rate yet", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CurrencyPicker(book: Book, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var search by remember { mutableStateOf("") }
    val all = remember(book) {
        val mine = (listOf(book.home) + book.activeAccounts.map { it.currency }).distinct()
        (mine + (listOf("EUR", "USD", "GBP", "CHF", "JPY") - mine.toSet()) + (Money.ALL - mine.toSet())).distinct()
            .map { it to Currency.getInstance(it).displayName }
    }
    ModalBottomSheet(onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(Modifier.fillMaxHeight(0.8f).padding(horizontal = 16.dp)) {
            OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Search currencies") }, singleLine = true)
            LazyColumn {
                items(all.filter { (code, name) -> code.contains(search.trim(), true) || name.contains(search.trim(), true) }, key = { it.first }) { (code, name) ->
                    Item(name, { onPick(code) }, trailing = { Text(code) })
                }
            }
        }
    }
}
