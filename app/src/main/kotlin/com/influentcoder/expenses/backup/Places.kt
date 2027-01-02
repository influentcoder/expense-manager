package com.influentcoder.expenses.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The name of a backup says all that is needed to list, compare and expire it: when it was made (UTC), on which [device], and
 * what it holds ([print]). Files with any other name are somebody else's and never touched.
 */
data class BackupName(val created: Instant, val model: String, val device: String, val print: String) {
    override fun toString() = "expenses-${TIME.format(created)}-$model-$device-$print.zip"

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
        private val PATTERN = Regex("""expenses-(\d{8}-\d{6})-([a-z0-9-]+)-([0-9a-f]{8})-([0-9a-f]{8})\.zip""")

        fun parse(name: String): BackupName? = PATTERN.matchEntire(name)?.destructured?.let { (time, model, device, print) ->
            runCatching { BackupName(Instant.from(TIME.parse(time)), model, device, print) }.getOrNull()
        }

        fun model(name: String): String = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24).trim('-').ifEmpty { "phone" }
    }
}

/** A backup that exists somewhere; [id] is what its place knows it by. */
class Stored(val name: BackupName, val id: String, val size: Long)

/** Somewhere to keep backups. */
interface Place {
    suspend fun list(): List<Stored>

    /** Returns only once the whole file is there and was found to be the same. */
    suspend fun save(name: BackupName, bytes: ByteArray)
    suspend fun read(stored: Stored): ByteArray
    suspend fun remove(stored: Stored)
}

/** The app's own storage, for copies made before something risky. They go when the app is uninstalled. */
class OwnPlace(private val dir: File) : Place {
    override suspend fun list() = withContext(Dispatchers.IO) { dir.listFiles().orEmpty().mapNotNull { f -> BackupName.parse(f.name)?.let { Stored(it, f.name, f.length()) } } }
    override suspend fun save(name: BackupName, bytes: ByteArray) = withContext(Dispatchers.IO) {
        try {
            dir.mkdirs()
            val part = File(dir, "$name.part")
            part.outputStream().use { it.write(bytes); it.fd.sync() }
            if (!part.readBytes().contentEquals(bytes) || !part.renameTo(File(dir, "$name"))) throw IOException("the copy differs")
        } catch (e: IOException) {
            throw BackupException("Could not save a copy on this phone: ${e.message}", e)
        }
    }
    override suspend fun read(stored: Stored) = withContext(Dispatchers.IO) { File(dir, stored.id).readBytes() }
    override suspend fun remove(stored: Stored) { withContext(Dispatchers.IO) { File(dir, stored.id).delete() } }
}

/** A folder the user picked, of this phone or of another app that offers folders. */
class FolderPlace(context: Context, private val tree: Uri) : Place {
    private val resolver = context.contentResolver
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private class Doc(val uri: Uri, val name: String, val size: Long)

    private fun docs(): List<Doc> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val cursor = resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE), null, null) ?: throw FileNotFoundException("no answer")
        return cursor.use { c -> buildList { while (c.moveToNext()) add(Doc(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), c.getString(1).orEmpty(), c.getLong(2))) } }
    }

    override suspend fun list() = reach { docs().mapNotNull { d -> BackupName.parse(d.name)?.let { Stored(it, d.uri.toString(), d.size) } } }

    /** Written under another name first, so that a half-written file never looks like a backup. */
    override suspend fun save(name: BackupName, bytes: ByteArray) = reach {
        docs().filter { it.name.endsWith(PART) && BackupName.parse(it.name.removeSuffix(PART)) != null }.forEach { delete(it.uri) }
        val part = DocumentsContract.createDocument(resolver, root, "application/octet-stream", "$name$PART") ?: throw IOException("the file could not be created")
        try {
            writeAndCheck(resolver, part, bytes)
            val done = DocumentsContract.renameDocument(resolver, part, "$name") ?: part
            if (docs().none { it.name == "$name" }) { delete(done); throw IOException("the file could not be named") }
        } catch (e: Exception) {
            try { delete(part) } catch (_: Exception) { } // The first problem is the one to report.
            throw e
        }
    }

    override suspend fun read(stored: Stored) = reach { resolver.openInputStream(Uri.parse(stored.id))!!.use { it.readBytes() } }
    override suspend fun remove(stored: Stored) = reach { delete(Uri.parse(stored.id)) }
    private fun delete(uri: Uri) { DocumentsContract.deleteDocument(resolver, uri) }

    private suspend fun <T> reach(block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: SecurityException) {
            throw BackupException("The app may no longer use the backup folder. Choose it again", e)
        } catch (e: FileNotFoundException) {
            throw BackupException("The backup folder can't be found. Choose it again", e)
        } catch (e: IOException) {
            throw BackupException("The backup folder can't be used: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw e as? BackupException ?: BackupException("The backup folder can't be found. Choose it again", e)
        } catch (e: UnsupportedOperationException) {
            throw BackupException("This folder doesn't let the app save files. Choose another", e)
        } catch (e: RuntimeException) { // Whatever goes wrong in the app that offers the folder.
            throw BackupException("The backup folder can't be used: ${e.message}", e)
        }
    }

    companion object {
        private const val PART = ".part"

        fun writeAndCheck(resolver: android.content.ContentResolver, uri: Uri, bytes: ByteArray) {
            (resolver.openOutputStream(uri, "wt") ?: throw IOException("the file could not be opened")).use { it.write(bytes) }
            val back = resolver.openInputStream(uri)?.use { it.readBytes() }
            if (back == null || !back.contentEquals(bytes)) throw IOException("the saved file differs from the backup")
        }
    }
}
