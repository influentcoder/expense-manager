package com.influentcoder.expenses.data

import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Daily reference rates from frankfurter.dev: free, no key. The request carries nothing about the user. */
object Rates {
    private const val URL = "https://api.frankfurter.dev/v2/rates?base=EUR"
    private const val DAY = 24 * 60 * 60 * 1000L

    suspend fun refreshIfStale(repo: Repo) {
        if (System.currentTimeMillis() - repo.prefs.ratesFetchedAt > DAY / 2) refresh(repo)
    }

    /** False when offline; the last known rates then stay in use. */
    suspend fun refresh(repo: Repo): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL(URL).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            val rates = parse(c.inputStream.use { it.readBytes().decodeToString() }, LocalDate.now())
            check(rates.isNotEmpty())
            repo.putRates(rates)
            repo.prefs.ratesFetchedAt = System.currentTimeMillis()
        }.isSuccess
    }

    fun parse(json: String, today: LocalDate): List<Rate> = Json.parseToJsonElement(json).jsonArray.mapNotNull {
        val o = it.jsonObject
        val code = o.getValue("quote").jsonPrimitive.content
        val rate = o.getValue("rate").jsonPrimitive.content.toDouble()
        if (Money.isValid(code) && rate > 0) Rate(code, today, rate) else null
    }
}
