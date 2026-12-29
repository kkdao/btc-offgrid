package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.data.offgrid.install.Harm
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallState
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallWay
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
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
        ownRadio = OwnRadio(RADIO, "Meshtastic 3ae1", "PH_915", Pairing.OWN_CODE, nameRead = name, isNameAnswered = true),
        isExit = isExit,
    )

    @Test
    fun theOtherKindOfRadioIsPickedHere_andARestartIsOfferedOnlyThen() {
        var state by mutableStateOf(connected("Meshtastic 3ae1", isExit = false))
        composeRule.setContent { ScreenRadioContent(uiState = state, onAction = { actions.add(it) }, restartApplication = {}) }
        composeRule.onNodeWithTag("radio_kind_restart").assertDoesNotExist()

        composeRule.onNodeWithTag("radio_kind_reticulum").performScrollTo().performClick()
        assertEquals(listOf<RadioAction>(RadioAction.OnPickKind(RadioKind.RETICULUM)), actions)

        state = state.copy(chosenKind = RadioKind.RETICULUM)
        composeRule.onNodeWithTag("radio_kind_restart").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun rnodeIsOfferedOnlyWithReticulum_andGoesOnTheRadioOnlyAfterAYes() {
        var state by mutableStateOf(RadioUiState())
        composeRule.setContent { ScreenRadioContent(uiState = state, onAction = { actions.add(it) }, restartApplication = {}) }
        composeRule.onNodeWithTag("radio_install").assertDoesNotExist()

        state = RadioUiState(kind = RadioKind.RETICULUM)
        composeRule.onNodeWithTag("radio_install").performScrollTo().performClick()
        state = state.copy(install = InstallState.Choosing())
        composeRule.onNodeWithTag("radio_install_bluetooth").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_install_cable").performScrollTo().performClick()

        state = state.copy(install = InstallState.Ready(InstallWay.BLUETOOTH, "Meshtastic fdd0", "80%"))
        composeRule.onNodeWithText("takes the place of Meshtastic", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_install_confirm").performScrollTo().performClick()
        assertEquals(listOf<RadioAction>(RadioAction.OnClickInstall, RadioAction.OnInstallByCable, RadioAction.OnConfirmInstall), actions)

        // On its way: nothing to tap that could stop it.
        state = state.copy(install = InstallState.Installing(InstallWay.BLUETOOTH, 40))
        composeRule.onNodeWithText("40%", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_install_leave").assertDoesNotExist()
    }

    @Test
    fun aRadioLeftWithoutFirmwareCanBeTriedAgainOrDoneByCable_alsoAfterGoingBackToMeshtastic() {
        var state by mutableStateOf(
            RadioUiState(
                kind = RadioKind.RETICULUM,
                install = InstallState.Failed(InstallWay.BLUETOOTH, "It was lost.", Harm.ERASED, canRetry = true),
            ),
        )
        composeRule.setContent { ScreenRadioContent(uiState = state, onAction = { actions.add(it) }, restartApplication = {}) }
        composeRule.onNodeWithText("no firmware that works", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_install_retry").performScrollTo().performClick()
        composeRule.onNodeWithTag("radio_install_cable").performScrollTo().assertIsDisplayed()

        state = RadioUiState(install = InstallState.Ready(InstallWay.CABLE, "T-Echo v1.0", battery = null, halfDone = "Meshtastic fdd0"))
        composeRule.onNodeWithText("Go on only if this is that radio", substring = true).performScrollTo().assertIsDisplayed()

        state = RadioUiState(install = InstallState.CutOff("Meshtastic fdd0"))
        composeRule.onNodeWithTag("radio_install_retry").performScrollTo().performClick()
        composeRule.onNodeWithTag("radio_install_leave").performScrollTo().performClick()
        assertEquals(listOf<RadioAction>(RadioAction.OnRetryInstall, RadioAction.OnRetryInstall, RadioAction.OnLeaveInstall), actions)
    }

    @Test
    fun aSenderSeesRadiosNamedAsExitsFirst() {
        show(
            connected("Meshtastic 3ae1", isExit = false).copy(
                nodes = listOf(
                    RadioNode(RadioId.meshtastic(0x11L), "Neighbour", hasKey = true),
                    RadioNode(RadioId.meshtastic(0x22L), "Meshtastic fdd0 btc exit", hasKey = true),
                ),
            ),
        )

        composeRule.onNodeWithTag("radio_named_exits").performScrollTo().assertTextEquals("radios named as exits")
        composeRule.onNodeWithTag("radio_other_radios").performScrollTo().assertTextEquals("other radios")
        composeRule.onNodeWithText("says exit", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Compare the whole id", substring = true).assertDoesNotExist()
        val named = composeRule.onNodeWithText("Meshtastic fdd0 btc exit").fetchSemanticsNode().positionInRoot.y
        val other = composeRule.onNodeWithText("Neighbour").fetchSemanticsNode().positionInRoot.y
        assertTrue("the named exit is listed above the other radio", named < other)
        // A sender's radio is not offered the exit name.
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()

        composeRule.onNodeWithText("Meshtastic fdd0 btc exit").performClick()
        assertEquals(listOf<RadioAction>(RadioAction.OnPickExit(RadioId.meshtastic(0x22L))), actions)
    }

    @Test
    fun onReticulumTheWholeIdIsShownAndIsWhatToCompare() {
        val id = "a1b2c3d4".repeat(4)
        show(
            connected("RNode 3ae1", isExit = false).copy(
                nodes = listOf(RadioNode(RadioId.reticulum(id)!!, "a1b2c3d4 btc exit", hasKey = true)),
            ),
        )

        composeRule.onNodeWithText("Compare the whole id", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(id, substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aSenderWithNoNamedExitInReachIsToldSo() {
        show(connected("Meshtastic 3ae1", isExit = false).copy(nodes = listOf(RadioNode(RadioId.meshtastic(0x11L), "Neighbour", hasKey = true))))

        composeRule.onNodeWithTag("radio_named_exits").performScrollTo()
            .assertTextContains("No radio named as an exit heard yet", substring = true)
        composeRule.onNodeWithTag("radio_other_radios").assertDoesNotExist()
    }

    @Test
    fun anExitPhoneCanNameItsRadioAndIsShownTheNameFirst() {
        show(connected("Meshtastic 3ae1", isExit = true))

        // The name line is a label and a value: the value holds the name and the id.
        val nameValue = hasText("Meshtastic 3ae1 !a1b2c3d4") and hasAnyAncestor(hasTestTag("radio_own_name"))
        composeRule.onNode(nameValue, useUnmergedTree = true).assertExists()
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
    fun anExitWhoseRadioGaveNoNameIsToldWhyThereIsNoButton_alsoBesideAnOlderMessage() {
        show(connected(name = null, isExit = true).copy(nameMessage = "The name was sent to radio !a1b2c3d4, which restarts now."))

        composeRule.onNodeWithTag("radio_name_not_read").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_take_off").assertDoesNotExist()
    }

    @Test
    fun whileTheNameIsNotKnownYetNothingIsSaidAboutIt() {
        // Connected a moment ago, or a name was just written: the radio has not answered yet.
        val asking = connected(name = null, isExit = true)
        show(asking.copy(ownRadio = asking.ownRadio?.copy(isNameAnswered = false)))

        composeRule.onNodeWithTag("radio_name_not_read").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_as_exit").assertDoesNotExist()
        composeRule.onNodeWithTag("radio_name_take_off").assertDoesNotExist()
    }

    @Test
    fun aSenderWhoseRadioLooksNamedButGaveNoNameIsToldToo() {
        val sender = connected(name = null, isExit = false)
        show(sender.copy(ownRadio = sender.ownRadio?.copy(name = "Meshtastic 3ae1 btc exit")))

        composeRule.onNodeWithTag("radio_name_not_read").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("radio_name_take_off").assertDoesNotExist()
    }

    @Test
    fun aPlainSenderWhoseRadioGaveNoNameIsToldNothing() {
        show(connected(name = null, isExit = false))

        composeRule.onNodeWithTag("radio_name_not_read").assertDoesNotExist()
    }

    @Test
    fun theSentNoticeBringsTheListOfSendsOnScreen_onAnExitOnly() {
        var shown = 0
        val heard = (1..30).map { RadioNode(RadioId.meshtastic(it.toLong()), "Radio number $it", hasKey = true) }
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
    fun theAskedForListStopsAboveTheBarOfTabs() {
        var shown = 0
        val bar = 120.dp
        val heard = (1..30).map { RadioNode(RadioId.meshtastic(it.toLong()), "Radio number $it", hasKey = true) }
        composeRule.setContent {
            ScreenRadioContent(
                uiState = connected("Meshtastic 3ae1", isExit = true).copy(nodes = heard),
                onAction = {},
                restartApplication = {},
                bottomContentPadding = bar,
                isSentListAsked = shown == 0,
                onSentListShown = { shown++ },
            )
        }

        composeRule.waitUntil(timeoutMillis = 5_000) { shown == 1 }
        val screenEnd = composeRule.onRoot().getUnclippedBoundsInRoot().bottom
        val listEnd = composeRule.onNodeWithTag("radio_exit_sends_empty").assertIsDisplayed().getUnclippedBoundsInRoot().bottom
        assertTrue("the list ends at $listEnd, the bar starts at ${screenEnd - bar}", listEnd <= screenEnd - bar)
    }

    @Test
    fun aPhoneThatIsNoExitGivesTheAskBack_andDoesNotScrollWhenItBecomesAnExitLater() {
        var shown = 0
        var isAsked by mutableStateOf(true)
        var isExit by mutableStateOf(false)
        val heard = (1..30).map { RadioNode(RadioId.meshtastic(it.toLong()), "Radio number $it", hasKey = true) }
        composeRule.setContent {
            ScreenRadioContent(
                uiState = connected("Meshtastic 3ae1", isExit = isExit).copy(nodes = heard),
                onAction = {},
                restartApplication = {},
                isSentListAsked = isAsked,
                onSentListShown = { shown++; isAsked = false },
            )
        }

        // Five seconds to learn the phone is an exit, then the ask is given back unanswered.
        composeRule.waitUntil(timeoutMillis = 10_000) { shown == 1 }
        isExit = true
        composeRule.waitForIdle()

        // The list is there now, below thirty radios, and nothing scrolled to it.
        composeRule.onNodeWithTag("radio_exit_sends_empty").assertIsNotDisplayed()
        assertEquals(1, shown)
    }

    @Test
    fun anAskLeftWhenTheTabGoesAwayIsGivenBack() {
        var shown = 0
        var isShown by mutableStateOf(true)
        composeRule.setContent {
            if (isShown) {
                ScreenRadioContent(
                    uiState = connected("Meshtastic 3ae1", isExit = false),
                    onAction = {},
                    restartApplication = {},
                    isSentListAsked = true,
                    onSentListShown = { shown++ },
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(0, shown)

        // Gone while it still waits to learn the role, the same way out a touch during the scroll takes.
        isShown = false
        composeRule.waitForIdle()

        assertEquals(1, shown)
    }

    @Test
    fun aRegionCannotBeTappedWhileAnotherSettingIsOnItsWay() {
        var state by mutableStateOf(connected("Meshtastic 3ae1", isExit = true).copy(regions = listOf("JP", "PH_915")))
        composeRule.setContent { ScreenRadioContent(uiState = state, onAction = { actions.add(it) }, restartApplication = {}) }
        composeRule.onNodeWithTag("radio_region_change").performScrollTo().performClick()
        composeRule.onNodeWithTag("radio_region_search").performScrollTo().performTextInput("Japan")
        composeRule.onNodeWithTag("radio_region_item").performScrollTo().assertHasClickAction()

        state = state.copy(isSettingName = true)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("radio_region_item").assertHasNoClickAction()
    }

    @Test
    fun aPhoneThatLearnsItIsAnExitAMomentAfterTheTabOpensStillScrolls() {
        var shown = 0
        var isAsked by mutableStateOf(true)
        // As on a real start: the role is read from storage after the first frame.
        var isExit by mutableStateOf(false)
        val heard = (1..30).map { RadioNode(RadioId.meshtastic(it.toLong()), "Radio number $it", hasKey = true) }
        composeRule.setContent {
            ScreenRadioContent(
                uiState = connected("Meshtastic 3ae1", isExit = isExit).copy(nodes = heard),
                onAction = {},
                restartApplication = {},
                isSentListAsked = isAsked,
                onSentListShown = { shown++; isAsked = false },
            )
        }
        composeRule.waitForIdle()
        isExit = true

        composeRule.waitUntil(timeoutMillis = 5_000) { shown == 1 }
        composeRule.onNodeWithTag("radio_exit_sends_empty").assertIsDisplayed()
    }

    private companion object {
        val RADIO = RadioId.meshtastic(0xA1B2C3D4L)
    }
}
