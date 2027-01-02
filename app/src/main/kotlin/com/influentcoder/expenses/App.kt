package com.influentcoder.expenses

import android.app.Application
import android.content.Context
import com.influentcoder.expenses.backup.BackupException
import com.influentcoder.expenses.backup.BackupJob
import com.influentcoder.expenses.backup.Backups
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Prefs
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.mcp.McpService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val prefs by lazy { Prefs(this) }
    private val db by lazy {
        Backups.keepBeforeUpgrade(this)
        ExpenseDb.open(this)
    }
    val repo by lazy { Repo(db.dao(), prefs, scope) }
    val backups by lazy { Backups(this, db, repo) }

    override fun onCreate() {
        super.onCreate()
        repo // Start loading before the first screen asks for it.
        McpService.createChannel(this)
        scope.launch { PriceAlerts(this@App, repo).run() }
        scope.launch {
            repo.currentBook() // Any upgrade of the database is done then.
            delay(10_000)
            try { backups.tidyUp() } catch (_: BackupException) { } // What was put aside stays, for the next time.
            BackupJob.schedule(this@App)
            BackupJob.run(this@App)
        }
    }
}

val Context.app: App get() = applicationContext as App
