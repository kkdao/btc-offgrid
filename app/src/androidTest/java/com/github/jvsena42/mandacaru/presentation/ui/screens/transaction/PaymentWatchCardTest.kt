package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.jvsena42.mandacaru.data.offgrid.PaymentStage
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatchState
import com.github.jvsena42.mandacaru.data.offgrid.ToldPayment
import com.github.jvsena42.mandacaru.data.offgrid.WatchContact
import com.github.jvsena42.mandacaru.data.offgrid.WatchedAddress
import com.github.jvsena42.mandacaru.data.offgrid.WatchedPayment
import com.github.jvsena42.mandacaru.data.wallet.HistoryLine
import com.github.jvsena42.mandacaru.data.wallet.ReceiveAddress
import com.github.jvsena42.mandacaru.data.wallet.WalletSummary
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.presentation.ui.theme.MandacaruTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** What the Receive sheet says about the exit watching, drawn from given states. */
@RunWith(AndroidJUnit4::class)
class PaymentWatchCardTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val actions = mutableListOf<SendAction>()
    private var state by mutableStateOf(SendUiState())

    private fun show(first: SendUiState, isWalletTab: Boolean = false) {
        state = first
        composeRule.setContent {
            MandacaruTheme {
                Surface {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (isWalletTab) WatchedPayments(state) else ReceiveWatch(state) { actions.add(it) }
                    }
                }
            }
        }
    }

    /** Keeps a picture with the test results, where the run asks for them. */
    private fun keep(name: String) {
        val folder = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        File(folder, "watch-$name.png").outputStream().use {
            composeRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private val asked = SendUiState(isExitPicked = true, isRadioConnected = true, receive = ReceiveAddress("tb1qmine", 1))

    private fun watching(contact: WatchContact, vararg payments: WatchedPayment) = asked.copy(
        watch = PaymentWatchState(
            isWanted = true,
            addresses = listOf(WatchedAddress("w", OffgridNetwork.SIGNET, "tb1qmine", "ab".repeat(32), 0, payments.toList())),
            contact = contact,
        ),
    )

    @Test
    fun theQuestionIsAskedOnce_andOnlyOnAPhoneThatUsesARadioAndIsNoExit() {
        show(SendUiState())
        composeRule.onNodeWithTag("button_watch_yes").assertDoesNotExist()
        state = asked.copy(isExit = true)
        composeRule.onNodeWithTag("button_watch_yes").assertDoesNotExist()
        state = asked
        keep("question")
        composeRule.onNodeWithTag("button_watch_yes").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("button_watch_no").performClick()
        assertEquals(listOf<SendAction>(SendAction.OnWatchWanted(true), SendAction.OnWatchWanted(false)), actions)
        state = asked.copy(watch = PaymentWatchState(isWanted = false))
        composeRule.onNodeWithTag("button_watch_yes").assertDoesNotExist()
        composeRule.onNodeWithTag("button_watch_start").assertIsDisplayed()
        keep("said-no")
    }

    @Test
    fun aPaymentCountsAsReceivedOnlyOnceProved() {
        val seen = WatchedPayment("cd".repeat(32), 10_000, PaymentStage.SEEN)
        show(watching(WatchContact.WATCHING, seen))
        composeRule.onNodeWithText("Not final yet", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Received", substring = true).assertDoesNotExist()
        keep("seen")
        state = watching(WatchContact.WATCHING, seen.copy(stage = PaymentStage.GONE))
        composeRule.onNodeWithText("may not arrive", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("It can still arrive", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Received", substring = true).assertDoesNotExist()
        keep("gone")
        state = watching(WatchContact.WATCHING, seen.copy(stage = PaymentStage.PROVED, blockSeconds = 1_798_000_000))
        composeRule.onNodeWithText("Received", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("This phone checked it", substring = true).assertIsDisplayed()
        keep("received")
    }

    @Test
    fun anAnswerThatWasNotSavedSaysWhatToDo() {
        val on = watching(WatchContact.WATCHING)
        show(on)
        composeRule.onNodeWithTag("text_watch_unsaved").assertDoesNotExist()
        state = on.copy(watch = on.watch.copy(isUnsaved = true))
        composeRule.onNodeWithTag("text_watch_unsaved").assertIsDisplayed()
        keep("unsaved")
        // A no is forgotten too, while a phone that was never asked has nothing to save.
        state = asked.copy(watch = PaymentWatchState(isWanted = false, isUnsaved = true))
        composeRule.onNodeWithTag("text_watch_unsaved").assertIsDisplayed()
        state = asked.copy(watch = PaymentWatchState(isUnsaved = true))
        composeRule.onNodeWithTag("text_watch_unsaved").assertDoesNotExist()
    }

    @Test
    fun aFullListOfPaymentsSaysThatOneMayBeMissing() {
        fun paid(count: Int) = watching(
            WatchContact.WATCHING,
            *Array(count) { WatchedPayment("%064x".format(it), 10_000L + it, PaymentStage.PROVED, 1_798_000_000) },
        )
        show(paid(15), isWalletTab = true)
        composeRule.onNodeWithTag("text_watch_many").assertDoesNotExist()
        state = paid(16)
        composeRule.onNodeWithTag("text_watch_many").assertExists()
        keep("many")
    }

    /** Read by the wallet while it waited for a block, it is still only this line that says it is received. */
    @Test
    fun aReceivedPaymentStaysUntilTheWalletReadItInABlock() {
        val told = List(7) { ToldPayment("w", OffgridNetwork.SIGNET, "tb1qold", "ef".repeat(32), "%064x".format(it), 10_000L + it, 1_798_000_000L + it) }
        val waiting = HistoryLine(told.last().txid, 0, told.last().sats, null, null, null)
        val earlier = asked.copy(watch = PaymentWatchState(isWanted = true, told = told), history = listOf(waiting))
        show(earlier, isWalletTab = true)
        composeRule.onAllNodesWithTag("item_watched_payment").assertCountEquals(5)
        composeRule.onNodeWithText("Received ${groupSats(10_006)}", substring = true).assertExists()
        composeRule.onNodeWithText("And 2 more received earlier", substring = true).assertExists()
        keep("earlier")
        state = earlier.copy(history = listOf(waiting.copy(height = 5)))
        composeRule.onNodeWithText("Received ${groupSats(10_006)}", substring = true).assertDoesNotExist()
    }

    /** The exit's word can be older than what the wallet read, yet one block does not make a large payment final. */
    @Test
    fun aPaymentReadInItsFirstBlockIsStillNotFinal() {
        val seen = WatchedPayment("cd".repeat(32), 100_000_000, PaymentStage.SEEN)
        fun read(height: Long?, tip: Long) = watching(WatchContact.WATCHING, seen).copy(
            history = listOf(HistoryLine(seen.txid, 0, seen.sats, null, height, null)),
            wallet = SendWallet.Ready(WalletSummary(seen.sats, 0, 1, tip), hasKeyOrigin = true),
        )
        show(read(height = null, tip = 104), isWalletTab = true)
        composeRule.onNodeWithText("Not final yet", substring = true).assertExists()
        state = read(height = 100, tip = 104)
        composeRule.onNodeWithText("Not final yet", substring = true).assertExists()
        // The same when the exit's server lost sight of it, or the exit named too small an amount.
        val gone = seen.copy(stage = PaymentStage.GONE)
        val small = seen.copy(sats = 1_000)
        state = read(height = 100, tip = 104).copy(watch = watching(WatchContact.WATCHING, gone).watch)
        composeRule.onNodeWithText("may not arrive", substring = true).assertExists()
        state = read(height = 100, tip = 104).copy(watch = watching(WatchContact.WATCHING, small).watch)
        composeRule.onNodeWithText("Not final yet", substring = true).assertExists()
        state = read(height = 100, tip = 105)
        composeRule.onNodeWithText("Not final yet", substring = true).assertDoesNotExist()
    }

    @Test
    fun whateverHoldsTheWatchingIsSaid() {
        show(watching(WatchContact.NO_ANSWER))
        composeRule.onNodeWithText("did not answer", substring = true).assertIsDisplayed()
        keep("no-answer")
        state = watching(WatchContact.NO_RADIO)
        composeRule.onNodeWithText("Your radio is not connected", substring = true).assertIsDisplayed()
        state = watching(WatchContact.NO_SERVER)
        composeRule.onNodeWithText("Use a bitcoin server", substring = true).assertIsDisplayed()
        keep("no-server")
        state = watching(WatchContact.UNABLE)
        composeRule.onNodeWithText("can't check this address", substring = true).assertIsDisplayed()
        keep("unable")
        state = watching(WatchContact.NEW_EXIT)
        composeRule.onNodeWithText("You picked another exit", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("button_watch_yes").assertIsDisplayed()
        keep("new-exit")
        state = watching(WatchContact.WATCHING).let { it.copy(watch = it.watch.copy(isFull = true)) }
        composeRule.onNodeWithText("3 unpaid addresses", substring = true).assertIsDisplayed()
        keep("full")
        state = watching(WatchContact.SERVER_AWAY)
        composeRule.onNodeWithText("right now. It goes on trying", substring = true).assertIsDisplayed()
        keep("server-away")
        state = watching(WatchContact.NO_KEY)
        composeRule.onNodeWithText("could not ask the exit", substring = true).assertIsDisplayed()
        state = watching(WatchContact.WATCHING).copy(receive = ReceiveAddress("tb1qother", 2))
        composeRule.onNodeWithText("not waiting for a payment to this address", substring = true).assertIsDisplayed()
    }
}
