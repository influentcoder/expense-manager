package com.influentcoder.expenses.data

import androidx.room3.ColumnInfo
import androidx.room3.Embedded
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import androidx.room3.ColumnTypeConverter
import java.time.LocalDate

enum class Kind { EXPENSE, INCOME, TRANSFER }

@Entity(tableName = "account")
data class Account(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val currency: String,
    /** Balance before the first recorded transaction, in minor units. */
    val opening: Long = 0,
    @ColumnInfo(defaultValue = "0") val archived: Boolean = false,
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

@Entity(
    tableName = "txn",
    foreignKeys = [
        ForeignKey(Account::class, ["id"], ["accountId"]),
        ForeignKey(Account::class, ["id"], ["toAccountId"]),
        ForeignKey(Category::class, ["id"], ["categoryId"]),
        ForeignKey(Payee::class, ["id"], ["payeeId"]),
    ],
    indices = [Index("date"), Index("accountId"), Index("toAccountId"), Index("categoryId"), Index("payeeId")],
)
data class Txn(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: Kind,
    val date: LocalDate,
    val accountId: Long,
    /** Always positive, in minor units of the account's currency. */
    val amount: Long,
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
)

/** Units of [currency] per 1 EUR on [day]. History is kept so past totals don't drift. */
@Entity(tableName = "rate", primaryKeys = ["currency", "day"])
data class Rate(val currency: String, val day: LocalDate, val perEur: Double)

class Converters {
    // ISO strings sort chronologically and work with SQLite's own date functions.
    @ColumnTypeConverter fun toDate(s: String?): LocalDate? = s?.let(LocalDate::parse)
    @ColumnTypeConverter fun fromDate(d: LocalDate?): String? = d?.toString()
}
