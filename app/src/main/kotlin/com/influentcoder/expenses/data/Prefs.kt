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

class Prefs(context: Context) {
    private val app = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Separate file so that it can be kept out of backups. */
    private val mcp = context.getSharedPreferences("mcp", Context.MODE_PRIVATE)

    private val _home = MutableStateFlow(app.getString("home", null) ?: localeCurrency())
    val home: StateFlow<String> = _home
    fun setHome(code: String) {
        app.edit { putString("home", code) }
        _home.value = code
    }

    var lastAccount: Long by app.long("lastAccount")
    var ratesFetchedAt: Long by app.long("ratesFetchedAt")

    /** [Recurring.key]s the user doesn't take for a subscription, and [Recurring.changeKey]s they have seen or were notified of. */
    val notRecurring = StringSet(app, "notRecurring")
    val seenPrices = StringSet(app, "seenPrices")
    val notifiedPrices = StringSet(app, "notifiedPrices")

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

    private fun newToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        mcp.edit { putString("token", token) }
        return token
    }

    private fun localeCurrency(): String =
        runCatching { Currency.getInstance(Locale.getDefault()).currencyCode }.getOrNull()?.takeIf(Money::isValid) ?: "EUR"
}

class StringSet(private val prefs: SharedPreferences, private val key: String) {
    private val _values = MutableStateFlow(prefs.getStringSet(key, null).orEmpty().toSet())
    val values: StateFlow<Set<String>> = _values
    fun set(value: String, present: Boolean = true) {
        _values.value = if (present) _values.value + value else _values.value - value
        prefs.edit { putStringSet(key, _values.value) }
    }
}

private fun SharedPreferences.long(key: String) = object : kotlin.properties.ReadWriteProperty<Any, Long> {
    override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = getLong(key, 0)
    override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Long) = edit { putLong(key, value) }
}
