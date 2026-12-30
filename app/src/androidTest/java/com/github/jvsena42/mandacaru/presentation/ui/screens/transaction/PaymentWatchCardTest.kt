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

    private fun show(first: SendUiState) {
        state = first
        composeRule.setContent {
            MandacaruTheme {
                Surface {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ReceiveWatch(state) { actions.add(it) }
                        EarlierPayments(state)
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
        composeRule.onNodeWithText("did not arrive", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Received", substring = true).assertDoesNotExist()
        keep("gone")
        state = watching(WatchContact.WATCHING, seen.copy(stage = PaymentStage.PROVED, blockSeconds = 1_798_000_000))
        composeRule.onNodeWithText("Received", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("This phone checked it", substring = true).assertIsDisplayed()
        keep("received")
    }

    /** Read by the wallet while it waited for a block, it is still only this line that says it is received. */
    @Test
    fun aReceivedPaymentStaysUntilTheWalletReadItInABlock() {
        val told = List(7) { ToldPayment("w", OffgridNetwork.SIGNET, "tb1qold", "ef".repeat(32), "%064x".format(it), 10_000L + it, 1_798_000_000L + it) }
        val waiting = HistoryLine(told.last().txid, 0, told.last().sats, null, null, null)
        val earlier = asked.copy(watch = PaymentWatchState(isWanted = true, told = told), history = listOf(waiting))
        show(earlier)
        composeRule.onAllNodesWithTag("item_watched_payment").assertCountEquals(5)
        composeRule.onNodeWithText("Received ${groupSats(10_006)}", substring = true).assertExists()
        composeRule.onNodeWithText("And 2 more received earlier", substring = true).assertExists()
        keep("earlier")
        state = earlier.copy(history = listOf(waiting.copy(height = 5)))
        composeRule.onNodeWithText("Received ${groupSats(10_006)}", substring = true).assertDoesNotExist()
        // The same for an address still waited for, where the exit's word is older than what the wallet read.
        val seen = WatchedPayment(waiting.txid, 10_006, PaymentStage.SEEN)
        state = watching(WatchContact.WATCHING, seen).copy(history = listOf(waiting))
        composeRule.onNodeWithText("Not final yet", substring = true).assertExists()
        state = watching(WatchContact.WATCHING, seen).copy(history = listOf(waiting.copy(height = 5)))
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
