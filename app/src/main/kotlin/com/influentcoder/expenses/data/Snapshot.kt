package com.influentcoder.expenses.data

import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What an import can change about a transaction, as text, to be able to undo it. */
object Snapshot {
    private class Field(val name: String, val get: (Txn) -> Any?, val set: (Txn, String?) -> Txn)

    private val fields = listOf(
        Field("kind", { it.kind }) { t, s -> t.copy(kind = Kind.valueOf(s!!)) },
        Field("date", { it.date }) { t, s -> t.copy(date = LocalDate.parse(s!!)) },
        Field("accountId", { it.accountId }) { t, s -> t.copy(accountId = s!!.toLong()) },
        Field("amount", { it.amount }) { t, s -> t.copy(amount = s!!.toLong()) },
        Field("categoryId", { it.categoryId }) { t, s -> t.copy(categoryId = s?.toLong()) },
        Field("payeeId", { it.payeeId }) { t, s -> t.copy(payeeId = s?.toLong()) },
        Field("toAccountId", { it.toAccountId }) { t, s -> t.copy(toAccountId = s?.toLong()) },
        Field("toAmount", { it.toAmount }) { t, s -> t.copy(toAmount = s?.toLong()) },
        Field("origAmount", { it.origAmount }) { t, s -> t.copy(origAmount = s?.toLong()) },
        Field("origCurrency", { it.origCurrency }) { t, s -> t.copy(origCurrency = s) },
        Field("fee", { it.fee }) { t, s -> t.copy(fee = s?.toLong()) },
        Field("autoCategory", { it.autoCategory }) { t, s -> t.copy(autoCategory = s.toBoolean()) },
        Field("note", { it.note }) { t, s -> t.copy(note = s!!) },
        Field("awaiting", { it.awaiting }) { t, s -> t.copy(awaiting = s.toBoolean()) },
        Field("personId", { it.personId }) { t, s -> t.copy(personId = s?.toLong()) },
        Field("cardId", { it.cardId }) { t, s -> t.copy(cardId = s?.toLong()) },
        Field("pending", { it.pending }) { t, s -> t.copy(pending = s.toBoolean()) },
        Field("externalRef", { it.externalRef }) { t, s -> t.copy(externalRef = s) },
        Field("toExternalRef", { it.toExternalRef }) { t, s -> t.copy(toExternalRef = s) },
    )

    fun of(t: Txn): String = buildJsonObject { fields.forEach { f -> put(f.name, f.get(t)?.let { JsonPrimitive(it.toString()) } ?: JsonNull) } }.toString()

    /** [now] with what changed between [old] and [new] put back, except for what was edited since. */
    fun revert(now: Txn, old: String, new: String): Txn {
        val before = parse(old)
        val after = parse(new)
        return fields.fold(now) { t, f -> if (f.name in before && f.get(now)?.toString() == after[f.name]) f.set(t, before[f.name]) else t }
    }

    fun differs(now: Txn, new: String): Boolean = parse(new).let { after -> fields.any { it.name in after && it.get(now)?.toString() != after[it.name] } }

    private fun parse(s: String): Map<String, String?> = Json.parseToJsonElement(s).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull }
}
