package com.influentcoder.expenses

import android.app.Application
import android.content.Context
import com.influentcoder.expenses.data.ExpenseDb
import com.influentcoder.expenses.data.Prefs
import com.influentcoder.expenses.data.Repo
import com.influentcoder.expenses.mcp.McpService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val prefs by lazy { Prefs(this) }
    val repo by lazy { Repo(ExpenseDb.open(this).dao(), prefs, scope) }

    override fun onCreate() {
        super.onCreate()
        repo // Start loading before the first screen asks for it.
        McpService.createChannel(this)
        scope.launch { PriceAlerts(this@App, repo).run() }
    }
}

val Context.app: App get() = applicationContext as App
