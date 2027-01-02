package com.influentcoder.expenses

import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import com.influentcoder.expenses.backup.BackupName
import com.influentcoder.expenses.backup.hex
import com.influentcoder.expenses.data.ExpenseDb
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A database as version [version] of the app made it. */
fun createDatabase(file: File, version: Int, vararg rows: String) {
    val schema = Json.parseToJsonElement(File("schemas/${ExpenseDb::class.java.name}/$version.json").readText()).jsonObject.getValue("database").jsonObject
    file.parentFile!!.mkdirs()
    SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
        schema.getValue("entities").jsonArray.map { it.jsonObject }.forEach { e ->
            val table = e.getValue("tableName").jsonPrimitive.content
            fun run(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", table))
            run(e.getValue("createSql").jsonPrimitive.content)
            e["indices"]?.jsonArray?.forEach { run(it.jsonObject.getValue("createSql").jsonPrimitive.content) }
        }
        schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
        rows.forEach(db::execSQL)
        db.version = version
    }
}

/** As much of Google Drive's REST interface as the app uses, with two files to a page. */
class FakeDrive : AutoCloseable {
    private class Item(val id: String, val name: String, val type: String, val bytes: ByteArray, var trashed: Boolean = false)
    private val items = ArrayList<Item>()
    private var announced: JsonObject? = null
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${server.localPort}"

    /** What the app has; "expired" is refused. */
    @Volatile var token = "fresh"
    @Volatile var damage = false
    @Volatile var failWith: Pair<Int, String>? = null

    fun names() = items.filter { !it.trashed && it.type != FOLDER }.map { it.name }
    fun backups() = names().filter { BackupName.parse(it) != null }
    fun folders() = items.count { it.type == FOLDER }
    fun add(name: String) { items += Item("i${items.size}", name, "application/zip", ByteArray(3)) }

    init { Thread { while (!server.isClosed) try { server.accept().use(::serve) } catch (_: java.io.IOException) { } }.apply { isDaemon = true; start() } }
    override fun close() = server.close()

    private fun serve(s: Socket) {
        val input = s.getInputStream().buffered()
        val (method, path) = input.line().split(' ')
        val headers = generateSequence { input.line().ifEmpty { null } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = input.readNBytes(headers["content-length"]?.toInt() ?: 0)
        val query = path.substringAfter('?', "").split('&').filter { '=' in it }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        fun reply(status: Int, bytes: ByteArray, more: String = "") = s.getOutputStream().run { write("HTTP/1.1 $status X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n$more\r\n".encodeToByteArray()); write(bytes); flush() }
        fun json(o: JsonObject) = reply(200, o.toString().encodeToByteArray())
        fun error(status: Int, reason: String) = reply(status, buildJsonObject { putJsonObject("error") { put("message", reason); putJsonArray("errors") { addJsonObject { put("reason", reason) } } } }.toString().encodeToByteArray())
        val failure = failWith
        when {
            headers["authorization"] != "Bearer fresh" -> error(401, "authError")
            failure != null -> error(failure.first, failure.second)
            method == "GET" && "alt" in query -> items.find { !it.trashed && it.id == path.substringAfterLast('/').substringBefore('?') }?.let { reply(200, it.bytes) } ?: error(404, "notFound")
            method == "GET" -> {
                val q = query.getValue("q")
                val folders = "mimeType = " in q
                val all = items.filter { !it.trashed && (it.type == FOLDER) == folders && (!folders || "name = '${it.name}'" in q) }
                val from = query["pageToken"]?.toInt() ?: 0
                json(buildJsonObject {
                    putJsonArray("files") { all.drop(from).take(2).forEach { addJsonObject { put("id", it.id); put("name", it.name); put("size", "${it.bytes.size}") } } }
                    if (all.size > from + 2) put("nextPageToken", "${from + 2}")
                })
            }
            method == "POST" && "uploadType" in query -> { announced = Json.parseToJsonElement(body.decodeToString()).jsonObject; reply(200, ByteArray(0), "Location: $url/session\r\n") }
            method == "PUT" -> {
                val item = Item("i${items.size}", announced!!.getValue("name").jsonPrimitive.content, "application/zip", if (damage) body.copyOf(body.size - 1) else body)
                check(items.any { it.type == FOLDER && it.id == announced!!.getValue("parents").jsonArray[0].jsonPrimitive.content })
                items += item
                json(buildJsonObject { put("id", item.id); put("md5Checksum", hex(MessageDigest.getInstance("MD5").digest(item.bytes))) })
            }
            method == "POST" && headers["x-http-method-override"] == "PATCH" -> { items.first { it.id == path.substringAfterLast('/') }.trashed = "true" in body.decodeToString(); json(buildJsonObject { }) }
            method == "POST" -> Json.parseToJsonElement(body.decodeToString()).jsonObject.let { o -> items += Item("i${items.size}", o.getValue("name").jsonPrimitive.content, o.getValue("mimeType").jsonPrimitive.content, ByteArray(0)); json(buildJsonObject { put("id", items.last().id) }) }
            else -> error(400, "badRequest")
        }
    }

    private fun InputStream.line(): String = buildString { while (true) { val c = read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) append(c.toChar()) } }
    private companion object { const val FOLDER = "application/vnd.google-apps.folder" }
}

/** Another app that offers a folder, as the phone's own file manager does. */
class FolderProvider : DocumentsProvider() {
    override fun onCreate() = true
    override fun queryRoots(projection: Array<String>?): Cursor = MatrixCursor(arrayOf("x"))
    private fun file(id: String) = if (id == ROOT) dir else File(dir, id)
    private fun MatrixCursor.add(f: File) { addRow(columnNames.map { when (it) { Document.COLUMN_DOCUMENT_ID -> if (f == dir) ROOT else f.name; Document.COLUMN_DISPLAY_NAME -> f.name; Document.COLUMN_SIZE -> f.length(); else -> null } }) }
    override fun queryDocument(id: String, projection: Array<String>?): Cursor = MatrixCursor(projection ?: COLUMNS).apply { add(file(id)) }
    override fun queryChildDocuments(parent: String, projection: Array<String>?, sort: String?): Cursor = MatrixCursor(projection ?: COLUMNS).apply { (dir.listFiles() ?: throw FileNotFoundException("gone")).forEach { add(it) } }
    override fun isChildDocument(parent: String, id: String) = true
    override fun createDocument(parent: String, type: String, name: String): String { if (!File(dir, name).createNewFile()) throw FileNotFoundException(name); return name }
    override fun renameDocument(id: String, name: String): String { file(id).renameTo(File(dir, name)); return name }
    override fun deleteDocument(id: String) { file(id).delete() }
    override fun openDocument(id: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (damage && mode == "r") file(id).appendText("x")
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode))
    }

    companion object {
        const val AUTHORITY = "test.folder"
        private const val ROOT = "root"
        private val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE)
        lateinit var dir: File
        var damage = false
        val tree get() = DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT)
    }
}
