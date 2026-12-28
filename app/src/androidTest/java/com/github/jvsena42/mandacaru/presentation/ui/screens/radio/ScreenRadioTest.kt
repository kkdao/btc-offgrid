package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The Radio tab drawn from a given state: the emulator has no radio to bring these screens up. */
@RunWith(AndroidJUnit4::class)
class ScreenRadioTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val actions = mutableListOf<RadioAction>()

    private fun show(state: RadioUiState) {
        composeRule.setContent {
            ScreenRadioContent(uiState = state, onAction = { actions.add(it) }, restartApplication = {})
        }
    }

    private fun connected(name: String?, isExit: Boolean) = RadioUiState(
        radioState = RadioState.Connected,
        ownRadio = OwnRadio(RADIO, "Meshtastic 3ae1", "PH_915", Pairing.OWN_CODE, nameRead = name),
        isExit = isExit,
    )

    @Test
    fun aSenderSeesRadiosNamedAsExitsFirst() {
        show(
            connected("Meshtastic 3ae1", isExit = false).copy(
                nodes = listOf(
                    RadioNode(0x11L, "Neighbour", hasKey = true),
                    RadioNode(0x22L, "Meshtastic fdd0 btc exit", hasKey = true),
                ),
            ),
        )

        composeRule.onNodeWithTag("radio_named_exits").performScrollTo().assertTextEquals("radios named as exits")
        composeRule.onNodeWithTag("radio_other_radios").performScrollTo().assertTextEquals("other radios")
        composeRule.onNodeWithText("says exit", substring = true).performScrollTo().assertIsDisplayed()
        val named = composeRule.onNodeWithText("Meshtastic fdd0 btc exit").fetchSemanticsNode().positionInRoot.y
        val other = composeRule.onNodeWithText("Neighbour").fetchSemanticsNode().positionInRoot.y
        assertTrue("the named exit is listed above the other radio", named < other)
        // A sender's radio is not offered the exit name.
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()

        composeRule.onNodeWithText("Meshtastic fdd0 btc exit").performClick()
        assertEquals(listOf<RadioAction>(RadioAction.OnPickExit(0x22L)), actions)
    }

    @Test
    fun aSenderWithNoNamedExitInReachIsToldSo() {
        show(connected("Meshtastic 3ae1", isExit = false).copy(nodes = listOf(RadioNode(0x11L, "Neighbour", hasKey = true))))

        composeRule.onNodeWithTag("radio_named_exits").performScrollTo()
            .assertTextContains("No radio named as an exit heard yet", substring = true)
        composeRule.onNodeWithTag("radio_other_radios").assertDoesNotExist()
    }

    @Test
    fun anExitPhoneCanNameItsRadioAndIsShownTheNameFirst() {
        show(connected("Meshtastic 3ae1", isExit = true))

        composeRule.onNodeWithTag("radio_own_name").assertTextContains("Meshtastic 3ae1 !a1b2c3d4", substring = true)
        composeRule.onNodeWithTag("radio_name_take_off").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_as_exit").performScrollTo().performClick()

        // The tap only asks to be shown the name: nothing is confirmed by it.
        assertEquals(listOf<RadioAction>(RadioAction.OnClickNameAsExit), actions)
    }

    @Test
    fun theNewNameIsShownWhole_andOnlyTheSecondTapConfirmsIt() {
        val offer = RadioNameOffer(RADIO, "Meshtastic 3ae1", "Meshtastic 3ae1 btc exit", isTakeOff = false)
        show(connected("Meshtastic 3ae1", isExit = true).copy(nameOffer = offer))

        composeRule.onNodeWithTag("radio_name_offer").performScrollTo()
            .assertTextContains("New name: Meshtastic 3ae1 btc exit. The radio restarts once", substring = true)
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_confirm").performScrollTo().performClick()
        composeRule.onNodeWithTag("radio_name_cancel").performScrollTo().performClick()

        assertEquals(
            listOf(RadioAction.OnConfirmName(RADIO, "Meshtastic 3ae1 btc exit"), RadioAction.OnCancelName),
            actions,
        )
    }

    @Test
    fun aRadioNamedAsAnExitCanHaveTheNameTakenOffOnAnyPhone() {
        show(connected("Meshtastic 3ae1 btc exit", isExit = false))

        composeRule.onNodeWithTag("radio_named_exit").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_take_off").performScrollTo().performClick()

        assertEquals(listOf<RadioAction>(RadioAction.OnClickTakeExitNameOff), actions)
    }

    @Test
    fun noNameButtonShowsWithoutARadioOrWithoutItsName() {
        show(RadioUiState(isExit = true))
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_take_off").assertDoesNotExist()
    }

    @Test
    fun anExitWhoseRadioGaveNoNameIsToldWhyThereIsNoButton() {
        show(connected(name = null, isExit = true))

        composeRule.onNodeWithTag("radio_name_not_read").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_take_off").assertDoesNotExist()
    }

    @Test
    fun theSentNoticeBringsTheListOfSendsOnScreen_onAnExitOnly() {
        var shown = 0
        val heard = (1..30).map { RadioNode(it.toLong(), "Radio number $it", hasKey = true) }
        composeRule.setContent {
            ScreenRadioContent(
                uiState = connected("Meshtastic 3ae1", isExit = true).copy(nodes = heard),
                onAction = {},
                restartApplication = {},
                isSentListAsked = shown == 0,
                onSentListShown = { shown++ },
            )
        }

        composeRule.waitUntil(timeoutMillis = 5_000) { shown == 1 }
        // Thirty radios heard push the list far below the first screenful: it is on screen all the same.
        composeRule.onNodeWithTag("radio_exit_sends_empty").assertIsDisplayed()
    }

    @Test
    fun aPhoneThatIsNoExitLetsTheAskGo_andNeverScrollsForItLater() {
        var shown = 0
        composeRule.setContent {
            ScreenRadioContent(
                uiState = connected("Meshtastic 3ae1", isExit = false),
                onAction = {},
                restartApplication = {},
                isSentListAsked = true,
                onSentListShown = { shown++ },
            )
        }

        // Five seconds to learn the phone is an exit, then the ask is given back unanswered.
        composeRule.waitUntil(timeoutMillis = 10_000) { shown == 1 }
        composeRule.onNodeWithTag("radio_exit_sends_empty").assertDoesNotExist()
    }

    private companion object {
        const val RADIO = 0xA1B2C3D4L
    }
}
