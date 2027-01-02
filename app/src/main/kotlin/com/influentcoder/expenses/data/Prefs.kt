package com.influentcoder.expenses.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.core.content.edit
import java.security.SecureRandom
import java.util.Currency
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull

/** Every setting, and whether a backup holds it: one that only makes sense on this phone, or can be fetched again, doesn't belong in it. */
enum class Setting(val key: String, val inBackup: Boolean) {
    HOME("home", true),
    LAST_ACCOUNT("lastAccount", true),
    RATES_FETCHED_AT("ratesFetchedAt", false),
    NOT_RECURRING("notRecurring", true),
    SEEN_PRICES("seenPrices", true),
    NOTIFIED_PRICES("notifiedPrices", true),
}

class Prefs(context: Context) {
    private val app = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Separate files, so that they can be kept out of Android's own backup. Nothing in them goes into the app's backups either. */
    private val mcp = context.getSharedPreferences("mcp", Context.MODE_PRIVATE)
    private val backup = context.getSharedPreferences("backup", Context.MODE_PRIVATE)

    private val _home = MutableStateFlow(storedHome())
    val home: StateFlow<String> = _home
    fun setHome(code: String) {
        app.edit { putString(Setting.HOME.key, code) }
        _home.value = code
    }

    var lastAccount: Long by app.long(Setting.LAST_ACCOUNT.key)
    var ratesFetchedAt: Long by app.long(Setting.RATES_FETCHED_AT.key)

    /** [Recurring.key]s the user doesn't take for a subscription, and [Recurring.changeKey]s they have seen or were notified of. */
    val notRecurring = StringSet(app, Setting.NOT_RECURRING)
    val seenPrices = StringSet(app, Setting.SEEN_PRICES)
    val notifiedPrices = StringSet(app, Setting.NOTIFIED_PRICES)

    private val _mcpEnabled = MutableStateFlow(mcp.getBoolean("enabled", false))
    val mcpEnabled: StateFlow<Boolean> = _mcpEnabled
    fun setMcpEnabled(on: Boolean) {
        mcp.edit { putBoolean("enabled", on) }
        _mcpEnabled.value = on
    }

    private val _mcpToken = MutableStateFlow(mcp.getString("token", null) ?: newToken())
    val mcpToken: StateFlow<String> = _mcpToken
    fun regenerateToken() {
        _mcpToken.value = newToken()
    }

    /** How daily backups to [place] are doing. */
    fun backups(place: String): BackupStatus = BackupStatus(
        on = backup.getBoolean("$place.on", false), since = backup.getLong("$place.since", 0), lastOk = backup.getLong("$place.lastOk", 0),
        error = backup.getString("$place.error", null), transactions = backup.getInt("$place.transactions", 0), where = backup.getString("$place.where", null),
    )

    fun setBackups(place: String, s: BackupStatus) = backup.edit {
        putBoolean("$place.on", s.on); putLong("$place.since", s.since); putLong("$place.lastOk", s.lastOk)
        putString("$place.error", s.error); putInt("$place.transactions", s.transactions); putString("$place.where", s.where)
    }

    /** The settings that belong in a backup, always in the same order, as backups are compared by it. */
    fun export(): JsonObject = buildJsonObject {
        Setting.entries.filter { it.inBackup }.forEach { s ->
            when (val v = if (s == Setting.HOME) home.value else app.all[s.key]) { // Home also when it is only the phone's default.
                null -> {}
                is String -> put(s.key, JsonPrimitive(v))
                is Boolean -> put(s.key, JsonPrimitive(v))
                is Number -> put(s.key, JsonPrimitive(v.toLong()))
                is Set<*> -> put(s.key, JsonArray(v.map { it.toString() }.sorted().map(::JsonPrimitive)))
                else -> error("Setting ${s.key} has a type that backups don't know")
            }
        }
    }

    /** Replaces the settings that belong in a backup with [from]; one that is missing goes back to its default. */
    fun restore(from: JsonObject) {
        app.edit(commit = true) {
            Setting.entries.filter { it.inBackup }.forEach { s ->
                when (val v = from[s.key]) {
                    is JsonArray -> putStringSet(s.key, v.mapTo(HashSet()) { (it as JsonPrimitive).content })
                    is JsonPrimitive -> when {
                        v.isString -> putString(s.key, v.content)
                        v.booleanOrNull != null -> putBoolean(s.key, v.booleanOrNull!!)
                        else -> putLong(s.key, v.longOrNull!!)
                    }
                    else -> remove(s.key)
                }
            }
        }
        ratesFetchedAt = 0 // The rates that came with the backup may be old.
        _home.value = storedHome()
        listOf(notRecurring, seenPrices, notifiedPrices).forEach { it.reload() }
    }

    private fun storedHome() = app.getString(Setting.HOME.key, null)?.takeIf(Money::isValid) ?: localeCurrency()

    private fun newToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        mcp.edit { putString("token", token) }
        return token
    }

    private fun localeCurrency(): String =
        runCatching { Currency.getInstance(Locale.getDefault()).currencyCode }.getOrNull()?.takeIf(Money::isValid) ?: "EUR"
}

/** [since] is when daily backups were switched on and [lastOk] when the place was last known to be up to date, in milliseconds; [where] names the folder or account. */
data class BackupStatus(val on: Boolean = false, val since: Long = 0, val lastOk: Long = 0, val error: String? = null, val transactions: Int = 0, val where: String? = null)

class StringSet(private val prefs: SharedPreferences, private val setting: Setting) {
    private val _values = MutableStateFlow(stored())
    val values: StateFlow<Set<String>> = _values
    fun set(value: String, present: Boolean = true) {
        _values.value = if (present) _values.value + value else _values.value - value
        prefs.edit { putStringSet(setting.key, _values.value) }
    }
    fun reload() { _values.value = stored() }
    private fun stored() = prefs.getStringSet(setting.key, null).orEmpty().toSet()
}

private fun SharedPreferences.long(key: String) = object : kotlin.properties.ReadWriteProperty<Any, Long> {
    override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = getLong(key, 0)
    override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Long) = edit { putLong(key, value) }
}
