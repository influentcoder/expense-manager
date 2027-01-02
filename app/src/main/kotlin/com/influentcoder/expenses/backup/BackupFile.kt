package com.influentcoder.expenses.backup

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.influentcoder.expenses.data.AccountBalance
import com.influentcoder.expenses.data.ExpenseDb
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A reason fit for the user and an AI client. */
class BackupException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

class Balance(val account: String, val currency: String, val balance: Long)

/** What a backup says about itself. [rows] is how many each table has. */
class Manifest(val format: Int, val app: String, val database: Int, val created: Instant, val device: String, val rows: Map<String, Int>, val balances: List<Balance>)

/**
 * A backup is a zip with a copy of the whole database, so that it holds every table and column without naming any; the settings
 * marked as [com.influentcoder.expenses.data.Setting.inBackup]; and a [Manifest] with the checksums of both. An old one is
 * brought up to date by the database's own migrations. Raise [FORMAT] only if the zip itself changes, and keep reading the old ones.
 */
class BackupFile(val manifest: Manifest, val database: ByteArray, val settings: JsonObject) {
    fun toBytes(): ByteArray {
        val settings = settings.toString().encodeToByteArray()
        val about = buildJsonObject {
            put("format", manifest.format); put("app", manifest.app); put("database", manifest.database)
            put("created", manifest.created.toString()); put("device", manifest.device)
            putJsonObject("sha256") { put(DATABASE, sha256(database)); put(SETTINGS, sha256(settings)) }
            putJsonObject("rows") { manifest.rows.forEach { (table, n) -> put(table, n) } }
            putJsonArray("balances") { manifest.balances.forEach { addJsonObject { put("account", it.account); put("currency", it.currency); put("balance", it.balance) } } }
        }.toString().encodeToByteArray()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            listOf(MANIFEST to about, SETTINGS to settings, DATABASE to database).forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
        return out.toByteArray()
    }

    companion object {
        const val FORMAT = 1
        private const val MANIFEST = "manifest.json"
        private const val SETTINGS = "settings.json"
        private const val DATABASE = "expenses.db"
        private const val MAX_BYTES = 256 * 1024 * 1024

        /** Checks that [bytes] are a whole backup, as it was written, that this version of the app can read. */
        fun read(bytes: ByteArray): BackupFile {
            val entries = try { unzip(bytes) } catch (e: IOException) { throw BackupException("This backup is damaged: the file is incomplete or was changed", e) }
            val about = entries[MANIFEST] ?: throw BackupException("This file isn't a backup of this app")
            try {
                val o = Json.parseToJsonElement(about.decodeToString()).jsonObject
                fun text(key: String) = o.getValue(key).jsonPrimitive.content
                // The rest may look different in a later format, so this comes first.
                val format = o.getValue("format").jsonPrimitive.int
                val version = o.getValue("database").jsonPrimitive.int
                if (format > FORMAT || version > ExpenseDb.VERSION) throw BackupException("This backup was made by a newer version of the app (${text("app")}). Update the app, then restore it")
                val hashes = o.getValue("sha256").jsonObject
                listOf(SETTINGS, DATABASE).forEach { name ->
                    val entry = entries[name] ?: throw BackupException("This backup is damaged: $name is missing")
                    if (sha256(entry) != hashes.getValue(name).jsonPrimitive.content) throw BackupException("This backup is damaged: $name isn't what was saved")
                }
                val manifest = Manifest(
                    format, text("app"), version, Instant.parse(text("created")), text("device"),
                    o.getValue("rows").jsonObject.mapValues { it.value.jsonPrimitive.int },
                    o.getValue("balances").jsonArray.map { it.jsonObject }.map { b -> Balance(b.getValue("account").jsonPrimitive.content, b.getValue("currency").jsonPrimitive.content, b.getValue("balance").jsonPrimitive.long) },
                )
                return BackupFile(manifest, entries.getValue(DATABASE), Json.parseToJsonElement(entries.getValue(SETTINGS).decodeToString()).jsonObject)
            } catch (e: BackupException) {
                throw e
            } catch (e: RuntimeException) { // Missing or malformed fields.
                throw BackupException("This backup is damaged: its description can't be read", e)
            }
        }

        private fun unzip(bytes: ByteArray): Map<String, ByteArray> = ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val entries = HashMap<String, ByteArray>()
            var total = 0
            while (true) {
                val name = zip.nextEntry?.name ?: break
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) throw BackupException("This file is too large to be a backup of this app")
                    out.write(buffer, 0, n)
                }
                entries[name] = out.toByteArray()
            }
            entries
        }
    }
}

fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/** A table's rows by name of column, whatever order the columns are in: a migrated table has another one than a new one. */
internal class Table(val name: String, val columns: List<String>, val rows: List<List<Any?>>)

internal fun openPlain(file: File, flags: Int = SQLiteDatabase.OPEN_READWRITE): SQLiteDatabase =
    SQLiteDatabase.openDatabase(file.path, null, flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS) { } // By default, Android deletes a database it finds corrupt.

internal fun SQLiteDatabase.texts(sql: String): List<String> = rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0).orEmpty()) } }

internal fun SQLiteDatabase.tableNames(): List<String> =
    texts("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite!_%' ESCAPE '!' AND name NOT IN ('android_metadata', 'room_master_table') ORDER BY name")

internal fun SQLiteDatabase.table(name: String): Table {
    val columns = rawQuery("PRAGMA table_info(`$name`)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }.sorted()
    val list = columns.joinToString { "`$it`" }
    val rows = rawQuery("SELECT $list FROM `$name` ORDER BY $list", null).use { c -> buildList { while (c.moveToNext()) add(List(columns.size) { c.value(it) }) } }
    return Table(name, columns, rows)
}

private fun Cursor.value(i: Int): Any? = when (getType(i)) {
    Cursor.FIELD_TYPE_NULL -> null
    Cursor.FIELD_TYPE_INTEGER -> getLong(i)
    Cursor.FIELD_TYPE_FLOAT -> getDouble(i)
    Cursor.FIELD_TYPE_BLOB -> throw BackupException("Backups can't hold binary data yet")
    else -> getString(i)
}

/** A backup unpacked into a database of its own, checked and brought up to this version of the app. Close it to delete that. */
class Staged private constructor(val manifest: Manifest, val settings: JsonObject, private val dir: File) : AutoCloseable {
    internal lateinit var tables: List<Table>
        private set
    lateinit var balances: List<AccountBalance>
        private set

    override fun close() { dir.deleteRecursively() }

    companion object {
        suspend fun open(context: Context, backup: BackupFile): Staged {
            val dir = File(context.cacheDir, "restore-${UUID.randomUUID()}").apply { mkdirs() }
            val staged = Staged(backup.manifest, backup.settings, dir)
            try {
                val file = File(dir, "expenses.db").apply { writeBytes(backup.database) }
                check(file, backup.manifest)
                // Room runs the migrations, and refuses a database that isn't what they should lead to.
                val db = ExpenseDb.open(context, file.path)
                try { staged.balances = db.dao().accounts().first() } finally { db.close() }
                openPlain(file).use { plain ->
                    if (plain.version != ExpenseDb.VERSION) throw BackupException("This backup could not be brought up to this version of the app")
                    checkLinks(plain)
                    staged.tables = plain.tableNames().map(plain::table)
                }
                return staged
            } catch (e: BackupException) {
                staged.close()
                throw e
            } catch (e: Exception) {
                staged.close()
                if (e is kotlinx.coroutines.CancellationException) throw e
                throw BackupException("This backup can't be restored: ${e.message ?: e.javaClass.simpleName}. The file was not changed", e)
            }
        }

        /** Whether the database in [file] is whole and has what the [manifest] says. */
        internal fun check(file: File, manifest: Manifest) {
            try {
                openPlain(file).use { db ->
                    if (db.texts("PRAGMA integrity_check") != listOf("ok")) throw BackupException("This backup is damaged: its database has errors")
                    checkLinks(db)
                    if (db.version != manifest.database || rowCounts(db) != manifest.rows) throw BackupException("This backup is damaged: records are missing from it")
                }
            } catch (e: SQLiteException) {
                throw BackupException("This backup is damaged: its database can't be read", e)
            }
        }

        private fun checkLinks(db: SQLiteDatabase) {
            if (db.texts("PRAGMA foreign_key_check").isNotEmpty()) throw BackupException("This backup is damaged: some of its records refer to others that are missing")
        }

        internal fun rowCounts(db: SQLiteDatabase): Map<String, Int> = db.tableNames().associateWith { t -> db.texts("SELECT COUNT(*) FROM `$t`").single().toInt() }
    }
}
