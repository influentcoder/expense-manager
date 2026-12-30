package com.influentcoder.expenses.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.R
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Sum
import com.influentcoder.expenses.data.Txn
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.map

private val monthFormat = DateTimeFormatter.ofPattern("MMMM yyyy")

/** One bar of the breakdown; a null [id] stands for uncategorised. */
private class Slice(val id: Long?, val emoji: String, val name: String, val sum: Sum)

@Composable
fun ActivityScreen(vm: MainViewModel, book: Book) {
    var month by remember { mutableStateOf(YearMonth.now()) }
    var filter by remember(month) { mutableStateOf<Slice?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val loaded by remember(month) { vm.repo.between(month.atDay(1), month.atEndOfMonth()) }.collectAsStateWithLifecycle(null)
    val confirmed by remember(month) { vm.repo.onStatement(month.atDay(1), month.atEndOfMonth()).map { it.toSet() } }.collectAsStateWithLifecycle(emptySet())
    val txns = loaded ?: return Column { MonthHeader(month) { month = it } }

    val spent = remember(txns, book) { Sum.of(txns.filter { it.kind == Kind.EXPENSE }, book::homeAmount) }
    val income = remember(txns, book) { Sum.of(txns.filter { it.kind == Kind.INCOME }, book::homeAmount) }
    val slices = remember(txns, book) {
        txns.filter { it.kind == Kind.EXPENSE }.groupBy { book.topOf(it.categoryId) }
            .map { (c, v) -> Slice(c?.id, c?.emoji ?: "❔", c?.name ?: "Uncategorised", Sum.of(v, book::homeAmount)) }
            .sortedByDescending { it.sum.total }
    }
    val days = remember(txns, book, filter) {
        val f = filter
        txns.filter { f == null || (it.kind == Kind.EXPENSE && book.topOf(it.categoryId)?.id == f.id) }.groupBy { it.date }.toList()
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "month") { MonthHeader(month) { month = it } }
        item(key = "totals") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.SpaceBetween, Alignment.Bottom) {
                Column {
                    Text("Spent", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                    Text(Money.format(spent.total, book.home), style = MaterialTheme.typography.headlineMedium)
                    MissingRates(Sum(0, spent.unconverted + income.unconverted))
                }
                if (income.total > 0) Column(horizontalAlignment = Alignment.End) {
                    Text("Income", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                    Text(Money.format(income.total, book.home), style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        items(if (expanded) slices else slices.take(4), key = { "slice ${it.id}" }, contentType = { "slice" }) { s ->
            SliceRow(s, spent.total, book.home, dimmed = filter != null && filter?.id != s.id) { filter = if (filter?.id == s.id && filter != null) null else s }
        }
        if (slices.size > 4) item(key = "more") {
            TextButton({ expanded = !expanded }, Modifier.padding(horizontal = 8.dp)) { Text(if (expanded) "Show fewer" else "Show ${slices.size - 4} more") }
        }
        if (txns.isEmpty()) item(key = "empty") {
            Text("Nothing recorded this month.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        days.forEach { (day, list) ->
            item(key = day.toString(), contentType = "day") { SectionLabel(dayLabel(day), Modifier.padding(start = 20.dp, top = 12.dp)) }
            items(list, key = { it.id }, contentType = { "txn" }) { t -> TxnRow(t, book, t.id in confirmed) { vm.edit(t) } }
        }
    }
}

@Composable
private fun MonthHeader(month: YearMonth, onChange: (YearMonth) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        IconButton({ onChange(month.minusMonths(1)) }) { Icon(painterResource(R.drawable.ic_left), "Previous month") }
        Text(month.format(monthFormat), Modifier.clip(RoundedCornerShape(12.dp)).clickable { onChange(YearMonth.now()) }.padding(12.dp), style = MaterialTheme.typography.titleMedium)
        IconButton({ onChange(month.plusMonths(1)) }) { Icon(painterResource(R.drawable.ic_right), "Next month") }
    }
}

@Composable
private fun SliceRow(s: Slice, total: Long, currency: String, dimmed: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val text = if (dimmed) colors.outline else colors.onSurface
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(s.emoji, Modifier.width(36.dp), fontSize = 20.sp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text(s.name, color = text, style = MaterialTheme.typography.bodyMedium)
                Text(Money.format(s.sum.total, currency), color = text, style = MaterialTheme.typography.bodyMedium)
            }
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(colors.surfaceContainerHigh)) {
                val share = if (total > 0) (s.sum.total.toFloat() / total).coerceIn(0f, 1f) else 0f
                Box(Modifier.fillMaxWidth(share).height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (dimmed) colors.outlineVariant else colors.primary))
            }
        }
    }
}

@Composable
private fun TxnRow(t: Txn, book: Book, confirmed: Boolean, onClick: () -> Unit) {
    val account = book.account(t.accountId) ?: return
    val category = book.category(t.categoryId)
    val to = book.account(t.toAccountId)
    val colors = MaterialTheme.colorScheme
    val payee = book.payee(t.payeeId)?.name
    val title = payee ?: t.note.ifEmpty { to?.let { "To ${it.name}" } ?: category?.name ?: "Uncategorised" }
    val detail = listOfNotNull(
        category?.name?.takeIf { it != title },
        t.note.takeIf { payee != null && it.isNotEmpty() },
        if (to != null) "${account.name} → ${to.name}" else account.name,
        if (confirmed) "✓ bank" else "added by AI".takeIf { t.viaAi },
    ).joinToString(" · ")
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(category?.emoji ?: if (to != null) "🔁" else "❔", Modifier.width(36.dp), fontSize = 20.sp)
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.End) {
            val sign = if (t.kind == Kind.INCOME) "+" else ""
            Text(sign + Money.format(t.amount, account.currency), style = MaterialTheme.typography.bodyLarge, color = if (t.kind == Kind.INCOME) colors.primary else colors.onSurface)
            t.origAmount?.let { Text(Money.format(it, t.origCurrency!!), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
        }
    }
}
