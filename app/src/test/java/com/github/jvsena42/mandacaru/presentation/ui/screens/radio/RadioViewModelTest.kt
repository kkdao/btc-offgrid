package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.PairingCodeResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(dispatcher + Job())
    private lateinit var link: FakeRadioLink
    private lateinit var settings: OffgridSettings
    private lateinit var log: RadioLog
    private lateinit var viewModel: RadioViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        link = FakeRadioLink()
        link.state.value = RadioState.Disconnected
        settings = OffgridSettings(MapPreferences(), scope)
        log = RadioLog()
        viewModel = RadioViewModel(link, settings, log, newPairingCode = { CODE })
        // The screen state is only kept up to date while something reads it.
        scope.launch { viewModel.uiState.collect {} }
        idle()
    }

    @After
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun idle() = dispatcher.scheduler.advanceUntilIdle()
    private val state get() = viewModel.uiState.value

    @Test
    fun `a scan lists each radio once, with its latest signal`() {
        link.foundRadios = listOf(
            FoundRadio("T-Echo", "AA:01", -80),
            FoundRadio("T-Beam", "AA:02", -70),
            FoundRadio("T-Echo", "AA:01", -60),
        )

        viewModel.onAction(RadioAction.OnClickScan)
        idle()

        assertEquals(listOf("AA:02", "AA:01"), state.foundRadios.map { it.address })
        assertEquals(-60, state.foundRadios.last().rssi)
        assertFalse(state.isScanning)
        assertEquals("", state.scanMessage)
    }

    @Test
    fun `a scan that finds nothing says so`() {
        viewModel.onAction(RadioAction.OnClickScan)
        idle()

        assertEquals(RadioViewModel.NOTHING_FOUND, state.scanMessage)
        assertFalse(state.isScanning)
    }

    @Test
    fun `tapping a found radio connects to it and clears the list`() {
        val radio = FoundRadio("T-Echo", "AA:01", -80)
        link.foundRadios = listOf(radio)
        viewModel.onAction(RadioAction.OnClickScan)
        idle()

        viewModel.onAction(RadioAction.OnClickFoundRadio(radio))
        idle()

        assertEquals(listOf(radio), link.connectedTo)
        assertTrue(state.foundRadios.isEmpty())
        assertEquals(RadioState.Connected, state.radioState)
    }

    @Test
    fun `disconnect is passed to the radio`() {
        link.state.value = RadioState.Connected

        viewModel.onAction(RadioAction.OnClickDisconnect)
        idle()

        assertEquals(RadioState.Disconnected, state.radioState)
    }

    @Test
    fun `picking an exit keeps its radio id and writes it to the log`() {
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true))

        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        assertEquals(EXIT, settings.exitId.value)
        assertEquals(EXIT, state.exitId)
        assertTrue(state.logLines.single().endsWith("Sender: exit set to Exit radio"))
    }

    @Test
    fun `the exit switch needs no restart on a phone that runs its node`() {
        viewModel.onAction(RadioAction.OnToggleExit(true))
        idle()

        assertTrue(state.isExit)
        assertFalse(state.needsRestart)
    }

    @Test
    fun `sender only asks for a restart and turns the exit off`() {
        viewModel.onAction(RadioAction.OnToggleExit(true))
        viewModel.onAction(RadioAction.OnToggleSenderOnly(true))
        idle()

        assertTrue(state.isSenderOnly)
        assertFalse(state.isExit)
        assertTrue(state.needsRestart)
    }

    @Test
    fun `becoming an exit on a sender only phone asks for a restart`() {
        settings.setSenderOnly(true)
        idle()

        viewModel.onAction(RadioAction.OnToggleExit(true))
        idle()

        assertTrue(state.isExit)
        assertTrue(state.needsRestart)
    }

    @Test
    fun `a refused Bluetooth permission is explained`() {
        viewModel.onAction(RadioAction.OnBluetoothPermissionDenied)
        idle()

        assertTrue(state.scanMessage.contains("Bluetooth permission"))
    }

    @Test
    fun `a new pairing code is shown first and set only once confirmed`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        idle()

        assertEquals(CODE, state.pairingCodeOffer)
        assertTrue("nothing set before the user confirms", link.pairingCodes.isEmpty())

        viewModel.onAction(RadioAction.OnConfirmPairingCode)
        idle()

        assertEquals(listOf(CODE), link.pairingCodes)
        assertNull(state.pairingCodeOffer)
        assertEquals(RadioViewModel.pairingMessage(PairingCodeResult.SET, CODE), state.pairingMessage)
        assertTrue(state.pairingMessage.contains("$CODE"))
    }

    @Test
    fun `the pairing code never goes to the log`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode)
        idle()

        assertTrue(state.logLines.any { it.contains("pairing code") })
        assertTrue(state.logLines.none { it.contains("$CODE") })
    }

    @Test
    fun `a cancelled pairing code is never set`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnCancelPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode)
        idle()

        assertTrue(link.pairingCodes.isEmpty())
        assertNull(state.pairingCodeOffer)
    }

    @Test
    fun `a second tap while the code is being set sends it once`() {
        val answer = CompletableDeferred<PairingCodeResult>()
        link.onSetPairingCode = { answer.await() }
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode)
        idle()
        assertTrue(state.isSettingPairingCode)

        viewModel.onAction(RadioAction.OnConfirmPairingCode)
        answer.complete(PairingCodeResult.SET)
        idle()

        assertEquals(listOf(CODE), link.pairingCodes)
        assertFalse(state.isSettingPairingCode)
    }

    @Test
    fun `an unconfirmed pairing code keeps the code on screen`() {
        link.onSetPairingCode = { PairingCodeResult.NOT_CONFIRMED }
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode)
        idle()

        assertEquals(RadioViewModel.pairingMessage(PairingCodeResult.NOT_CONFIRMED, CODE), state.pairingMessage)
        assertTrue(state.pairingMessage.contains("$CODE"))
    }

    @Test
    fun `a failed pairing code call counts as not confirmed`() {
        link.onSetPairingCode = { error("the radio went away") }
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode)
        idle()

        assertEquals(RadioViewModel.pairingMessage(PairingCodeResult.NOT_CONFIRMED, CODE), state.pairingMessage)
        assertFalse(state.isSettingPairingCode)
    }

    private companion object {
        const val EXIT = 0x0000_00E1L
        const val CODE = 482_913
    }
}
