package com.influentcoder.expenses.backup

import android.content.Context
import android.database.SQLException
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.room3.executeSQL
import androidx.room3.withWriteTransaction
import com.influentcoder.expenses.BuildConfig
import com.influentcoder.expenses.data.BackupStatus
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Repo
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class Where(val key: String, val label: String) { DRIVE("drive", "Google Drive"), FOLDER("folder", "Folder"), PHONE("phone", "This phone") }

/** [print] tells two ledgers apart; exchange rates don't count, as they change daily by themselves. */
class Snapshot(val bytes: ByteArray, val print: String, val transactions: Int)

/** What restoring [staged] would do to the transactions there are now. */
class Comparison(val now: Int, val then: Int, val newest: String?, val lost: Int, val returned: Int, val changed: Int, val balances: List<Triple<String, Long?, Long?>>, val currencies: Map<String, String>)

/** A backup that was checked and only waits for the user's yes. */
class Prepared(val staged: Staged, val comparison: Comparison, val byAi: Boolean)

/** Makes, keeps and restores backups. Nothing here removes anything but this phone's own expired ones. */
class Backups(
    private val context: Context, private val db: ExpenseDb, private val repo: Repo,
    private val now: () -> Instant = Instant::now,
    private val drive: () -> Place = { DriveAccess(context).let { DrivePlace(it::token, it::forget) } },
) {
    private val working = Mutex()
    private val own = OwnPlace(File(context.filesDir, OWN))
    val model: String = Build.MODEL ?: "Phone"

    /** The same after reinstalling the app, so that it goes on looking after its backups, and different on another phone. */
    private val device by lazy { sha256((Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown").encodeToByteArray()).take(8) }

    private val _status = MutableStateFlow(read())
    val status: StateFlow<Map<Where, BackupStatus>> = _status
    private fun read() = listOf(Where.DRIVE, Where.FOLDER).associateWith { repo.prefs.backups(it.key) }
    private fun update(where: Where, change: (BackupStatus) -> BackupStatus) {
        repo.prefs.setBackups(where.key, change(repo.prefs.backups(where.key)))
        _status.value = read()
    }

    private val _pending = MutableStateFlow<Prepared?>(null)
    val pending: StateFlow<Prepared?> = _pending

    /** [where] is the account or the folder. */
    fun switchOn(place: Where, where: String) = update(place) { it.copy(on = true, since = now().toEpochMilli(), error = null, where = where) }
    fun switchOff(place: Where) = update(place) { it.copy(on = false, error = null) }

    private fun place(where: Where): Place = when (where) {
        Where.PHONE -> own
        Where.DRIVE -> drive()
        Where.FOLDER -> FolderPlace(context, Uri.parse(repo.prefs.backups(where.key).where ?: throw BackupException("No backup folder is set. Choose one under Settings > Backup")))
    }

    /** A checked copy of everything as it is now. Writes wait for the moment it takes to copy the file. */
    suspend fun snapshot(): Snapshot = withContext(Dispatchers.IO) {
        val dir = workDir()
        try {
            val balances = repo.exclusively { copyLedger(dir) }
            pack(dir, balances)
        } catch (e: IOException) {
            throw BackupException("Could not make a backup: ${e.message}", e)
        } catch (e: SQLException) { // Such as a full disk.
            throw BackupException("Could not make a backup: ${e.message}", e)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** To be called while nothing else can write. Returns the balances that belong to the copy. */
    private suspend fun copyLedger(to: File): List<Balance> {
        repo.currentBook() // Creates the ledger, should this be the first thing the app does.
        db.withWriteTransaction { copyDatabase(context.getDatabasePath(ExpenseDb.NAME), to) }
        return db.dao().accounts().first().map { Balance(it.account.name, it.account.currency, it.balance) }
    }

    private fun workDir() = File(context.cacheDir, "backup-${UUID.randomUUID()}").apply { mkdirs() }

    private fun pack(dir: File, balances: List<Balance>): Snapshot {
        val file = File(dir, ExpenseDb.NAME)
        val settings = repo.prefs.export()
        lateinit var rows: Map<String, Int>
        lateinit var print: String
        var version = 0
        openPlain(file).use { plain ->
            // Everything into the one file that goes into the backup.
            plain.texts("PRAGMA wal_checkpoint(TRUNCATE)")
            plain.texts("PRAGMA journal_mode = DELETE")
            rows = Staged.rowCounts(plain)
            version = plain.version
            val content = StringBuilder(settings.toString())
            plain.tableNames().filter { it != "rate" }.map(plain::table).forEach { t -> content.append('\n').append(t.name).append(t.columns); t.rows.forEach { content.append('\n').append(it) } }
            print = sha256(content.toString().encodeToByteArray()).take(8)
        }
        val manifest = Manifest(BackupFile.FORMAT, BuildConfig.VERSION_NAME, version, now(), model, rows, balances)
        val bytes = BackupFile(manifest, file.readBytes(), settings).toBytes()
        // Read it back the way a restore would.
        val check = File(dir, "check.db")
        BackupFile.read(bytes).let { check.writeBytes(it.database); Staged.check(check, it.manifest) }
        return Snapshot(bytes, print, rows["txn"] ?: 0)
    }

    /** Names count in seconds, so two that come right after each other get different ones: the order has to be clear. */
    private fun name(print: String, others: List<Stored>): BackupName {
        val taken = others.mapTo(HashSet()) { it.name.created }
        var time = Instant.ofEpochSecond(now().epochSecond)
        while (time in taken) time += Duration.ofSeconds(1)
        return BackupName(time, BackupName.model(model), device, print)
    }
    private fun List<Stored>.mine() = filter { it.name.device == device }.sortedByDescending { it.name.created }

    sealed interface Outcome {
        /** [shrunkFrom] is how many transactions the last one had, if this one has far fewer. */
        class Saved(val name: BackupName, val transactions: Int, val shrunkFrom: Int?) : Outcome
        class Unchanged(val since: Instant) : Outcome
    }

    /** Saves a backup to [where], unless the latest one there holds the same, and then drops expired ones. */
    suspend fun backUp(where: Where): Outcome = working.withLock {
        try {
            val place = place(where)
            val snapshot = snapshot()
            val mine = place.list().mine()
            val latest = mine.firstOrNull()
            val outcome = if (latest?.name?.print == snapshot.print) Outcome.Unchanged(latest.name.created) else {
                val name = name(snapshot.print, mine)
                place.save(name, snapshot.bytes)
                val before = repo.prefs.backups(where.key).transactions
                val shrunk = before >= 10 && snapshot.transactions < before * 4 / 5
                // After a loss, older backups matter more than tidiness.
                if (!shrunk) expired(place.list().mine(), now()).forEach { place.remove(it) }
                Outcome.Saved(name, snapshot.transactions, before.takeIf { shrunk })
            }
            update(where) { it.copy(lastOk = now().toEpochMilli(), error = null, transactions = snapshot.transactions) }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val told = e as? IllegalArgumentException ?: BackupException("The backup failed: ${e.message ?: e.javaClass.simpleName}", e)
            update(where) { it.copy(error = told.message) }
            throw told
        }
    }

    /** Writes a backup to a file the user picked. */
    suspend fun saveCopy(to: Uri): Unit = withContext(Dispatchers.IO) {
        val snapshot = snapshot()
        try { FolderPlace.writeAndCheck(context.contentResolver, to, snapshot.bytes) } catch (e: Exception) {
            throw if (e is IOException || e is SecurityException) BackupException("Could not save the copy: ${e.message}", e) else e
        }
    }
    fun copyName(): String = "expenses-${LocalDate.ofInstant(now(), ZoneId.systemDefault())}.zip"

    /** Newest first. */
    suspend fun list(where: Where): List<Stored> = place(where).list().sortedByDescending { it.name.created }

    suspend fun find(ref: String): Pair<Where, Stored> {
        val where = Where.entries.find { ref.startsWith("${it.key}/") } ?: throw BackupException("No backup \"$ref\"; take `backup` from list_backups")
        val name = BackupName.parse(ref.substringAfter('/'))
        return where to (list(where).find { it.name == name } ?: throw BackupException("No backup \"$ref\"; take `backup` from list_backups"))
    }

    suspend fun prepare(where: Where, stored: Stored, byAi: Boolean = false): Prepared = prepare(place(where).read(stored), byAi)
    suspend fun prepare(from: Uri): Prepared = prepare(
        withContext(Dispatchers.IO) { try { context.contentResolver.openInputStream(from)!!.use { it.readBytes() } } catch (e: Exception) { throw BackupException("Could not read this file", e) } }, false,
    )

    /** Checks a backup in a copy of its own and works out what restoring it would change. Nothing is changed yet. */
    suspend fun prepare(bytes: ByteArray, byAi: Boolean = false): Prepared = withContext(Dispatchers.IO) {
        val staged = Staged.open(context, BackupFile.read(bytes))
        try { Prepared(staged, compare(staged), byAi) } catch (e: Exception) { staged.close(); throw e }
    }

    private suspend fun compare(staged: Staged): Comparison {
        repo.currentBook() // As above.
        val current = openPlain(context.getDatabasePath(ExpenseDb.NAME), android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { it.table("txn") }
        val backup = staged.tables.first { it.name == "txn" }
        fun Table.byId() = columns.indexOf("id").let { i -> rows.associateBy { it[i] } }
        val a = current.byId()
        val b = backup.byId()
        val accountsNow = db.dao().accounts().first().associate { it.account.name to it }
        val accountsThen = staged.balances.associateBy { it.account.name }
        return Comparison(
            a.size, b.size, backup.columns.indexOf("date").let { i -> backup.rows.maxOfOrNull { it[i] as String } },
            lost = a.keys.count { it !in b }, returned = b.keys.count { it !in a }, changed = a.count { (id, row) -> id in b && b[id] != row },
            balances = (accountsThen.keys + accountsNow.keys).map { Triple(it, accountsThen[it]?.balance, accountsNow[it]?.balance) },
            currencies = (accountsNow + accountsThen).mapValues { it.value.account.currency },
        )
    }

    /** Puts [p] in front of the user, or takes it away again. */
    fun propose(p: Prepared?) {
        val old = _pending.value
        _pending.value = p
        if (old !== p) old?.staged?.close()
    }

    /**
     * Replaces everything with a prepared backup, in one transaction: if anything fails, or the phone dies halfway, all stays
     * as it was. Returns the copy that was made of what there was before.
     */
    suspend fun restore(p: Prepared): Stored = working.withLock {
        val before = withContext(Dispatchers.IO) {
            val dir = workDir()
            try {
                repo.exclusively {
                    val before = keep(pack(dir, copyLedger(dir)))
                    db.withWriteTransaction {
                        executeSQL("PRAGMA defer_foreign_keys = ON") // Until the end, when everything is there.
                        p.staged.tables.forEach { executeSQL("DELETE FROM `${it.name}`") }
                        p.staged.tables.forEach { t ->
                            if (t.rows.isNotEmpty()) usePrepared("INSERT INTO `${t.name}` (${t.columns.joinToString { "`$it`" }}) VALUES (${t.columns.joinToString { "?" }})") { insert ->
                                t.rows.forEach { row ->
                                    row.forEachIndexed { i, v -> when (v) { null -> insert.bindNull(i + 1); is Long -> insert.bindLong(i + 1, v); is Double -> insert.bindDouble(i + 1, v); else -> insert.bindText(i + 1, v as String) } }
                                    insert.step()
                                    insert.reset()
                                }
                            }
                        }
                    }
                    repo.prefs.restore(p.staged.settings)
                    before
                }
            } catch (e: IOException) {
                throw BackupException("Your data could not be copied first, so nothing was changed: ${e.message}", e)
            } catch (e: SQLException) {
                throw BackupException("The backup could not be restored, and nothing was changed: ${e.message}", e)
            } finally {
                dir.deleteRecursively()
            }
        }
        propose(null)
        p.staged.close()
        before
    }

    private suspend fun keep(s: Snapshot): Stored {
        val name = name(s.print, own.list())
        own.save(name, s.bytes)
        val all = own.list().sortedByDescending { it.name.created }
        all.drop(KEPT_ON_PHONE).forEach { own.remove(it) }
        return all.first { it.name == name }
    }

    /** What is due today, to every place that is switched on. Returns whether a place could not be reached for now. */
    suspend fun runDue(alert: (Where, String) -> Unit): Boolean {
        var offline = false
        val zone = ZoneId.systemDefault()
        status.value.filterValues { it.on }.keys.forEach { where ->
            val last = Instant.ofEpochMilli(repo.prefs.backups(where.key).lastOk)
            if (last <= now() && last.atZone(zone).toLocalDate() == now().atZone(zone).toLocalDate()) return@forEach
            try {
                val saved = backUp(where) as? Outcome.Saved
                saved?.shrunkFrom?.let { alert(where, "Today's backup has ${saved.transactions} transactions, the one before had $it. If that is wrong, restore an older one") }
            } catch (_: OfflineException) {
                offline = true
            } catch (_: IllegalArgumentException) { // Shown with the place, and below once it lasts.
            }
            val s = repo.prefs.backups(where.key)
            val good = Instant.ofEpochMilli(maxOf(s.lastOk, s.since))
            if (s.error != null && Duration.between(good, now()) > STALE) alert(where, "No backup for ${Duration.between(good, now()).toDays()} days. ${s.error}")
        }
        return offline
    }

    /** Turns what [keepBeforeUpgrade] put aside into a backup like any other, and clears what was left behind when the app was stopped halfway. */
    suspend fun tidyUp(): Unit = working.withLock {
        withContext(Dispatchers.IO) {
            context.cacheDir.listFiles { f -> (f.name.startsWith("restore-") || f.name.startsWith("backup-")) && f.lastModified() < now().toEpochMilli() - Duration.ofDays(1).toMillis() }.orEmpty().forEach { it.deleteRecursively() }
            val dir = upgradeDir(context)
            val file = File(dir, ExpenseDb.NAME)
            if (!file.exists()) return@withContext
            val work = workDir()
            try {
                copyDatabase(file, work)
                val old = openPlain(File(work, ExpenseDb.NAME)).use { it.version in 1 until ExpenseDb.VERSION }
                if (old) keep(pack(work, emptyList()))
                dir.listFiles().orEmpty().forEach { it.delete() } // The empty folder says that this version was seen to.
            } finally {
                work.deleteRecursively()
            }
        }
    }

    companion object {
        /** Kept out of Android's own backup, see res/xml. */
        private const val OWN = "backups"
        private const val KEPT_ON_PHONE = 5
        private const val KEPT_ALWAYS = 3
        private val KEPT_FOR: Duration = Duration.ofDays(365)
        private val STALE: Duration = Duration.ofDays(3)

        /** Of [mine], newest first, those older than a year, except that the newest few always stay. */
        fun expired(mine: List<Stored>, now: Instant): List<Stored> = mine.drop(KEPT_ALWAYS).filter { it.name.created < now - KEPT_FOR }

        /** With its write-ahead log, which may hold the latest changes. Nothing may write meanwhile. */
        private fun copyDatabase(file: File, to: File) = listOf("", "-wal").map { File(file.path + it) }.filter { it.exists() }.forEach { it.copyTo(File(to, it.name), overwrite = true) }

        private fun upgradeDir(context: Context) = File(context.filesDir, "$OWN/upgrade-${ExpenseDb.VERSION}")

        /**
         * Puts the database aside before a new version of the app changes its tables. Only copies a file, and only the first
         * time a version runs, because this comes before the first screen.
         */
        fun keepBeforeUpgrade(context: Context) {
            val file = context.getDatabasePath(ExpenseDb.NAME)
            val dir = upgradeDir(context)
            if (!file.exists() || dir.exists()) return
            val version = runCatching { file.inputStream().use { s -> ByteArray(64).also { s.read(it) } }.let { java.nio.ByteBuffer.wrap(it).getInt(60) } }.getOrDefault(0)
            // The file may be behind its log, so an older version here is only a maybe; tidyUp looks properly.
            if (version >= ExpenseDb.VERSION) return
            val part = File(dir.path + ".part")
            try {
                part.deleteRecursively()
                part.mkdirs()
                copyDatabase(file, part)
                part.renameTo(dir)
            } catch (_: IOException) { // Without room for a copy, the app should still open.
                part.deleteRecursively()
            }
        }
    }
}
