package com.influentcoder.expenses

import android.content.Context
import android.content.pm.ProviderInfo
import android.database.sqlite.SQLiteDatabase
import com.influentcoder.expenses.backup.BackupException
import com.influentcoder.expenses.backup.BackupFile
import com.influentcoder.expenses.backup.BackupName
import com.influentcoder.expenses.backup.Backups
import com.influentcoder.expenses.backup.DriveAccess
import com.influentcoder.expenses.backup.DrivePlace
import com.influentcoder.expenses.backup.FolderPlace
import com.influentcoder.expenses.backup.Manifest
import com.influentcoder.expenses.backup.OfflineException
import com.influentcoder.expenses.backup.Place
import com.influentcoder.expenses.backup.Stored
import com.influentcoder.expenses.backup.Where
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Setting
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** That nothing is lost: what goes into a backup, what comes out of one, and what happens when something goes wrong. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class BackupTest {
    private val context = RuntimeEnvironment.getApplication() as Context
    private val drive = FakeDrive()
    private lateinit var mcp: McpFixture
    private val backups get() = mcp.backups

    @Before fun start() { mcp = McpFixture(context, drive = { DrivePlace({ drive.token }, { drive.token = "fresh" }, drive.url) }) }
    @After fun stop() { mcp.close(); drive.close() }

    private fun JsonObject.s(key: String) = get(key)?.jsonPrimitive?.content
    private fun add(amount: String) = mcp.ok("add_transactions", """{"transactions":[{"amount":"$amount","date":"2026-05-01","account":"Bank"}]}""")
    private fun snapshot() = runBlocking { backups.snapshot().bytes }
    private fun restore(bytes: ByteArray) = runBlocking { backups.restore(backups.prepare(bytes)) }
    private fun refused(bytes: ByteArray) = assertThrows(BackupException::class.java) { runBlocking { backups.prepare(bytes) } }.message!!

    // What is in a backup

    @Test fun `everything comes back, over whatever there is`() {
        mcp.fillEverything()
        val all = mcp.everything()
        val settings = mcp.prefs.export()
        val overview = mcp.ok("get_overview")
        val bytes = snapshot()

        runBlocking { mcp.repo.delete(mcp.everything().getValue("txn").map { it["id"]!!.toLong() }) }
        mcp.ok("delete_trip", """{"trip":"Kyoto"}""")
        mcp.ok("save_account", """{"name":"Later","currency":"USD","opening_balance":"7"}""")
        add("3")
        mcp.prefs.setHome("USD")
        mcp.prefs.notRecurring.set("other")
        mcp.prefs.seenPrices.set("p1 EUR MONTHLY", false)
        mcp.prefs.lastAccount = 1
        val changed = mcp.everything()
        val token = mcp.prefs.mcpToken.value

        val before = restore(bytes)
        assertEquals(all, mcp.everything())
        assertEquals(settings, mcp.prefs.export())
        assertEquals("the screens see it too", "EUR" to setOf("p1 EUR MONTHLY"), mcp.prefs.home.value to mcp.prefs.seenPrices.values.value)
        assertEquals(overview, mcp.ok("get_overview"))
        assertEquals("the AI keeps its access", token, mcp.prefs.mcpToken.value)

        // And it can be undone.
        runBlocking { backups.restore(backups.prepare(Where.PHONE, before)) }
        assertEquals(changed, mcp.everything())
        assertEquals("USD", mcp.prefs.home.value)
        add("1") // The ledger works as ever.
    }

    @Test fun `a restored ledger counts as the same one`() = runBlocking {
        // Without any setting saved yet, and with all of them.
        repeat(2) {
            val s = backups.snapshot()
            backups.restore(backups.prepare(s.bytes))
            assertEquals(s.print, backups.snapshot().print)
            if (it == 0) mcp.fillEverything()
        }
    }

    @Test fun `restoring can be the first thing a new phone does`() {
        mcp.fillEverything()
        val all = mcp.everything()
        val bytes = snapshot()
        mcp.close()
        context.deleteDatabase(ExpenseDb.NAME)
        mcp = McpFixture(context)
        restore(bytes)
        assertEquals(all, mcp.everything())
    }

    @Test fun `the sample fills every table and column, so that the test above misses nothing`() {
        mcp.fillEverything()
        val all = mcp.everything()
        assertEquals("add these to fillEverything", emptyList<String>(), all.filter { it.value.isEmpty() }.keys.toList())
        val empty = all.flatMap { (table, rows) -> rows[0].keys.filter { c -> rows.all { it[c] == null } }.map { "$table.$it" } }
        assertEquals("add these to fillEverything", emptyList<String>(), empty)
        assertEquals("and these", Setting.entries.filter { it.inBackup }.map { it.key }.toSet(), mcp.prefs.export().keys)
    }

    @Test fun `every setting says whether backups hold it`() {
        mcp.fillEverything()
        val used = context.getSharedPreferences("settings", Context.MODE_PRIVATE).all.keys
        assertEquals("declare these in Setting", emptySet<String>(), used - Setting.entries.map { it.key }.toSet())
        val others = File("src/main/kotlin").walk().filter { it.isFile && it.name != "Prefs.kt" && listOf("getSharedPreferences", "DataStore", "openFileOutput", "databaseBuilder").any(it.readText()::contains) }.map { it.name }.toList()
        assertEquals("anything else that is stored needs a place in the backup, or a reason not to have one", listOf("Db.kt"), others)
    }

    // Backups of earlier versions

    /** The rows are those of the sample when the version was current, the balances are in its manifest. */
    @Test fun `stored backups of every version can be restored`() {
        val folder = File("src/test/resources/backups")
        val current = File(folder, "db${ExpenseDb.VERSION}-format${BackupFile.FORMAT}.zip")
        if (System.getProperty("recordBackup") != null && !current.exists()) { mcp.fillEverything(); current.writeBytes(snapshot()) }
        assertTrue("The database or the backup format has a new version. Extend fillEverything, then run with -PrecordBackup and commit $current. Never replace an older one", current.exists())
        val versions = folder.listFiles()!!.filter { it.extension == "zip" }.map { f ->
            val bytes = f.readBytes()
            val manifest = BackupFile.read(bytes).manifest
            restore(bytes)
            val all = mcp.everything()
            assertEquals(f.name, manifest.rows, all.mapValues { it.value.size }.filterKeys { it in manifest.rows })
            val balances = mcp.ok("query", """{"sql":"SELECT name FROM account ORDER BY id"}""").getValue("rows").jsonArray.map { it.jsonArray[0].jsonPrimitive.content }
            assertEquals(manifest.balances.map { it.account }.sorted(), balances.sorted())
            runBlocking { mcp.repo.currentBook() }.balances.forEach { b -> assertEquals("${f.name} ${b.account.name}", manifest.balances.first { it.account == b.account.name }.balance, b.balance) }
            manifest.database
        }
        assertEquals((9..ExpenseDb.VERSION).toList(), versions.distinct().sorted())
    }

    @Test fun `databases from before there were backups are brought up to date`() {
        runBlocking { mcp.repo.fixture() }
        (1..8).forEach { v ->
            val file = File(context.cacheDir, "old$v.db").apply { delete() }
            createDatabase(file, v, "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000)", "INSERT INTO txn(id, kind, date, accountId, amount, note, createdAt) VALUES (7, 'EXPENSE', '2026-12-28', 1, 1250, 'Old $v', 5)")
            val rows = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db -> db.everything().mapValues { it.value.size } }
            restore(BackupFile(Manifest(1, "0.1.$v", v, Instant.EPOCH, "Old", rows, emptyList()), file.readBytes(), buildJsonObject { }).toBytes())
            assertEquals(listOf(1250L to "Old $v"), runBlocking { mcp.repo.txns(listOf(7)) }.map { it.amount to it.note })
            assertEquals(8_750L, runBlocking { mcp.repo.currentBook() }.balances.single().balance)
        }
    }

    @Test fun `the database is put aside before an upgrade`() {
        runBlocking { mcp.repo.currentBook() } // Open by now, or it would still be at work on the file below.
        mcp.close()
        val file = context.getDatabasePath(ExpenseDb.NAME)
        context.deleteDatabase(ExpenseDb.NAME)
        createDatabase(file, 8, "INSERT INTO account(id, name, currency, opening) VALUES (1, 'DBS', 'SGD', 10000)")
        // The latest change is still in the log, as after a crash.
        val log = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
        log.execSQL("INSERT INTO account(id, name, currency, opening) VALUES (2, 'In the log', 'SGD', 500)")
        Backups.keepBeforeUpgrade(context)
        log.close()
        mcp = McpFixture(context)
        runBlocking {
            mcp.repo.currentBook()
            backups.tidyUp()
            val copy = backups.list(Where.PHONE).single()
            add("1".also { mcp.ok("save_account", """{"name":"Bank","currency":"SGD"}""") })
            backups.prepare(Where.PHONE, copy).let { p ->
                assertEquals(8, p.staged.manifest.database)
                backups.restore(p)
            }
            assertEquals(listOf("DBS", "In the log"), mcp.repo.currentBook().accounts.map { it.name }.sorted())
            // Only once for each version.
            Backups.keepBeforeUpgrade(context)
            val before = backups.list(Where.PHONE).size
            backups.tidyUp()
            assertEquals(before, backups.list(Where.PHONE).size)
        }
    }

    // When something is wrong

    @Test fun `a damaged file is refused and changes nothing`() {
        mcp.fillEverything()
        val bytes = snapshot()
        add("5")
        val all = mcp.everything()
        assertTrue("isn't a backup" in refused("hello".encodeToByteArray()))
        assertTrue("isn't a backup" in refused(ByteArray(0)))
        listOf(10, bytes.size / 4, bytes.size / 2, bytes.size - 200).forEach { refused(bytes.copyOf(it)) }
        // One wrong byte anywhere is either noticed or doesn't matter, such as in a file's time.
        val good = BackupFile.read(bytes)
        repeat(60) { i ->
            val at = (bytes.size - 1L) * i / 59
            val bad = bytes.copyOf().also { it[at.toInt()] = (it[at.toInt()].toInt() xor 0x55).toByte() }
            try { BackupFile.read(bad).let { assertArrayEquals(good.database, it.database); assertEquals(good.settings, it.settings) } } catch (_: BackupException) { }
        }
        // Checksums that are right about a database that isn't.
        fun with(m: Manifest = good.manifest, db: ByteArray = good.database) = BackupFile(m, db, good.settings).toBytes()
        fun manifest(format: Int = 1, database: Int = ExpenseDb.VERSION, rows: Map<String, Int> = good.manifest.rows) = Manifest(format, "9.9", database, Instant.EPOCH, "x", rows, emptyList())
        assertTrue("damaged" in refused(with(db = good.database.copyOf(good.database.size / 2))))
        assertTrue("damaged" in refused(with(db = "nothing".encodeToByteArray())))
        assertTrue("records are missing" in refused(with(manifest(rows = good.manifest.rows + ("txn" to 999)))))
        assertTrue("newer version of the app (9.9)" in refused(with(manifest(database = ExpenseDb.VERSION + 1))))
        assertTrue("newer version" in refused(with(manifest(format = 2))))
        assertEquals(all, mcp.everything())
        assertEquals("no leftovers", emptyList<String>(), context.cacheDir.list()!!.filter { it.startsWith("restore-") || it.startsWith("backup-") })
    }

    @Test fun `a restore that fails halfway changes nothing`() {
        mcp.fillEverything()
        val bytes = snapshot()
        runBlocking { mcp.repo.deleteTrip(1) }
        val settings = mcp.prefs.export()
        val all = mcp.everything()
        val live = context.getDatabasePath(ExpenseDb.NAME).path
        fun sql(s: String) = SQLiteDatabase.openDatabase(live, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { it.execSQL(s) }
        // By then, most tables have been emptied and filled again.
        sql("CREATE TRIGGER broken BEFORE INSERT ON txn WHEN NEW.id > 3 BEGIN SELECT RAISE(ABORT, 'disk trouble'); END")
        val e = assertThrows(BackupException::class.java) { restore(bytes) }
        assertTrue(e.message!!, "nothing was changed" in e.message!!)
        assertEquals(all, mcp.everything())
        assertEquals(settings, mcp.prefs.export())
        sql("DROP TRIGGER broken")
        restore(bytes)
        assertEquals(1, mcp.everything().getValue("trip").size)
    }

    @Test fun `nothing is replaced without a copy of what there was`() {
        mcp.fillEverything()
        val bytes = snapshot()
        add("5")
        val all = mcp.everything()
        File(context.filesDir, "backups").apply { deleteRecursively() }.writeText("in the way")
        assertThrows(BackupException::class.java) { restore(bytes) }
        assertEquals(all, mcp.everything())
    }

    @Test fun `writes that come during a backup wait, and are never half in it`() {
        runBlocking { mcp.repo.fixture() }
        val writer = Thread { repeat(40) { add("1") } }.apply { start() }
        val counts = List(8) { BackupFile.read(snapshot()).manifest.let { m -> assertEquals(-100L * m.rows.getValue("txn"), m.balances.first { it.account == "Bank" }.balance); m.rows.getValue("txn") } }
        writer.join()
        assertEquals(counts.sorted(), counts)
        assertEquals(40, mcp.everything().getValue("txn").size)
    }

    // Keeping and dropping them

    @Test fun `names carry what is needed, and others are left alone`() {
        val name = BackupName(Instant.parse("2026-03-04T05:06:07Z"), BackupName.model("Pixel 8 Pro (5G)"), "0a1b2c3d", "deadbeef")
        assertEquals("expenses-20260304-050607-pixel-8-pro-5g-0a1b2c3d-deadbeef.zip", "$name")
        assertEquals(name, BackupName.parse("$name"))
        listOf("expenses-2026-03-04.zip", "$name.part", "x$name", "expenses-20261399-050607-a-0a1b2c3d-deadbeef.zip").forEach { assertNull(it, BackupName.parse(it)) }
    }

    @Test fun `a year of backups is kept, and always three`() {
        val now = Instant.parse("2027-01-01T00:00:00Z")
        fun kept(vararg days: Long): List<Long> {
            val all = days.map { Stored(BackupName(now - Duration.ofDays(it), "x", "0a1b2c3d", "deadbeef"), "$it", 1) }
            return all.map { it.id.toLong() } - Backups.expired(all, now).map { it.id.toLong() }.toSet()
        }
        assertEquals(listOf(0L, 1L, 364L, 365L), kept(0, 1, 364, 365, 366, 800))
        assertEquals(listOf(0L, 500L, 800L), kept(0, 500, 800, 900))
        assertEquals(listOf(700L, 800L), kept(700, 800))
    }

    @Test fun `Google Drive gets a backup on every day with changes, and only this phone's old ones go`() = runBlocking {
        mcp.repo.fixture()
        backups.switchOn(Where.DRIVE, "me@example.com")
        val start = Instant.parse("2026-01-01T12:00:00Z")
        val alerts = ArrayList<String>()
        suspend fun day(n: Long) { mcp.now = start + Duration.ofDays(n); assertEquals(false, backups.runDue { _, text -> alerts += text }) }
        day(0)
        day(0) // Done for today.
        day(1) // Nothing new.
        assertEquals(1, drive.backups().size)
        drive.add("holiday.jpg"); drive.add("expenses-20200101-000000-other-phone-00000000-deadbeef.zip")
        listOf(2L, 3L, 4L, 300L, 364L, 380L).forEach { add("$it"); day(it) }
        assertEquals("those of days 0 to 4 are over a year old by day 380", 3 + 2, drive.names().size)
        assertTrue(drive.names().containsAll(listOf("holiday.jpg")))
        assertEquals("one folder", 1, drive.folders())
        assertEquals(emptyList<String>(), alerts)

        // The newest one is the ledger as it is.
        val newest = backups.list(Where.DRIVE).first()
        val p = backups.prepare(Where.DRIVE, newest)
        assertEquals(listOf(0, 0, 0), p.comparison.let { listOf(it.lost, it.returned, it.changed) })
        p.staged.close()
    }

    @Test fun `trouble with Google Drive is told, and passes`() = runBlocking {
        mcp.repo.fixture()
        mcp.now = Instant.parse("2026-01-01T12:00:00Z")
        backups.switchOn(Where.DRIVE, "me@example.com")
        fun failure() = assertThrows(IllegalArgumentException::class.java) { runBlocking { backups.backUp(Where.DRIVE) } }

        drive.token = "expired" // A new token is asked for by itself.
        backups.backUp(Where.DRIVE)
        assertEquals("fresh", drive.token)

        add("1")
        drive.damage = true
        assertTrue("damaged" in failure().message!!)
        assertEquals("it doesn't stay", 1, drive.backups().size)
        drive.damage = false

        drive.failWith = 403 to "storageQuotaExceeded"
        assertEquals("Your Google Drive is full", failure().message)
        assertEquals("Your Google Drive is full", backups.status.value.getValue(Where.DRIVE).error)
        drive.failWith = 503 to "backendError"
        assertTrue(failure() is OfflineException)

        val alerts = ArrayList<String>()
        suspend fun day(n: Long) { mcp.now = Instant.parse("2026-01-01T12:00:00Z") + Duration.ofDays(n); assertTrue(backups.runDue { _, text -> alerts += text }) }
        day(1); day(3)
        assertEquals(emptyList<String>(), alerts)
        day(5)
        assertEquals(listOf("No backup for 5 days. Could not reach Google Drive"), alerts)
        drive.failWith = null
        backups.runDue { _, text -> alerts += text }
        assertEquals(1 to null, alerts.size to backups.status.value.getValue(Where.DRIVE).error)
    }

    @Test fun `a phone without Google Play services is told to use a folder`() {
        val e = assertThrows(BackupException::class.java) { runBlocking { withTimeout(20_000) { DriveAccess(context).token() } } }
        assertTrue(e.message!!, "Play services" in e.message!!)
    }

    @Test fun `a ledger that suddenly shrinks is noticed, and then nothing is dropped`() = runBlocking {
        mcp.repo.fixture()
        backups.switchOn(Where.DRIVE, "me@example.com")
        mcp.now = Instant.parse("2025-01-01T12:00:00Z")
        repeat(4) { mcp.now = mcp.now!! + Duration.ofDays(1); repeat(5) { add("2") }; backups.backUp(Where.DRIVE) }
        mcp.repo.delete(mcp.everything().getValue("txn").drop(5).map { it["id"]!!.toLong() })
        mcp.now = Instant.parse("2026-06-01T12:00:00Z")
        val alerts = ArrayList<String>()
        backups.runDue { _, text -> alerts += text }
        assertTrue(alerts.single(), "5 transactions, the one before had 20" in alerts.single())
        assertEquals(5, drive.backups().size)
    }

    @Test fun `a folder of the user's choice`() = runBlocking {
        val dir = File(context.cacheDir, "sdcard").apply { deleteRecursively(); mkdirs() }
        FolderProvider.dir = dir
        Robolectric.buildContentProvider(FolderProvider::class.java).create(ProviderInfo().apply {
            authority = FolderProvider.AUTHORITY; exported = true; grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"; writePermission = readPermission
        })
        File(dir, "mine.txt").writeText("leave me")
        mcp.repo.fixture()
        add("4")
        backups.switchOn(Where.FOLDER, FolderProvider.tree.toString())
        backups.backUp(Where.FOLDER)
        assertTrue(backups.backUp(Where.FOLDER) is Backups.Outcome.Unchanged)
        mcp.now = Instant.now() // All within one second, and still in order.
        add("5")
        // Interrupted earlier: never taken for a backup, and tidied up.
        File(dir, "expenses-20260304-050607-x-0a1b2c3d-deadbeef.zip.part").writeText("half")
        assertEquals(1, backups.list(Where.FOLDER).size)
        backups.backUp(Where.FOLDER)
        assertEquals(listOf("expenses", "expenses", "mine.txt"), dir.list()!!.map { it.substringBefore('-') }.sorted())

        val all = mcp.everything()
        mcp.repo.delete(mcp.everything().getValue("txn").map { it["id"]!!.toLong() })
        backups.restore(backups.prepare(Where.FOLDER, backups.list(Where.FOLDER).first()))
        assertEquals(all.getValue("txn"), mcp.everything().getValue("txn"))

        FolderProvider.damage = true
        add("6")
        assertThrows(BackupException::class.java) { runBlocking { backups.backUp(Where.FOLDER) } }
        FolderProvider.damage = false
        assertEquals("a bad copy doesn't stay", 3, dir.list()!!.size)
        dir.deleteRecursively()
        val e = assertThrows(BackupException::class.java) { runBlocking { backups.backUp(Where.FOLDER) } }
        assertTrue(e.message!!, "older" in e.message!! || "folder" in e.message!!)
        dir.mkdirs()
        FolderPlace(context, FolderProvider.tree).list().let { assertEquals(0, it.size) }
    }

    // What an AI client can do

    @Test fun `an AI client can back up and check, but not restore by itself`() {
        mcp.fillEverything()
        assertTrue("not switched on" in mcp.fails("create_backup", "{}"))
        backups.switchOn(Where.DRIVE, "me@example.com")
        val made = mcp.ok("create_backup").getValue("results").jsonArray.single().jsonObject
        assertEquals("saved", made.s("status"))
        assertEquals("unchanged", mcp.ok("create_backup").getValue("results").jsonArray.single().jsonObject.s("status"))
        val listed = mcp.ok("list_backups").getValue("places").jsonArray.map { it.jsonObject }.first { it.s("place") == "drive" }
        assertEquals(made.s("backup"), listed.getValue("backups").jsonArray.single().jsonObject.s("backup"))

        add("5")
        val args = """{"backup":"${made.s("backup")}"}"""
        val all = mcp.everything()
        val check = mcp.ok("check_backup", args).getValue("compared_with_now").jsonObject
        assertEquals(listOf("1", "0", "0"), listOf("would_be_lost", "would_come_back", "would_change").map { check.s(it) })
        assertNull(backups.pending.value)
        assertEquals("true", mcp.ok("prepare_restore", args).s("waiting_for_confirmation"))
        assertEquals("nothing happens until the user agrees", all to 1, mcp.everything() to mcp.asked)
        runBlocking { backups.restore(backups.pending.value!!) }
        assertNull(backups.pending.value)
        assertNotEquals(all, mcp.everything())
        assertTrue("list_backups" in mcp.fails("check_backup", """{"backup":"drive/../secret"}"""))
        assertEquals("only four, none of which deletes", setOf("create_backup", "list_backups", "check_backup", "prepare_restore"),
            File("src/main/kotlin/com/influentcoder/expenses/mcp/BackupTools.kt").readText().let { Regex("""^ {12}"([a-z_]+)",$""", RegexOption.MULTILINE).findAll(it).map { m -> m.groupValues[1] }.toSet() })
    }
}
