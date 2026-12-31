package com.influentcoder.expenses.data

import androidx.room3.ColumnInfo
import androidx.room3.Embedded
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import androidx.room3.ColumnTypeConverter
import java.time.LocalDate

/** A reimbursement is money that comes back for something spent: it has an expense category and reduces spending. */
enum class Kind { EXPENSE, INCOME, TRANSFER, REIMBURSEMENT }

enum class AccountType { REGULAR, CREDIT_CARD }

@Entity(tableName = "account")
data class Account(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val currency: String,
    /** Balance at the start of [openingDate], in minor units. */
    val opening: Long = 0,
    @ColumnInfo(defaultValue = "0") val archived: Boolean = false,
    /** Null while unknown. What happened before this day may be part of [opening] already. */
    val openingDate: LocalDate? = null,
    @ColumnInfo(defaultValue = "REGULAR") val type: AccountType = AccountType.REGULAR,
    /** Credit cards only: the days of the month on which the statement is made up and by which it has to be paid. In a shorter month, its last day. */
    val statementDay: Int? = null,
    val dueDay: Int? = null,
)

/** What the bank says the balance was at the end of [date], to compare the ledger with. */
@Entity(
    tableName = "checkpoint",
    foreignKeys = [ForeignKey(Account::class, ["id"], ["accountId"])],
    indices = [Index("accountId", "date", unique = true)],
)
data class Checkpoint(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val date: LocalDate,
    /** Without what was pending; negative if money was owed. */
    val balance: Long,
)

data class AccountBalance(@Embedded val account: Account, val balance: Long)

/** Two levels: [parentId] is null for a top-level category. */
@Entity(
    tableName = "category",
    foreignKeys = [ForeignKey(Category::class, ["id"], ["parentId"])],
    indices = [Index("parentId")],
)
data class Category(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val parentId: Long? = null,
    val name: String,
    val emoji: String,
    val income: Boolean = false,
    @ColumnInfo(defaultValue = "0") val archived: Boolean = false,
)

/** Whoever is on the other side: a shop, a landlord, an employer. */
@Entity(tableName = "payee", indices = [Index("name", unique = true)])
data class Payee(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val name: String,
)

/** The category ids are the ones last used with this payee. */
data class PayeeInfo(@Embedded val payee: Payee, val uses: Int, val expenseCategoryId: Long?, val incomeCategoryId: Long?)

/** Someone other than the user who spends or earns. The user has no row: wherever a person is optional, null is them. */
@Entity(tableName = "person", indices = [Index("name", unique = true)])
data class Person(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val name: String,
)

/** A payment card. The money is in its account, which several cards can share; a card has no balance of its own. */
@Entity(
    tableName = "card",
    foreignKeys = [ForeignKey(Account::class, ["id"], ["accountId"]), ForeignKey(Person::class, ["id"], ["personId"])],
    indices = [Index("accountId"), Index("personId")],
)
data class Card(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    /** Whoever carries it; null for the user. */
    val personId: Long? = null,
    val label: String,
    /** The last four digits, or empty. Never more of the number. */
    val last4: String = "",
    @ColumnInfo(defaultValue = "0") val archived: Boolean = false,
)

@Entity(
    tableName = "txn",
    foreignKeys = [
        ForeignKey(Account::class, ["id"], ["accountId"]),
        ForeignKey(Account::class, ["id"], ["toAccountId"]),
        ForeignKey(Category::class, ["id"], ["categoryId"]),
        ForeignKey(Payee::class, ["id"], ["payeeId"]),
        ForeignKey(Person::class, ["id"], ["personId"]),
        ForeignKey(Card::class, ["id"], ["cardId"]),
        ForeignKey(Trip::class, ["id"], ["tripId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("date"), Index("accountId"), Index("toAccountId"), Index("categoryId"), Index("payeeId"), Index("personId"), Index("cardId"), Index("tripId"),
        Index("accountId", "externalRef", unique = true), Index("toAccountId", "toExternalRef", unique = true)],
)
data class Txn(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: Kind,
    val date: LocalDate,
    val accountId: Long,
    /** Always positive, in minor units of the account's currency. */
    val amount: Long,
    /** On a transfer, the category of its [fee]. On an expense that is split, that of the first [Split]. */
    val categoryId: Long? = null,
    val payeeId: Long? = null,
    /** Transfers only: destination, and the amount that arrives there in its currency. */
    val toAccountId: Long? = null,
    val toAmount: Long? = null,
    /** Set when the purchase was made in a currency other than the account's. */
    val origAmount: Long? = null,
    val origCurrency: String? = null,
    val note: String = "",
    /** True when created by an AI tool. */
    @ColumnInfo(defaultValue = "0") val viaAi: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    /** Expenses only: someone is expected to pay this back. Stays set once they have. */
    @ColumnInfo(defaultValue = "0") val awaiting: Boolean = false,
    /** Who spent or received it; null for the user. Comes from the card, but is kept here, as it can be someone else. */
    val personId: Long? = null,
    /** A card of the account [accountId]. */
    val cardId: Long? = null,
    /** The bank has announced it, but not booked it yet; the amount may still change. */
    @ColumnInfo(defaultValue = "0") val pending: Boolean = false,
    /** The bank's own id for it in [accountId], if known; unique in that account. */
    val externalRef: String? = null,
    /** Transfers only: the same in [toAccountId], as each bank has its own. */
    val toExternalRef: String? = null,
    /** The app worked out the category, from a rule or the payee. False if someone chose it, or for all that is known did: then no rule may change it. */
    @ColumnInfo(defaultValue = "0") val autoCategory: Boolean = false,
    /** Transfers only: the part of [amount] that was charged for it and doesn't arrive. It counts as spending. */
    val fee: Long? = null,
    val tripId: Long? = null,
) {
    /** In the currency of the purchase. */
    val paid: Long get() = origAmount ?: amount

    fun refOn(account: Long): String? = if (accountId == account) externalRef else if (toAccountId == account) toExternalRef else null

    /** What this adds to the balance of an account, in its currency; null if it isn't involved. */
    fun effectOn(account: Long): Long? = when {
        accountId == account -> when (kind) {
            Kind.INCOME, Kind.REIMBURSEMENT -> amount
            Kind.EXPENSE, Kind.TRANSFER -> -amount
        }
        toAccountId == account -> toAmount
        else -> null
    }
}

/** A holiday or the like. With both dates, new entries of those days are part of it unless told otherwise. */
@Entity(tableName = "trip", indices = [Index("name", unique = true)])
data class Trip(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val name: String,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
)

/** A part of an expense, for a category and a person of its own. There are none, or at least two that add up to [Txn.paid]. */
@Entity(
    tableName = "split",
    primaryKeys = ["txnId", "position"],
    foreignKeys = [
        ForeignKey(Txn::class, ["id"], ["txnId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Category::class, ["id"], ["categoryId"]),
        ForeignKey(Person::class, ["id"], ["personId"]),
    ],
    indices = [Index("categoryId"), Index("personId")],
)
data class Split(
    val txnId: Long = 0,
    val position: Int = 0,
    /** In the currency of the purchase, so that it holds whatever the bank makes of that. */
    val amount: Long,
    val categoryId: Long? = null,
    /** Whom it was for; null for the user. */
    val personId: Long? = null,
)

/** The part of a reimbursement that pays back a given expense. */
@Entity(
    tableName = "reimbursement",
    primaryKeys = ["reimbursementId", "expenseId"],
    foreignKeys = [
        ForeignKey(Txn::class, ["id"], ["reimbursementId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Txn::class, ["id"], ["expenseId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("expenseId")],
)
data class Offset(
    val reimbursementId: Long,
    val expenseId: Long,
    /** In the currency of the account the money came into. */
    val received: Long,
    /** What it takes off the expense, in the currency of the expense's account. The same as [received] if that is the same one. */
    val amount: Long,
)

/** One run of importing a statement, which can be undone as a whole. */
@Entity(tableName = "import_batch", foreignKeys = [ForeignKey(Account::class, ["id"], ["accountId"])], indices = [Index("accountId")])
data class ImportBatch(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * A row of a bank statement, as printed, and the transaction it became. It keeps a statement from being imported twice,
 * and teaches the app which payee is behind the bank's wording. A transfer has one in each account, and what was pending
 * at first has one for that and one for when it was posted.
 */
@Entity(
    tableName = "bank_line",
    foreignKeys = [
        ForeignKey(Account::class, ["id"], ["accountId"]),
        ForeignKey(Txn::class, ["id"], ["txnId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(ImportBatch::class, ["id"], ["batchId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("accountId"), Index("txnId"), Index("batchId")],
)
data class BankLine(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val txnId: Long,
    val date: LocalDate,
    /** Negative when money left the account. */
    val amount: Long,
    val text: String,
    val externalRef: String? = null,
    @ColumnInfo(defaultValue = "0") val pending: Boolean = false,
    /** Null for what was imported before batches existed. */
    val batchId: Long? = null,
    /** [Snapshot]s of the transaction before and after the import; [oldTxn] is null if the import created it. */
    val oldTxn: String? = null,
    val newTxn: String? = null,
)

/** What to make of imported rows whose text has the words of [text]. See [Rules]. */
@Entity(
    tableName = "rule",
    foreignKeys = [
        ForeignKey(Account::class, ["id"], ["accountId"]),
        ForeignKey(Account::class, ["id"], ["otherAccountId"]),
        ForeignKey(Payee::class, ["id"], ["payeeId"]),
        ForeignKey(Category::class, ["id"], ["categoryId"]),
        ForeignKey(Person::class, ["id"], ["personId"]),
    ],
    indices = [Index("accountId"), Index("otherAccountId"), Index("payeeId"), Index("categoryId"), Index("personId")],
)
data class Rule(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
    /** Only for this account; null for any. */
    val accountId: Long? = null,
    /** Only for money that comes in, or only for money that goes out; null for both. */
    val moneyIn: Boolean? = null,
    /** From here on, what it sets. Null leaves it open. */
    val payeeId: Long? = null,
    val categoryId: Long? = null,
    val kind: Kind? = null,
    /** Transfers only: the account at the other end. */
    val otherAccountId: Long? = null,
    /** Whether it sets the person, as a [personId] of null is the user. */
    @ColumnInfo(defaultValue = "0") val setsPerson: Boolean = false,
    val personId: Long? = null,
)

/** Units of [currency] per 1 EUR on [day]. History is kept so past totals don't drift. */
@Entity(tableName = "rate", primaryKeys = ["currency", "day"])
data class Rate(val currency: String, val day: LocalDate, val perEur: Double)

class Converters {
    // ISO strings sort chronologically and work with SQLite's own date functions.
    @ColumnTypeConverter fun toDate(s: String?): LocalDate? = s?.let(LocalDate::parse)
    @ColumnTypeConverter fun fromDate(d: LocalDate?): String? = d?.toString()
}
