package com.influentcoder.expenses.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.influentcoder.expenses.R
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Category
import com.influentcoder.expenses.data.Rates
import com.influentcoder.expenses.mcp.McpService

@Composable
fun SettingsScreen(vm: MainViewModel, book: Book) {
    var categories by remember { mutableStateOf(false) }
    var payees by remember { mutableStateOf(false) }
    if (categories) return CategoriesScreen(vm, book) { categories = false }
    var refunds by remember { mutableStateOf(false) }
    var people by remember { mutableStateOf(false) }
    var imports by remember { mutableStateOf(false) }
    if (vm.backup) return BackupScreen(vm) { vm.backup = false }
    if (vm.rules) return RulesScreen(vm, book) { vm.rules = false }
    if (imports) return ImportsScreen(vm, book) { imports = false }
    if (people) return PeopleScreen(vm, book) { people = false }
    if (refunds) return RefundsScreen(vm, book) { refunds = false }
    if (payees) return PayeesScreen(vm, book) { payees = false }

    var choosingHome by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        Heading("General")
        Item("Categories", { categories = true }) { Text("Add, rename or archive") }
        Item("Payees", { payees = true }) { Text("Rename, merge or delete") }
        Item("People and cards", { people = true }) { Text("Who spent what, with supplementary cards") }
        Item("Convert refunds", { refunds = true }) { Text("Turn income into money back, which reduces spending") }
        Item("Rules", { vm.rules = true }) { Text("Clean up and categorise what is imported") }
        Item("Statement imports", { imports = true }) { Text("See or undo what was imported from your bank") }
        Item("Home currency", { choosingHome = true }) { Text("Totals are shown in ${book.home}") }
        Item(
            "Exchange rates",
            { vm.launch { vm.snackbar.showSnackbar(if (Rates.refresh(vm.repo)) "Exchange rates updated" else "Could not reach frankfurter.dev") } },
            detail = { Text(book.ratesDay?.let { "Last updated: ${dayLabel(it)}. Tap to refresh" } ?: "Not downloaded yet. Tap to try now") },
        )
        Heading("Your data")
        BackupItem(vm)
        Heading("AI access")
        AiAccess(vm)
    }
    if (choosingHome) CurrencyPicker(book, { choosingHome = false }) { vm.repo.prefs.setHome(it); choosingHome = false }
}

@Composable
private fun Heading(text: String) = SectionLabel(text, Modifier.padding(start = 16.dp, top = 12.dp))

@Composable
private fun AiAccess(vm: MainViewModel) {
    val context = LocalContext.current
    val prefs = vm.repo.prefs
    val enabled by prefs.mcpEnabled.collectAsStateWithLifecycle()
    val status by McpService.status.collectAsStateWithLifecycle()
    val token by prefs.mcpToken.collectAsStateWithLifecycle()
    // The server works whether or not its notification may be shown.
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { McpService.setEnabled(context, true) }

    fun toggle(on: Boolean) {
        if (on && Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) else McpService.setEnabled(context, on)
    }

    Item(
        "MCP server", { toggle(!enabled) },
        detail = {
            when (val s = status) {
                is McpService.Status.Failed -> Text("Could not start: ${s.reason}", color = MaterialTheme.colorScheme.error)
                McpService.Status.Running -> Text("Running at ${McpService.URL}")
                McpService.Status.Stopped -> Text("Lets an AI assistant on this phone read and edit your expenses")
            }
        },
        trailing = { Switch(enabled, ::toggle) },
    )
    if (!enabled) return
    Item(
        "Copy Claude Code setup command",
        {
            copySecret(context, "claude mcp add --transport http --scope user expenses ${McpService.URL} --header \"Authorization: Bearer $token\"")
            vm.launch { vm.snackbar.showSnackbar("Copied. Run it once in your terminal") }
        },
        detail = { Text("Contains your access token. Run it once in your terminal") },
    )
    Item(
        "Copy access token", { copySecret(context, token); vm.launch { vm.snackbar.showSnackbar("Copied") } },
        detail = { Text("For other MCP clients: send it as a Bearer token") },
    )
    Item(
        "Reset access token", { prefs.regenerateToken(); vm.launch { vm.snackbar.showSnackbar("Old token revoked. Set up your assistant again") } },
        detail = { Text("Cuts off anything using the current one") },
    )
}

private fun copySecret(context: Context, text: String) {
    val clip = ClipData.newPlainText("Expenses", text)
    if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

@Composable
fun TitleBar(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(painterResource(R.drawable.ic_back), "Back") }
        Text(title, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun CategoriesScreen(vm: MainViewModel, book: Book, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    var editing by remember { mutableStateOf<Category?>(null) }
    LazyColumn(Modifier.fillMaxSize()) {
        item { TitleBar("Categories", onBack) }
        listOf("Expenses" to false, "Income" to true).forEach { (title, income) ->
            item { Heading(title) }
            book.topLevel(income).forEach { top ->
                item(key = top.id) { CategoryRow(top, 0, { editing = top }) { editing = Category(parentId = top.id, name = "", emoji = "", income = income) } }
                book.subs(top.id).forEach { sub -> item(key = sub.id) { CategoryRow(sub, 1, { editing = sub }) } }
            }
            item { TextButton({ editing = Category(name = "", emoji = "", income = income) }, Modifier.padding(horizontal = 8.dp)) { Text("Add category") } }
        }
        val archived = book.categories.filter { it.archived }
        if (archived.isNotEmpty()) item { Heading("Archived") }
        archived.forEach { c -> item(key = c.id) { CategoryRow(c, 0, { editing = c }) } }
    }
    editing?.let { CategoryDialog(it, book, { editing = null }) { c -> editing = null; vm.launch { vm.repo.save(c) } } }
}

@Composable
private fun CategoryRow(c: Category, level: Int, onClick: () -> Unit, onAdd: (() -> Unit)? = null) {
    Item(
        "${c.emoji}  ${c.name}", onClick, Modifier.padding(start = (level * 28).dp),
        trailing = onAdd?.let { { IconButton(it) { Icon(painterResource(R.drawable.ic_add), "Add sub-category to ${c.name}") } } },
    )
}

@Composable
private fun CategoryDialog(c: Category, book: Book, onDismiss: () -> Unit, onSave: (Category) -> Unit) {
    var name by remember { mutableStateOf(c.name) }
    var emoji by remember { mutableStateOf(c.emoji) }
    val parent = book.category(c.parentId)
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.imePadding(),
        title = { Text(if (c.id != 0L) "Edit category" else if (parent != null) "New in ${parent.name}" else "New category") },
        confirmButton = { TextButton({ onSave(c.copy(name = name, emoji = emoji)) }, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { if (c.id != 0L) TextButton({ onSave(c.copy(archived = !c.archived)) }) { Text(if (c.archived) "Restore" else "Archive") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true, keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences))
                OutlinedTextField(emoji, { emoji = it }, Modifier.fillMaxWidth(), label = { Text("Emoji") }, singleLine = true)
            }
        },
    )
}
