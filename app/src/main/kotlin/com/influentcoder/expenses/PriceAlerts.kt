package com.influentcoder.expenses

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.influentcoder.expenses.data.Recurring
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.ui.MainActivity
import com.influentcoder.expenses.ui.news
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce

/** Notifies of subscriptions that got a new price, once each. They may come in through an AI client, with the app closed. */
class PriceAlerts(private val context: Context, private val repo: Repo) {
    private val manager = NotificationManagerCompat.from(context)

    @OptIn(FlowPreview::class)
    suspend fun run() {
        delay(5_000) // Nothing to hurry for while the app opens.
        repo.newPrices().debounce(2_000).collect { all -> all.forEach(::show) }
    }

    fun show(r: Recurring) {
        val key = r.changeKey ?: return
        val told = repo.prefs.notifiedPrices
        if (key in told.values.value || !manager.areNotificationsEnabled()) return
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.prices_channel), NotificationManager.IMPORTANCE_DEFAULT)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val open = Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_RECURRING)
        val notification = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_tile).setContentTitle(r.name).setContentText(r.news()).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_IMMUTABLE)).build()
        try { manager.notify(key.hashCode(), notification) } catch (_: SecurityException) { return }
        told.set(key)
    }

    private companion object { const val CHANNEL = "prices" }
}
