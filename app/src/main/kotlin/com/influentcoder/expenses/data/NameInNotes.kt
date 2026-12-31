package com.influentcoder.expenses.data

/** Transactions with a note ending in the same name in brackets, such as "Shoes (Anna)": how people were told apart before the app knew them. */
class NameInNotes(val name: String, val txns: List<Txn>) {
    /** Brackets hold other things too, like "(2)" or "(birthday)". */
    val looksLikeName: Boolean get() = name.first().isUpperCase() && name.none(Char::isDigit) && name.split(' ').size <= 3

    companion object {
        private val suffix = Regex("""\s*\(\s*([^()]*[^()\s])\s*\)\s*$""")

        /** Leaves out transactions that belong to someone already. */
        fun find(txns: List<Txn>): List<NameInNotes> = txns.filter { it.personId == null }
            .mapNotNull { t -> suffix.find(t.note)?.let { it.groupValues[1].replace(Regex("\\s+"), " ") to t } }
            .groupBy { (name, _) -> name.lowercase() }.values
            .map { list -> NameInNotes(list.groupingBy { it.first }.eachCount().maxBy { it.value }.key, list.map { it.second }) }
            .sortedWith(compareBy({ !it.looksLikeName }, { -it.txns.size }))

        fun strip(note: String): String = suffix.replace(note, "")
    }
}
