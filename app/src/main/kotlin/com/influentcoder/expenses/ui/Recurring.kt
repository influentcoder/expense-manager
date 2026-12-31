package com.influentcoder.expenses.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Recurring
import com.influentcoder.expenses.data.Sum
import java.time.LocalDate

/** "Netflix went from €11.99 to €13.99" */
fun Recurring.news(): String? = change?.let { "$name went ${if (it.to > it.from) "up" else "down"} from ${Money.format(it.from, currency)} to ${Money.format(it.to, currency)}" }

/** New prices that weren't acknowledged yet, for the top of a screen. */
@Composable
fun PriceNews(vm: MainViewModel, onClick: () -> Unit) {
    val news by remember { vm.repo.newPrices() }.collectAsStateWithLifecycle(emptyList())
    Column {
        news.forEach { r ->
            Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 20.dp, end = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text(r.news().orEmpty(), Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                TextButton({ r.changeKey?.let { vm.repo.prefs.seenPrices.set(it) } }) { Text("OK") }
            }
        }
    }
}

@Composable
fun RecurringScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val all by remember { vm.repo.recurring() }.collectAsStateWithLifecycle(null)
    var open by remember { mutableStateOf<Recurring?>(null) }
    val today = LocalDate.now()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Recurring payments", onBack) }
        val list = all ?: return@LazyColumn
        if (list.isEmpty()) item {
            Text("Subscriptions show up here after three charges at even intervals, or two for yearly ones.", Modifier.padding(horizontal = 16.dp), color = quiet)
        } else item {
            val total = Sum.of(list) { book.convert(it.cadence.perMonth(it.latest), it.currency, book.home, today) }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("${Money.format(total.total, book.home)} a month", style = MaterialTheme.typography.headlineMedium)
                MissingRates(total)
            }
        }
        item { Notifications() }
        item { PriceNews(vm) {} }
        items(list, key = { it.key + it.last.id }) { r ->
            Item(
                r.name, { open = r },
                detail = { Text("${r.cadence.label.replaceFirstChar(Char::uppercase)} · next ${dayLabel(r.next)}" + if (r.price == null) " · varies" else "") },
                trailing = { Text(Money.format(r.latest, r.currency), style = MaterialTheme.typography.bodyLarge) },
            )
        }
    }
    open?.let { r ->
        AlertDialog(
            { open = null }, title = { Text(r.name) }, confirmButton = { TextButton({ open = null }) { Text("Close") } },
            dismissButton = {
                TextButton({
                    open = null
                    vm.repo.prefs.notRecurring.set(r.key)
                    vm.launch { vm.offerUndo("${r.name} hidden") { vm.repo.prefs.notRecurring.set(r.key, false) } }
                }) { Text("Not recurring") }
            },
            text = {
                LazyColumn {
                    r.news()?.let { item { Text("$it.", Modifier.padding(bottom = 8.dp)) } }
                    items(r.charges.asReversed(), key = { it.id }) { t ->
                        Row(Modifier.fillMaxWidth().clickable { open = null; vm.edit(t) }.padding(vertical = 10.dp), Arrangement.SpaceBetween) {
                            Text(dayLabel(t.date))
                            Text(Money.format(t.paid, r.currency))
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun Notifications() {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    if (!allowed && Build.VERSION.SDK_INT >= 33) Item("Notify me of new prices", { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Tap to allow notifications") }
}
