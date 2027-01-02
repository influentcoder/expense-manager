package com.influentcoder.expenses.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.influentcoder.expenses.R
import com.influentcoder.expenses.app
import com.influentcoder.expenses.backup.Backups
import com.influentcoder.expenses.backup.Prepared
import com.influentcoder.expenses.data.Book
import com.influentcoder.expenses.data.Money
import com.influentcoder.expenses.data.Rates
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.data.Rule
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.mcp.McpService
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

enum class Tab(val label: String, val icon: Int) {
    Add("Add", R.drawable.ic_add),
    Activity("Activity", R.drawable.ic_list),
    Accounts("Accounts", R.drawable.ic_wallet),
    Settings("Settings", R.drawable.ic_tune),
}

/** Pages that open from Activity. */
enum class Page(val label: String) { Trips("Trips"), Recurring("Recurring payments") }

class MainActivity : ComponentActivity() {
    private val requested = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) requested.value = intent.action?.takeIf { it == ACTION_RECURRING || it == ACTION_BACKUP }
        setContent {
            ExpensesTheme {
                val vm = viewModel { MainViewModel(app.repo, app.backups) }
                requested.value?.let {
                    vm.open(when (it) { ACTION_RECURRING -> Tab.Activity; ACTION_BACKUP -> Tab.Settings; else -> Tab.Add })
                    if (it == ACTION_BACKUP) vm.backup = true
                    if (it == ACTION_RECURRING) vm.page = Page.Recurring
                    requested.value = null
                }
                Main(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.action?.takeIf { it == ACTION_ADD || it == ACTION_RECURRING || it == ACTION_BACKUP }?.let { requested.value = it }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch { Rates.refreshIfStale(app.repo) }
        McpService.startIfEnabled(this)
    }

    companion object {
        const val ACTION_ADD = "com.influentcoder.expenses.ADD"
        const val ACTION_BACKUP = "com.influentcoder.expenses.BACKUP"
        const val ACTION_RECURRING = "com.influentcoder.expenses.RECURRING"
    }
}

class MainViewModel(val repo: Repo, val backups: Backups) : ViewModel() {
    var tab by mutableStateOf(Tab.Add)
        private set
    var draft by mutableStateOf(Entry(lastAccount = repo.prefs.lastAccount))
        private set

    /** Transaction being edited, shown over the current tab. */
    var edited by mutableStateOf<Entry?>(null)
        private set
    val snackbar = SnackbarHostState()

    /** How Activity is shown; kept here so that it survives opening a transaction. */
    var whose by mutableStateOf(Whose.Everyone)
    var byPerson by mutableStateOf(false)

    /** The page open over Activity, and the trip open on it. */
    var page by mutableStateOf<Page?>(null)
    var trip by mutableStateOf<Long?>(null)

    /** The account being looked at, and the date of the balance check that is open. */
    var account by mutableStateOf<Long?>(null)
    var check by mutableStateOf<LocalDate?>(null)

    /** Rule being edited, shown over the current tab. */
    var rule by mutableStateOf<Rule?>(null)

    /** Whether Settings shows the list of rules. */
    var rules by mutableStateOf(false)

    /** Whether Settings shows backups. */
    var backup by mutableStateOf(false)

    /** What the backup screen is doing, the backup it asks to confirm, and where Google's answer is awaited. Here, as they outlive the screen. */
    var working by mutableStateOf<String?>(null)
    var chosen by mutableStateOf<Prepared?>(null)
    var consent: CompletableDeferred<Intent?>? = null

    fun open(t: Tab) {
        edited = null
        rule = null
        rules = false
        backup = false
        page = null
        trip = null
        account = null
        tab = t
    }

    /** After everything was replaced, nothing half-entered may refer to what was there before. */
    fun restored() {
        edited = null
        rule = null
        trip = null
        account = null
        whose = Whose.Everyone
        draft = Entry(lastAccount = repo.prefs.lastAccount)
    }

    fun edit(t: Txn) { edited = Entry(t) }
    fun closeEditor() { edited = null }

    /** Opens the form for money that came back for [expense]. */
    fun recordPaidBack(expense: Txn, outstanding: Long, book: Book) { edited = Entry.paidBack(expense, outstanding, book, expense.accountId) }

    fun save(entry: Entry, book: Book) {
        val draft = try { entry.toDraft(book) } catch (e: IllegalArgumentException) {
            launch { throw e }
            null
        } ?: return
        val inEditor = entry === edited
        val t = draft.txn
        // The form is ready for the next entry at once; the write takes a few milliseconds behind it.
        if (inEditor) edited = null else this.draft = Entry(lastAccount = t.accountId)
        launch({ if (inEditor) edited = entry else this.draft = entry }) {
            val id = repo.save(draft)
            repo.prefs.lastAccount = t.accountId
            if (entry.original != null) repo.suggestRule(entry.original, id)?.let { offerRule(it) }
            else {
                val account = book.account(t.accountId)!!
                val amount = Money.format(t.origAmount ?: t.amount, t.origCurrency ?: account.currency)
                val what = book.account(t.toAccountId)?.let { "to ${it.name}" } ?: book.category(t.categoryId)?.name ?: "uncategorised"
                offerUndo("Saved $amount · $what") { repo.delete(listOf(id)) }
            }
        }
    }

    fun delete(t: Txn) {
        edited = null
        launch {
            val deleted = repo.delete(listOf(t.id))
            offerUndo("Deleted") { repo.restore(deleted) }
        }
    }

    fun launch(onError: () -> Unit = {}, block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (e: IllegalArgumentException) {
            onError()
            snackbar.showSnackbar(e.message ?: "Something went wrong")
        }
    }

    fun tell(message: String) = launch { snackbar.showSnackbar(message) }

    private suspend fun offerRule(r: Rule) {
        snackbar.currentSnackbarData?.dismiss()
        val answer = snackbar.showSnackbar("Saved. Always do this for ${r.text.take(40)}?", if (r.id == 0L) "Add rule" else "Change rule", duration = SnackbarDuration.Long)
        if (answer == SnackbarResult.ActionPerformed) {
            edited = null
            rule = r
        }
    }

    suspend fun offerUndo(message: String, duration: SnackbarDuration = SnackbarDuration.Short, undo: suspend () -> Unit) {
        snackbar.currentSnackbarData?.dismiss()
        if (snackbar.showSnackbar(message, "Undo", duration = duration) == SnackbarResult.ActionPerformed) undo()
    }
}

@Composable
fun Main(vm: MainViewModel) {
    val loaded by vm.repo.book.collectAsStateWithLifecycle()
    val empty = remember { Book(vm.repo.prefs.home.value) }
    val book = loaded ?: empty
    val edited = vm.edited
    val rule = vm.rule

    BackHandler(edited != null || vm.tab != Tab.Add) { if (edited != null) vm.closeEditor() else vm.open(Tab.Add) }

    Scaffold(
        snackbarHost = { SnackbarHost(vm.snackbar) },
        bottomBar = {
            if (edited == null && rule == null) NavigationBar {
                Tab.entries.forEach {
                    NavigationBarItem(
                        selected = vm.tab == it, onClick = { vm.open(it) },
                        icon = { Icon(painterResource(it.icon), null) }, label = { Text(it.label) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (edited != null) EntryScreen(vm, edited, book)
            else if (rule != null) key(rule) { RuleScreen(vm, book, rule) { vm.rule = null } }
            else when (vm.tab) {
                Tab.Add -> EntryScreen(vm, vm.draft, book)
                Tab.Activity -> ActivityScreen(vm, book)
                Tab.Accounts -> AccountsScreen(vm, book)
                Tab.Settings -> SettingsScreen(vm, book)
            }
        }
    }
}
