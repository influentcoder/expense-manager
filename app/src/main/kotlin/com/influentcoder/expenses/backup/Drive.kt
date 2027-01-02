package com.influentcoder.expenses.backup

import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Lets the app into the user's Drive. Google Play services knows it by its package name and signing key, so there is no secret here. */
class DriveAccess(private val context: Context) {
    private val client get() = Identity.getAuthorizationClient(context)

    /** If the result [AuthorizationResult.hasResolution], the user has to agree first. */
    suspend fun ask(): AuthorizationResult = try {
        client.authorize(AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()).await()
    } catch (e: ApiException) { throw explain(e) }

    suspend fun token(): String = ask().let { r ->
        if (r.hasResolution() || SCOPE !in r.grantedScopes) throw BackupException("Google Drive needs your permission again. Switch it off and on under Settings > Backup")
        r.accessToken ?: throw BackupException("Google Drive gave no access. Try again later")
    }

    suspend fun forget(token: String) {
        try { client.clearToken(ClearTokenRequest.builder().setToken(token).build()).await() } catch (_: ApiException) { } // It is no use either way.
    }

    companion object {
        /** Only the files the app itself created. */
        const val SCOPE = "https://www.googleapis.com/auth/drive.file"

        fun explain(e: ApiException) = when (e.statusCode) {
            CommonStatusCodes.DEVELOPER_ERROR -> BackupException("Google doesn't recognise this copy of the app, so it can't use Google Drive. Use a folder instead", e)
            CommonStatusCodes.NETWORK_ERROR -> OfflineException(e)
            CommonStatusCodes.CANCELED -> BackupException("Google Drive was not connected", e)
            CommonStatusCodes.API_NOT_CONNECTED, ConnectionResult.SERVICE_DISABLED, ConnectionResult.SERVICE_MISSING, ConnectionResult.SERVICE_INVALID ->
                BackupException("Google Drive needs Google Play services, which this phone doesn't have or has switched off. Use a folder instead", e)
            else -> BackupException("Google Drive can't be connected (${CommonStatusCodes.getStatusCodeString(e.statusCode)})", e)
        }
    }
}

/** Worth another try once there is a connection. */
class OfflineException(cause: Throwable) : IllegalArgumentException("Could not reach Google Drive", cause)

/** Backups in a folder of the user's Drive, over its REST interface. [token] gives an access token, and [forget] drops one that Google refused. */
class DrivePlace(private val token: suspend () -> String, private val forget: suspend (String) -> Unit, private val api: String = "https://www.googleapis.com") : Place {
    /** The app sees no files but its own, and Drive's search by part of a name is too loose to rely on. */
    override suspend fun list(): List<Stored> = files("mimeType != '$FOLDER_TYPE' and trashed = false").mapNotNull { f ->
        BackupName.parse(f.text("name"))?.let { Stored(it, f.text("id"), f["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0) }
    }

    /** In two steps, of which the first only announces the file: unlike a simple upload, this has no limit on its size. */
    override suspend fun save(name: BackupName, bytes: ByteArray) {
        val about = buildJsonObject { put("name", "$name"); put("mimeType", "application/zip"); put("parents", buildJsonArray { add(JsonPrimitive(folder())) }) }
        val session = call("POST", "$api/upload/drive/v3/files?uploadType=resumable&fields=id,md5Checksum", about.bytes(), JSON).location ?: throw BackupException("Google Drive didn't accept the backup")
        val saved = call("PUT", session, bytes, "application/zip").json()
        if (saved["md5Checksum"]?.jsonPrimitive?.content != hex(MessageDigest.getInstance("MD5").digest(bytes))) {
            saved["id"]?.let { trash(it.jsonPrimitive.content) }
            throw BackupException("The backup arrived damaged in Google Drive. It will be tried again")
        }
    }

    override suspend fun read(stored: Stored): ByteArray = call("GET", "$api/drive/v3/files/${stored.id}?alt=media").body

    /** Into the bin, where Drive keeps it for another 30 days. */
    override suspend fun remove(stored: Stored) = trash(stored.id)

    suspend fun account(): String = call("GET", "$api/drive/v3/about?fields=user(emailAddress)").json().getValue("user").jsonObject.text("emailAddress")

    private suspend fun trash(id: String) { call("POST", "$api/drive/v3/files/$id", buildJsonObject { put("trashed", true) }.bytes(), JSON, patch = true) }

    private suspend fun folder(): String = files("mimeType = '$FOLDER_TYPE' and trashed = false and name = '$FOLDER'").firstOrNull()?.text("id")
        ?: call("POST", "$api/drive/v3/files?fields=id", buildJsonObject { put("name", FOLDER); put("mimeType", FOLDER_TYPE) }.bytes(), JSON).json().text("id")

    private suspend fun files(query: String): List<JsonObject> = buildList {
        var page: String? = null
        do {
            val next = page?.let { "&pageToken=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
            val r = call("GET", "$api/drive/v3/files?pageSize=1000&orderBy=createdTime&fields=nextPageToken,files(id,name,size)&q=${URLEncoder.encode(query, "UTF-8")}$next").json()
            r.getValue("files").jsonArray.mapTo(this) { it.jsonObject }
            page = r["nextPageToken"]?.jsonPrimitive?.content
        } while (page != null)
    }

    private class Answer(val status: Int, val body: ByteArray, val location: String?) {
        fun json(): JsonObject = try { Json.parseToJsonElement(body.decodeToString()).jsonObject } catch (e: IllegalArgumentException) { throw BackupException("Google Drive gave an answer the app doesn't understand", e) }
    }

    private suspend fun call(method: String, url: String, body: ByteArray? = null, type: String? = null, patch: Boolean = false): Answer {
        val first = token()
        var answer = send(method, url, body, type, patch, first)
        if (answer.status == 401) { // The token ran out, or access was taken back; asking for a new one tells which.
            forget(first)
            answer = send(method, url, body, type, patch, token())
        }
        if (answer.status < 300) return answer
        val error = runCatching { answer.json().getValue("error").jsonObject }.getOrNull()
        val reason = runCatching { error!!.getValue("errors").jsonArray[0].jsonObject.text("reason") }.getOrNull()
        throw when {
            reason == "storageQuotaExceeded" -> BackupException("Your Google Drive is full")
            reason == "accessNotConfigured" -> BackupException("The Google Drive API isn't enabled in the app's Google Cloud project")
            answer.status == 404 -> BackupException("This backup is no longer in Google Drive")
            answer.status >= 500 || answer.status == 429 -> OfflineException(IOException("status ${answer.status}"))
            else -> BackupException("Google Drive refused: ${error?.get("message")?.jsonPrimitive?.content ?: "error ${answer.status}"}")
        }
    }

    private suspend fun send(method: String, url: String, body: ByteArray?, type: String?, patch: Boolean, token: String): Answer = withContext(Dispatchers.IO) {
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            c.requestMethod = method
            c.setRequestProperty("Authorization", "Bearer $token")
            if (patch) c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", type)
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val status = c.responseCode
            Answer(status, (if (status < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0), c.getHeaderField("Location"))
        } catch (e: IOException) {
            throw OfflineException(e)
        }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.bytes() = toString().encodeToByteArray()

    companion object {
        const val FOLDER = "Expenses backups"
        private const val FOLDER_TYPE = "application/vnd.google-apps.folder"
        private const val JSON = "application/json; charset=UTF-8"
    }
}
