package com.influentcoder.expenses.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.influentcoder.expenses.BuildConfig
import com.influentcoder.expenses.R
import com.influentcoder.expenses.app
import com.influentcoder.expenses.backup.BackupJob
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Rates
import com.influentcoder.expenses.ui.MainActivity
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Hosts the MCP server. A foreground service, because Android would otherwise freeze the app
 * as soon as the user switches to the terminal, just when the server is needed.
 */
class McpService : Service() {
    private var server: HttpServer? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, 1, notification(), type)
        if (server == null) {
            try {
                val handler = McpHandler(Tools(app.repo, getDatabasePath(ExpenseDb.NAME), app.backups) { BackupJob.askToConfirm(this) }, BuildConfig.VERSION_NAME) { app.prefs.mcpToken.value }
                server = HttpServer(PORT) { request ->
                    handler.handle(request).also {
                        // The app itself may not be opened for days, so keep exchange rates current from here too.
                        if (it.status == 200) app.scope.launch { Rates.refreshIfStale(app.repo) }
                    }
                }
                _status.value = Status.Running
            } catch (e: IOException) {
                _status.value = Status.Failed(e.message ?: "Could not open port $PORT")
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.close()
        if (_status.value == Status.Running) _status.value = Status.Stopped
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_tile)
        .setContentTitle(getString(R.string.mcp_running))
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .setOngoing(true)
        .setSilent(true)
        .build()

    sealed interface Status {
        data object Stopped : Status
        data object Running : Status
        data class Failed(val reason: String) : Status
    }

    companion object {
        const val PORT = 8765
        const val URL = "http://127.0.0.1:$PORT/mcp"
        private const val CHANNEL = "mcp"

        private val _status = MutableStateFlow<Status>(Status.Stopped)
        val status: StateFlow<Status> = _status

        fun createChannel(context: Context) {
            val channel = NotificationChannel(CHANNEL, context.getString(R.string.mcp_channel), NotificationManager.IMPORTANCE_MIN)
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        fun setEnabled(context: Context, on: Boolean) {
            context.app.prefs.setMcpEnabled(on)
            val intent = Intent(context, McpService::class.java)
            if (on) ContextCompat.startForegroundService(context, intent) else context.stopService(intent)
        }

        fun startIfEnabled(context: Context) {
            if (context.app.prefs.mcpEnabled.value) setEnabled(context, true)
        }
    }
}

/** Brings the server back after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) McpService.startIfEnabled(context)
    }
}
