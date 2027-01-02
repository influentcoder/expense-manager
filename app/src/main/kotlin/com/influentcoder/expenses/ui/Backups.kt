package com.influentcoder.expenses.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.influentcoder.expenses.backup.BackupException
import com.influentcoder.expenses.backup.BackupJob
import com.influentcoder.expenses.backup.Backups
import com.influentcoder.expenses.backup.DriveAccess
import com.influentcoder.expenses.backup.DrivePlace
import com.influentcoder.expenses.backup.Prepared
import com.influentcoder.expenses.backup.Stored
import com.influentcoder.expenses.backup.Where
import com.influentcoder.expenses.data.BackupStatus
import com.influentcoder.expenses.data.Money
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CompletableDeferred

private val clock = DateTimeFormatter.ofPattern("HH:mm")
private fun Instant.label(): String = atZone(ZoneId.systemDefault()).let { "${dayLabel(it.toLocalDate())}, ${clock.format(it)}" }

/** What Settings says about backups. */
@Composable
fun BackupItem(vm: MainViewModel) {
    val status by vm.backups.status.collectAsStateWithLifecycle()
    val on = status.filterValues { it.on }
    Item("Backup", { vm.backup = true }) {
        val error = on.values.firstNotNullOfOrNull { it.error }
        when {
            on.isEmpty() -> Text("Off. Your records are only on this phone", color = MaterialTheme.colorScheme.error)
            error != null -> Text(error, color = MaterialTheme.colorScheme.error)
            else -> Text("Every day to " + on.keys.joinToString(" and ") { if (it == Where.FOLDER) "a folder" else it.label })
        }
    }
}

@Composable
fun BackupScreen(vm: MainViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val status by vm.backups.status.collectAsStateWithLifecycle()
    val pending by vm.backups.pending.collectAsStateWithLifecycle()
    var found by remember { mutableStateOf(emptyMap<Where, Result<List<Stored>>>()) }

    fun work(what: String, block: suspend () -> Unit) {
        if (vm.working != null) return
        vm.working = what
        vm.launch { try { block() } finally { vm.working = null } }
    }

    // The lists follow every backup and every switch.
    LaunchedEffect(status, vm.working == null) {
        if (vm.working != null) return@LaunchedEffect
        Where.entries.filter { it == Where.PHONE || status[it]?.on == true }.let { shown ->
            found = found.filterKeys { it in shown }
            shown.forEach { where -> found = found + (where to try { Result.success(vm.backups.list(where)) } catch (e: IllegalArgumentException) { Result.failure(e) }) }
        }
    }

    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun switchOn(where: Where, name: String) {
        vm.backups.switchOn(where, name)
        if (Build.VERSION.SDK_INT >= 33 && !NotificationManagerCompat.from(context).areNotificationsEnabled()) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) // To tell when backups stop working.
        BackupJob.schedule(context)
        work("Backing up…") { vm.backups.backUp(where); vm.tell("Backed up. From now on this happens every day") }
    }

    val agree = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> vm.consent?.complete(r.data.takeIf { r.resultCode == Activity.RESULT_OK }) }
    fun connectDrive() {
        vm.working = "Connecting…"
        vm.launch {
            val account = try {
                val drive = DriveAccess(context)
                var result = drive.ask()
                if (result.hasResolution()) {
                    val reply = CompletableDeferred<Intent?>().also { vm.consent = it }
                    agree.launch(IntentSenderRequest.Builder(result.pendingIntent!!.intentSender).build())
                    val data = reply.await() ?: throw BackupException("Google Drive was not connected")
                    result = try { Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data) } catch (e: ApiException) { throw DriveAccess.explain(e) }
                }
                if (DriveAccess.SCOPE !in result.grantedScopes) throw BackupException("Google Drive was not connected: the app needs permission for the files it creates")
                DrivePlace(drive::token, drive::forget).account()
            } finally {
                vm.working = null
            }
            switchOn(Where.DRIVE, account)
        }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.launch {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            catch (e: SecurityException) { throw BackupException("This folder can't be used for daily backups. Choose another", e) }
            switchOn(Where.FOLDER, uri.toString())
        }
    }
    val saveCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) work("Saving…") { vm.backups.saveCopy(uri); vm.tell("Copy saved and checked") }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work("Checking the backup…") { vm.chosen = vm.backups.prepare(uri) }
    }

    fun pick(open: () -> Unit) {
        try { open() } catch (_: ActivityNotFoundException) { vm.tell("This phone has no app for choosing files") }
    }

    fun toggle(where: Where, on: Boolean) {
        if (vm.working != null) return
        when {
            !on -> { vm.backups.switchOff(where); BackupJob.schedule(context) }
            where == Where.DRIVE -> connectDrive()
            else -> pick { pickFolder.launch(null) }
        }
    }

    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Backup", onBack) }
        item { vm.working?.let { Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { Text(it); LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp)) } } }
        pending?.let { p -> item { Item("Your AI assistant wants to restore a backup", { vm.chosen = p }) { Text("Made: ${p.staged.manifest.created.label()}. Tap to see what would change") } } }
        item { PlaceItem("Google Drive, every day", status.getValue(Where.DRIVE), "To a folder “${DrivePlace.FOLDER}” in your Drive") { toggle(Where.DRIVE, it) } }
        item { PlaceItem("A folder, every day", status.getValue(Where.FOLDER), "On this phone or an SD card", ::folderName) { toggle(Where.FOLDER, it) } }
        item {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                val on = status.filterValues { it.on }.keys
                if (on.isNotEmpty()) Button({
                    work("Backing up…") {
                        // One place that fails shouldn't keep the other from being tried.
                        val results = on.map { where -> where to runCatching { vm.backups.backUp(where) } }
                        results.firstNotNullOfOrNull { it.second.exceptionOrNull() }?.let { throw it }
                        vm.tell(if (results.all { it.second.getOrNull() is Backups.Outcome.Unchanged }) "Nothing has changed since the last backup" else "Backed up")
                    }
                }, enabled = vm.working == null) { Text("Back up now") }
                OutlinedButton({ pick { saveCopy.launch(vm.backups.copyName()) } }, enabled = vm.working == null) { Text("Save a copy to…") }
            }
        }
        item {
            Text("Backups are kept for a year, and at least the last three. They aren't protected by a password: anyone who can open the file can read it.",
                Modifier.padding(horizontal = 16.dp), color = quiet, style = MaterialTheme.typography.bodySmall)
        }
        item { SectionLabel("Restore", Modifier.padding(start = 16.dp, top = 20.dp)) }
        item { Item("Restore from a file…", { pick { openFile.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed")) } }) { Text("You see what would change first") } }
        Where.entries.forEach { where ->
            val result = found[where] ?: return@forEach
            val list = result.getOrNull()
            if (list?.isEmpty() == true && where == Where.PHONE) return@forEach
            item(key = where.key) { SectionLabel(if (where == Where.PHONE) "Copies made before a restore or upgrade" else where.label, Modifier.padding(start = 16.dp, top = 16.dp)) }
            if (list == null) item { Text(result.exceptionOrNull()?.message.orEmpty(), Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
            else if (list.isEmpty()) item { Text("No backups yet", Modifier.padding(horizontal = 16.dp), color = quiet) }
            else items(list, key = { "${where.key} ${it.id}" }) { b ->
                Item(b.name.created.label(), { work("Checking the backup…") { vm.chosen = vm.backups.prepare(where, b) } }) { Text("${b.name.model} · ${maxOf(1, b.size / 1024)} KB") }
            }
        }
    }
    vm.chosen?.let { p ->
        RestoreDialog(p, {
            vm.chosen = null
            if (p.byAi) vm.backups.propose(null) else p.staged.close()
        }) {
            vm.chosen = null
            work("Restoring…") {
                val before = vm.backups.restore(p)
                vm.restored()
                vm.launch {
                    vm.offerUndo("Backup restored", SnackbarDuration.Long) { vm.backups.restore(vm.backups.prepare(Where.PHONE, before)); vm.restored() }
                }
            }
        }
    }
}

private fun folderName(uri: String): String = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(uri)).substringAfter(':').ifEmpty { "Whole storage" } }.getOrDefault("Folder")

@Composable
private fun PlaceItem(title: String, s: BackupStatus, off: String, name: (String) -> String = { it }, onToggle: (Boolean) -> Unit) = Item(
    title, { onToggle(!s.on) }, trailing = { Switch(s.on, onToggle) },
    detail = {
        Column {
            Text(if (s.on) s.where?.let(name).orEmpty() else off)
            if (s.on && s.lastOk > 0) Text("Up to date: ${Instant.ofEpochMilli(s.lastOk).label()}")
            if (s.on && s.error != null) Text(s.error, color = MaterialTheme.colorScheme.error)
        }
    },
)

@Composable
private fun RestoreDialog(p: Prepared, onDismiss: () -> Unit, onRestore: () -> Unit) {
    val c = p.comparison
    AlertDialog(
        onDismiss, title = { Text("Replace everything with this backup?") },
        confirmButton = { TextButton(onRestore) { Text("Replace my data") } }, dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                Text("Made: ${p.staged.manifest.created.label()}, on ${p.staged.manifest.device}\nTransactions: ${c.then}" + (c.newest?.let { "\nNewest: ${dayLabel(LocalDate.parse(it))}" } ?: ""))
                val effects = listOfNotNull(
                    "${c.lost} you have now aren't in it and would go".takeIf { c.lost > 0 }, "${c.returned} would come back".takeIf { c.returned > 0 }, "${c.changed} would change".takeIf { c.changed > 0 },
                )
                Text(if (effects.isEmpty()) "It has the same transactions as now." else "Of the transactions, " + effects.joinToString(", ") + ".", color = if (c.lost > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                c.balances.forEach { (name, then, now) ->
                    fun money(v: Long?) = v?.let { Money.format(it, c.currencies.getValue(name)) } ?: "none"
                    Text("$name: ${money(now)}" + if (then == now) "" else " → ${money(then)}")
                }
                Text("What you have now is saved on this phone first, so you can undo this.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    )
}
