package com.influentcoder.expenses.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.influentcoder.expenses.R
import com.influentcoder.expenses.app
import com.influentcoder.expenses.ui.MainActivity
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Backs up once a day, also if the app isn't opened. It runs more often than that, so that a missed run is made up for. */
class BackupJob : JobService() {
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = app.scope.launch {
            try { run(applicationContext) } finally { jobFinished(params, false) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }

    companion object {
        private const val DAILY = 1
        private const val WHEN_ONLINE = 2
        private const val CHANNEL = "backups"

        suspend fun run(context: Context) {
            val offline = context.app.backups.runDue { where, text -> notify(context, where.ordinal, "${where.label} backup", text) }
            if (offline) schedule(context, WHEN_ONLINE) { setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY) }
        }

        /** Call after switching a place on or off, and when the app starts. */
        fun schedule(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (context.app.backups.status.value.none { it.value.on }) { jobs.cancel(DAILY); jobs.cancel(WHEN_ONLINE) }
            else if (jobs.getPendingJob(DAILY) == null) schedule(context, DAILY) { setPeriodic(TimeUnit.HOURS.toMillis(8)) }
        }

        private fun schedule(context: Context, id: Int, how: JobInfo.Builder.() -> Unit) {
            context.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(id, ComponentName(context, BackupJob::class.java)).setPersisted(true).apply(how).build())
        }

        fun askToConfirm(context: Context) = notify(context, 10, "Restore a backup?", "Your AI assistant prepared one. Nothing changes until you confirm")

        private fun notify(context: Context, id: Int, title: String, text: String) {
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) return
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.backup_channel), NotificationManager.IMPORTANCE_DEFAULT))
            val open = Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_BACKUP)
            val notification = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_tile).setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).setOnlyAlertOnce(true).setContentIntent(PendingIntent.getActivity(context, 2, open, PendingIntent.FLAG_IMMUTABLE)).build()
            try { manager.notify("backup", id, notification) } catch (_: SecurityException) { }
        }
    }
}
