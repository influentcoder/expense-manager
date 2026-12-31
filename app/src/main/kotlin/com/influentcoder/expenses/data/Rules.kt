package com.influentcoder.expenses.data

import java.text.Normalizer

/** A rule to save, with its payee by name: null leaves the rule's payee as it is, empty means none. */
class RuleDraft(val rule: Rule, val payee: String? = null)

/** What a rule does to a past transaction. The payee of [new] is only right if it exists already, so [payee] has its name. */
class RuleChange(val old: Txn, val new: Txn, val payee: String?)

/** What saving a rule would do to past transactions. [kept] match too, but have another category that was set by hand. */
class RuleEffect(val changes: List<RuleChange>, val kept: List<Txn>)

/** A rule that was saved, and what is needed to take it back. */
class RuleSaved(val id: Long, val previous: Rule?, val before: List<Txn>, val newPayee: Long?)

/**
 * The only place that decides what a rule matches and what it changes. One rule at most applies to a transaction: the
 * one with the longest text, then one for a certain account or direction, then the newest.
 */
class Rules(private val book: Book, rules: List<Rule> = book.rules) {
    private val ordered = rules.map { it to words(it.text).joinToString(" ") }
        .sortedWith(compareBy({ -it.second.length }, { it.first.accountId == null }, { it.first.moneyIn == null }, { -it.first.id }))

    fun find(texts: List<String>, accountId: Long, moneyIn: Boolean): Rule? {
        if (ordered.isEmpty()) return null
        val searched = texts.flatMap { t -> words(t).let { all -> listOf(all, withoutNumbers(all)) } }.map { " ${it.joinToString(" ")} " }
        return ordered.find { (r, text) ->
            (r.accountId == null || r.accountId == accountId) && (r.moneyIn == null || r.moneyIn == moneyIn) && searched.any { " $text " in it }
        }?.first
    }

    /** Fills in what the row leaves open. What was given for this very row counts more than a rule. */
    fun fill(row: StatementRow, accountId: Long): StatementRow {
        if (row.otherAccountId != null) return row
        val rule = find(listOf(row.text), accountId, row.amount > 0) ?: return row
        val payee = book.payee(rule.payeeId)?.name
        val given = row.payee?.trim()?.ifEmpty { null }
        // Another payee than the rule's: this row is something else.
        if (given != null && payee != null && !given.equals(payee, true)) return row
        val person = row.person ?: if (rule.setsPerson) StatementRow.Who(rule.personId) else null
        if (rule.kind == Kind.TRANSFER) {
            if (rule.otherAccountId == accountId || given != null || row.categoryId != null || row.reimbursement) return row
            return row.copy(otherAccountId = rule.otherAccountId, person = person, rule = rule)
        }
        return row.copy(payee = given ?: payee, reimbursement = row.reimbursement || rule.kind == Kind.REIMBURSEMENT, person = person, rule = rule)
    }

    /** What [rule] changes about past transactions, given the bank's text of those that were on a statement. */
    fun effect(rule: Rule, payeeName: String?, txns: List<Txn>, lines: Map<Long, List<String>>, tied: Set<Long>): RuleEffect {
        // A past transfer may be there from the other account's side already, and would then count twice.
        if (rule.kind == Kind.TRANSFER) return RuleEffect(emptyList(), emptyList())
        val category = book.category(rule.categoryId)?.takeIf { !it.archived }
        val changes = ArrayList<RuleChange>()
        val kept = ArrayList<Txn>()
        txns.forEach { t ->
            if (t.kind == Kind.TRANSFER) return@forEach
            val payee = book.payee(t.payeeId)?.name
            val printed = lines[t.id].orEmpty()
            if (find(printed.ifEmpty { listOf(t.note) } + listOfNotNull(payee), t.accountId, t.kind != Kind.EXPENSE) !== rule) return@forEach
            val free = t.categoryId == null || t.autoCategory
            // Another type needs another category, so one that was set by hand keeps the type too.
            var new = if (rule.kind != null && rule.kind != t.kind && free && t.id !in tied) t.copy(kind = rule.kind, categoryId = null) else t
            if (free) {
                if (category != null && category.income == (new.kind == Kind.INCOME)) new = new.copy(categoryId = category.id, autoCategory = true)
            } else if ((category != null && t.categoryId != category.id) || (rule.kind != null && rule.kind != t.kind)) kept += t
            if (rule.setsPerson && t.personId == null) new = new.copy(personId = rule.personId)
            val renamed = payeeName != null && payeeName != payee
            // The bank's text was only the note for want of a payee, and is kept with the statement.
            if (renamed && t.note.trim() in printed) new = new.copy(note = "")
            if (renamed) new = new.copy(payeeId = book.payee(payeeName)?.payee?.id)
            val same = new.copy(autoCategory = t.autoCategory) == t && !renamed
            if (!same) changes += RuleChange(t, new, if (renamed) payeeName else payee)
        }
        return RuleEffect(changes, kept)
    }

    companion object {
        private val marks = Regex("\\p{M}+")
        private val separators = Regex("[^\\p{L}\\p{N}]+")

        /** The words of a bank's text, without case, accents and punctuation. */
        fun words(text: String): List<String> =
            marks.replace(Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD), "").split(separators).filter { it.isNotEmpty() }

        /** Leaves out what looks like a reference number, which is another one each time. */
        fun withoutNumbers(words: List<String>): List<String> = words.filter { w -> w.length <= 3 || w.none(Char::isDigit) }.ifEmpty { words }

        /** The part of a bank's text that a rule should look for. */
        fun textFor(printed: String): String =
            withoutNumbers(Normalizer.normalize(printed, Normalizer.Form.NFC).split(separators).filter { it.isNotEmpty() }).joinToString(" ")

        fun sameScope(a: Rule, b: Rule) = a.accountId == b.accountId && a.moneyIn == b.moneyIn && words(a.text) == words(b.text)
    }
}
