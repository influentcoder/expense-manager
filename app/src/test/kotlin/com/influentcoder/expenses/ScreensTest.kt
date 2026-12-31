package com.influentcoder.expenses

import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.captureRoboImage
import com.influentcoder.expenses.data.Card
import com.influentcoder.expenses.data.Checkpoint
import com.influentcoder.expenses.data.Kind
import com.influentcoder.expenses.data.StatementRow
import com.influentcoder.expenses.data.Rule as LedgerRule
import com.influentcoder.expenses.data.RuleDraft
import com.influentcoder.expenses.data.Txn
import com.influentcoder.expenses.ui.ExpensesTheme
import com.influentcoder.expenses.ui.Main
import com.influentcoder.expenses.ui.MainViewModel
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Drives the real screens over a real database. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ScreensTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var vm: MainViewModel

    @Before fun setUp() {
        vm = MainViewModel(RuntimeEnvironment.getApplication().app.repo)
        runBlocking { vm.repo.fixture() }
    }

    private fun show(dark: Boolean = false) {
        compose.setContent { ExpensesTheme(dark, dynamic = false) { Surface { Main(vm) } } }
        await("Bank")
    }

    private fun await(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun tap(text: String) { await(text); compose.onNodeWithText(text).performClick() }
    private fun type(s: String) = s.forEach { c -> compose.onNode(hasText(c.toString()) and androidx.compose.ui.test.hasClickAction()).performClick() }
    private fun shot(name: String) { compose.waitForIdle(); compose.onRoot().captureRoboImage("build/screenshots/$name.png") }
    private fun all(): List<Txn> = runBlocking { vm.repo.between(LocalDate.MIN.withYear(1), LocalDate.MAX.withYear(9999)).first() }
    private fun awaitCount(n: Int) = compose.waitUntil(5_000) { compose.waitForIdle(); all().size == n }

    @Test fun `amount then category saves, and undo removes it`() {
        show()
        type("12.5")
        tap("Food")
        tap("Groceries")
        awaitCount(1)
        val t = all().single()
        assertEquals(1250L to "Food/Groceries", t.amount to runBlocking { vm.repo.currentBook() }.path(t.categoryId))
        tap("Undo")
        awaitCount(0)
    }

    @Test fun `category then amount works too, and so does no category`() {
        show()
        tap("Other")
        type("7")
        compose.onNodeWithContentDescription("Save").performClick()
        awaitCount(1)
        type("3")
        compose.onNodeWithContentDescription("Save").performClick()
        awaitCount(2)
        assertEquals(setOf("Other", null), all().map { runBlocking { vm.repo.currentBook() }.path(it.categoryId) }.toSet())
    }

    @Test fun `choosing a known payee fills in the category`() {
        runBlocking { vm.repo.sampleData() }
        show()
        val before = all().size
        type("9")
        tap("Payee")
        await("Who did you pay?")
        compose.onNode(hasSetTextAction()).performTextInput("lid")
        await("Add \"lid\"")
        shot("payee")
        tap("Lidl")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Who did you pay?").fetchSemanticsNodes().isEmpty() }
        shot("add-payee")
        compose.onNodeWithContentDescription("Save").performClick()
        awaitCount(before + 1)
        val book = runBlocking { vm.repo.currentBook() }
        val t = all().maxBy { it.id }
        assertEquals("Lidl" to "Food/Groceries", book.payee(t.payeeId)?.name to book.path(t.categoryId))
    }

    @Test fun `a new payee is created on save and can be merged`() {
        runBlocking { vm.repo.sampleData() }
        show()
        type("4")
        tap("Payee")
        compose.onNode(hasSetTextAction()).performTextInput("Lidle")
        tap("Add \"Lidle\"")
        compose.onNodeWithContentDescription("Save").performClick()
        compose.waitUntil(5_000) { compose.waitForIdle(); vm.repo.book.value?.payee("Lidle") != null }
        compose.onNodeWithText("Settings").performClick()
        tap("Payees")
        await("Lidle")
        shot("payees")
        // Not through the dialog: a focused text field in one never goes idle under Robolectric.
        runBlocking { vm.repo.renamePayee(vm.repo.currentBook().payee("Lidle")!!.payee.id, "lidl") }
        compose.waitUntil(5_000) { compose.waitForIdle(); vm.repo.book.value?.payee("Lidle") == null }
        assertEquals(3, vm.repo.book.value?.payee("Lidl")?.uses)
    }

    @Test fun `money back is recorded from the expense and leaves the net`() {
        runBlocking { vm.repo.sampleData() }
        val expense = all().first { it.note == "Dinner with Sam" }
        runBlocking { vm.repo.save(expense.copy(awaiting = true)) }
        show()
        compose.onNodeWithText("Activity").performClick()
        tap("Awaiting reimbursement (1)")
        await("Dinner with Sam")
        shot("awaiting")
        tap("Dinner with Sam")
        await("Record money back")
        shot("edit-awaiting")
        tap("Record money back")
        await("For Dinner with Sam")
        shot("money-back")
        val before = all().size
        compose.onNodeWithContentDescription("Save").performClick()
        awaitCount(before + 1)
        val t = all().maxBy { it.id }
        assertEquals(listOf(Kind.REIMBURSEMENT, expense.amount, expense.categoryId), listOf(t.kind, t.amount, t.categoryId))
        assertEquals(expense.id, runBlocking { vm.repo.offsets().first() }.single().expenseId)
        await("Spent, net")
        shot("activity-net")
        assertEquals(0, compose.onAllNodesWithText("Awaiting reimbursement (1)").fetchSemanticsNodes().size)
    }

    @Test fun `money back can be linked to several expenses`() {
        runBlocking { vm.repo.sampleData() }
        show()
        val before = all().size
        tap("Money back")
        tap("For which expense?")
        tap("Netflix")
        tap("Dinner with Sam")
        shot("link-expenses")
        tap("Done")
        await("For 2 expenses")
        compose.onNodeWithContentDescription("Save").performClick()
        awaitCount(before + 1)
        assertEquals(1_199L + 4_350L, all().maxBy { it.id }.amount)
        assertEquals(2, runBlocking { vm.repo.offsets().first() }.size)
    }

    @Test fun `only ticked refunds are converted`() {
        runBlocking {
            vm.repo.sampleData()
            val refund = vm.repo.currentBook().categories.first { it.name == "Refund" }.id
            listOf("Shoes", "Lamp").forEach { vm.repo.save(Txn(kind = Kind.INCOME, date = LocalDate.now(), accountId = 1, amount = 500, categoryId = refund, note = it)) }
        }
        val balance = runBlocking { vm.repo.currentBook() }.balances.map { it.balance }
        show()
        compose.onNodeWithText("Settings").performClick()
        tap("Convert refunds")
        tap("Shoes")
        shot("refunds")
        tap("Convert 1…")
        await("Money back for")
        compose.onNode(hasScrollToNodeAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText("🛍️ Shopping"))
        tap("🛍️ Shopping")
        compose.waitUntil(5_000) { compose.waitForIdle(); all().any { it.kind == Kind.REIMBURSEMENT } }
        assertEquals(listOf(Kind.REIMBURSEMENT, Kind.INCOME), listOf("Shoes", "Lamp").map { n -> all().first { it.note == n }.kind })
        assertEquals(balance, runBlocking { vm.repo.currentBook() }.balances.map { it.balance })
    }

    @Test fun `transfer between currencies`() {
        show()
        tap("Transfer")
        type("100")
        compose.onAllNodesWithText("Yen")[1].performClick()
        await("≈ 16000 JPY")
        shot("transfer")
        compose.onNodeWithContentDescription("Save").performClick()
        awaitCount(1)
        assertEquals(Kind.TRANSFER to 16_000L, all().single().let { it.kind to it.toAmount })
    }

    @Test fun `edit and delete`() {
        runBlocking { vm.repo.sampleData() }
        show()
        compose.onNodeWithText("Activity").performClick()
        await("Ramen")
        shot("activity")
        compose.onNodeWithText("Ramen").performClick()
        await("JPY ▾")
        shot("edit")
        val before = all().size
        compose.onNodeWithContentDescription("Delete").performClick()
        awaitCount(before - 1)
        tap("Undo")
        awaitCount(before)
    }

    @Test fun screens() {
        runBlocking { vm.repo.sampleData() }
        show()
        await("Subscriptions")
        type("24.9")
        shot("add")
        tap("Food")
        await("All Food")
        shot("add-sub")
        compose.onNodeWithText("Accounts").performClick()
        await("Total")
        shot("accounts")
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("MCP server").assertIsDisplayed()
        shot("settings")
    }

    @Test fun dark() {
        runBlocking { vm.repo.sampleData() }
        show(dark = true)
        await("Subscriptions")
        shot("add-dark")
        compose.onNodeWithText("Activity").performClick()
        await("Ramen")
        shot("activity-dark")
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi") fun `fits a small phone`() {
        show()
        type("5")
        compose.onNodeWithContentDescription("Save").assertIsDisplayed()
        compose.onNodeWithText("Food").assertIsDisplayed()
        shot("add-small")
    }

    private suspend fun people() {
        vm.repo.sampleData()
        val anna = vm.repo.savePerson(null, "Anna")
        vm.repo.save(Card(accountId = 1, label = "My Visa", last4 = "1111"))
        vm.repo.save(Card(accountId = 1, personId = anna, label = "Anna's Visa", last4 = "2222"))
    }

    @Test fun `a card fills in its holder, who can be changed`() {
        runBlocking { people() }
        show()
        val before = all().size
        type("8")
        tap("Bank")
        await("2222")
        shot("card-menu")
        compose.onNodeWithText("2222", substring = true).performClick()
        await("Anna's Visa")
        compose.onNodeWithContentDescription("Person: Anna").assertIsDisplayed()
        shot("add-card")
        compose.onNodeWithContentDescription("Save").performClick()
        awaitCount(before + 1)
        val t = all().maxBy { it.id }
        val book = runBlocking { vm.repo.currentBook() }
        assertEquals("Anna's Visa" to "Anna", book.card(t.cardId)?.label to book.personName(t.personId))

        compose.onNodeWithText("Activity").performClick()
        tap("By person")
        await("👤")
        shot("activity-people")
        compose.onNodeWithText("Settings").performClick()
        tap("People and cards")
        await("Add card")
        shot("people")
    }

    @Test fun `names in notes are previewed, then applied, and undo brings them back`() {
        runBlocking {
            vm.repo.sampleData()
            listOf("Shoes (Anna)", "Lunch (Anna)", "Tickets (2)").forEach { vm.repo.save(Txn(kind = Kind.EXPENSE, date = LocalDate.now(), accountId = 1, amount = 500, note = it)) }
        }
        val before = all().toSet()
        show()
        compose.onNodeWithText("Settings").performClick()
        tap("People and cards")
        tap("Names in notes")
        await("New: Anna")
        shot("names")
        assertEquals(before, all().toSet())
        tap("Apply to 2 transactions")
        compose.waitUntil(5_000) { compose.waitForIdle(); all().count { it.personId != null } == 2 }
        assertEquals(setOf("Shoes", "Lunch"), all().filter { it.personId != null }.map { it.note }.toSet())
        tap("Undo")
        compose.waitUntil(5_000) { compose.waitForIdle(); all().toSet() == before }
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi") fun `people fit a small phone`() {
        runBlocking { people() }
        show()
        type("5")
        compose.onNodeWithContentDescription("Save").assertIsDisplayed()
        compose.onNodeWithText("Food").assertIsDisplayed()
        shot("people-small")
    }

    @Test fun `an import is undone from the settings`() {
        runBlocking {
            vm.repo.sampleData()
            vm.repo.importStatement(1, listOf(-1_234L to "Kiosk", -5_678L to "Museum").map { (a, s) -> StatementRow(LocalDate.now(), a, s, pending = s == "Museum") }, null, apply = true)
        }
        val before = all().size
        show()
        compose.onNodeWithText("Activity").performClick()
        await("pending")
        shot("activity-pending")
        tap("Museum")
        await("Pending")
        shot("edit-pending")
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Settings").performClick()
        tap("Statement imports")
        await("2 new")
        shot("imports")
        compose.onNodeWithText("2 new", substring = true).performClick()
        await("Undo this import?")
        shot("undo-import")
        tap("Undo import")
        awaitCount(before - 2)
        await("show up here")
    }

    @Test fun `an account is checked against the bank`() {
        val today = LocalDate.now()
        runBlocking {
            vm.repo.sampleData()
            val account = vm.repo.currentBook().account(1)!!
            vm.repo.save(account.copy(opening = 50_000, openingDate = today.minusDays(3)))
            vm.repo.record(Checkpoint(accountId = 1, date = today.minusDays(2), balance = vm.repo.ledger(1).first().balanceOn(today.minusDays(2))))
            vm.repo.record(Checkpoint(accountId = 1, date = today, balance = vm.repo.ledger(1).first().balanceOn(today) + 700))
        }
        show()
        compose.onNodeWithText("Accounts").performClick()
        await("bank has €7.00 more")
        shot("accounts-checked")
        compose.onNodeWithText("bank has", substring = true).performClick()
        await("Check with bank")
        await("✓ matches bank")
        shot("account")
        compose.onNodeWithText("bank has €7.00 more").performClick()
        await("Difference")
        shot("check")
        tap("Ramen")
        await("JPY ▾")
        compose.onNodeWithContentDescription("Close").performClick()
        tap("Delete this check")
        await("Balance checks")
        compose.waitUntil(5_000) { compose.waitForIdle(); compose.onAllNodesWithText("bank has €7.00 more").fetchSemanticsNodes().isEmpty() }
        tap("Undo")
        await("bank has €7.00 more")

        // The form warns before the opening balance.
        val early = all().first { it.accountId == 1L && it.date < today.minusDays(3) }
        vm.edit(early)
        await("which may already include this")
        shot("edit-early")
    }

    @Test fun `a correction can become a rule`() {
        val today = LocalDate.now()
        runBlocking {
            vm.repo.sampleData()
            fun row(back: Long, cents: Long, text: String) = StatementRow(today.minusDays(back), -cents, text)
            vm.repo.importStatement(1, listOf(row(0, 1_810, "MKT ELMWOOD 0412"), row(0, 2_390, "MKT ELMWOOD 0397"), row(0, 990, "ELMWOOD CINEMA")), null, apply = true)
        }
        show()
        val t = all().first { it.amount == 1_810L }
        vm.edit(t)
        await("MKT ELMWOOD 0412")
        val book = runBlocking { vm.repo.currentBook() }
        compose.runOnIdle {
            val entry = vm.edited!!
            entry.changePayee("Elmwood Market", book)
            entry.pickCategory(book.categories.first { it.name == "Groceries" }.id)
            vm.save(entry, book)
        }
        await("Saved. Always do this for MKT ELMWOOD?")
        shot("rule-offer")
        tap("Add rule")
        await("Save and change 1")
        shot("rule")
        tap("Save and change 1")
        await("Rule saved, 1 changed")
        fun state() = all().filter { it.amount in listOf(990L, 1_810L, 2_390L) }.sortedBy { it.amount }.map { it.payeeId != null && it.categoryId != null }
        compose.waitUntil(5_000) { compose.waitForIdle(); state() == listOf(false, true, true) }
        tap("Undo")
        compose.waitUntil(5_000) { compose.waitForIdle(); state() == listOf(false, true, false) }
        assertTrue(runBlocking { vm.repo.currentBook().rules }.isEmpty())

        runBlocking { vm.repo.save(RuleDraft(LedgerRule(text = "ELMWOOD CINEMA", accountId = 1, categoryId = book.categories.first { it.name == "Fun" }.id))) }
        compose.onNodeWithText("Settings").performClick()
        tap("Rules")
        await("ELMWOOD CINEMA")
        shot("rules")
        tap("ELMWOOD CINEMA")
        await("Edit rule")
        await("Save and change 1")
        compose.onNodeWithContentDescription("Back").performClick()
        await("Add rule")
    }
}
