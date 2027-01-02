package com.influentcoder.expenses.mcp

import com.influentcoder.expenses.backup.BackupException
import com.influentcoder.expenses.backup.Backups
import com.influentcoder.expenses.backup.Comparison
import com.influentcoder.expenses.backup.Prepared
import com.influentcoder.expenses.backup.Where
import com.influentcoder.expenses.data.Money
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** An AI client can make and check backups. It can't delete one, and restoring one takes the user's yes on the phone. */
class BackupTools(private val backups: Backups, private val askToConfirm: () -> Unit) {
    val all = listOf(
        Tool(
            "create_backup",
            "Back up everything now to the places the user has switched on, Google Drive and/or a folder. Each backup is read back before it counts as done. " +
                "Worth doing before a large change, such as a bulk update.",
            """{"type":"object","properties":{"to":{"type":"string","enum":["drive","folder"],"description":"Only this place; default all that are switched on"}},"additionalProperties":false}""",
            readOnly = false,
        ) { create(it.str("to")) },
        Tool(
            "list_backups",
            "How daily backups are doing and which backups there are, newest first. Those on `phone` are copies the app made before a restore or an upgrade.",
            """{"type":"object","additionalProperties":false}""",
            readOnly = true,
        ) { list() },
        Tool(
            "check_backup",
            "Check that a backup is whole and can be restored with this version of the app, and compare it with the current data. Changes nothing.",
            """{"type":"object","properties":{"backup":{"type":"string","description":"`backup` from list_backups"}},"required":["backup"],"additionalProperties":false}""",
            readOnly = true,
        ) { a -> prepare(a.need("backup")).let { p -> try { p.json() } finally { p.staged.close() } } },
        Tool(
            "prepare_restore",
            "Get a backup ready to replace everything in the app, and ask the user to confirm it on the phone. Nothing changes until they do, so tell them what " +
                "would be lost and that the app is waiting for them. A backup is restored as a whole; it isn't merged with the current data.",
            """{"type":"object","properties":{"backup":{"type":"string","description":"`backup` from list_backups"}},"required":["backup"],"additionalProperties":false}""",
            readOnly = false,
        ) { a ->
            val p = prepare(a.need("backup"))
            val answer = p.json()
            backups.propose(p)
            askToConfirm()
            buildJsonObject { put("waiting_for_confirmation", true); put("confirm_in", "the app, under Settings > Backup"); answer.forEach { (k, v) -> put(k, v) } }
        },
    )

    private suspend fun prepare(ref: String): Prepared = backups.find(ref).let { (where, stored) -> backups.prepare(where, stored, byAi = true) }

    private suspend fun create(to: String?): JsonObject {
        val on = backups.status.value.filterValues { it.on }.keys
        val places = if (to == null) on else on.filter { it.key == to }
        require(places.isNotEmpty()) { "${if (to == null) "Backups are" else "Backup to $to is"} not switched on. The user can do that in the app, under Settings > Backup" }
        val results = places.map { where -> where to runCatching { backups.backUp(where) }.onFailure { if (it !is IllegalArgumentException) throw it } }
        results.singleOrNull()?.second?.exceptionOrNull()?.let { throw it }
        return buildJsonObject {
            putJsonArray("results") {
                results.forEach { (where, result) ->
                    addJsonObject {
                        put("place", where.key)
                        when (val o = result.getOrNull()) {
                            is Backups.Outcome.Saved -> {
                                put("status", "saved"); put("backup", "${where.key}/${o.name}"); put("transactions", o.transactions)
                                o.shrunkFrom?.let { put("warning", "The backup before had $it transactions. Ask the user whether that many were meant to go; older backups are kept") }
                            }
                            is Backups.Outcome.Unchanged -> { put("status", "unchanged"); put("same_as_backup_of", o.since.toString()) }
                            null -> { put("status", "failed"); put("error", result.exceptionOrNull()?.message) }
                        }
                    }
                }
            }
        }
    }

    private suspend fun list(): JsonObject = buildJsonObject {
        val status = backups.status.value
        putJsonArray("places") {
            Where.entries.forEach { where ->
                val s = status[where]
                if (s != null && !s.on) addJsonObject { put("place", where.key); put("daily", false) }
                else {
                    val found = try { Result.success(backups.list(where)) } catch (e: BackupException) { Result.failure(e) } catch (e: com.influentcoder.expenses.backup.OfflineException) { Result.failure(e) }
                    addJsonObject {
                        put("place", where.key)
                        if (s != null) { put("daily", true); if (s.lastOk > 0) put("up_to_date_at", Instant.ofEpochMilli(s.lastOk).toString()); s.error?.let { put("last_error", it) } }
                        found.onFailure { put("error", it.message) }.onSuccess { all ->
                            putJsonArray("backups") { all.take(60).forEach { b -> addJsonObject { put("backup", "${where.key}/${b.name}"); put("made", b.name.created.toString()); put("phone", b.name.model); put("bytes", b.size) } } }
                            if (all.size > 60) put("older_ones_not_listed", all.size - 60)
                        }
                    }
                }
            }
        }
    }

    private fun Prepared.json() = buildJsonObject {
        put("can_be_restored", true)
        put("made", staged.manifest.created.toString()); put("phone", staged.manifest.device); put("app_version", staged.manifest.app)
        put("transactions", comparison.then); comparison.newest?.let { put("newest_transaction", it) }
        difference(comparison)
    }

    private fun JsonObjectBuilder.difference(c: Comparison) {
        put("compared_with_now", buildJsonObject {
            put("transactions_now", c.now); put("would_be_lost", c.lost); put("would_come_back", c.returned); put("would_change", c.changed)
            putJsonArray("balances") {
                c.balances.forEach { (name, then, now) ->
                    val currency = c.currencies.getValue(name)
                    addJsonObject { put("account", name); put("currency", currency); then?.let { put("in_backup", Money.toDecimal(it, currency).toPlainString()) }; now?.let { put("now", Money.toDecimal(it, currency).toPlainString()) } }
                }
            }
        })
    }
}
