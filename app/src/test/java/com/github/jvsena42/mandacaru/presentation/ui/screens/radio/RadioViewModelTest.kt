package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.MempoolCheck
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.offgrid.RadioChoice
import com.github.jvsena42.mandacaru.data.offgrid.install.BegunInstall
import com.github.jvsena42.mandacaru.data.offgrid.install.BluetoothWay
import com.github.jvsena42.mandacaru.data.offgrid.install.CableRadio
import com.github.jvsena42.mandacaru.data.offgrid.install.CableWay
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallResult
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallState
import com.github.jvsena42.mandacaru.data.offgrid.install.RadioImage
import com.github.jvsena42.mandacaru.data.offgrid.install.RadioInstaller
import com.github.jvsena42.mandacaru.data.offgrid.install.RadioReading
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.data.offgrid.RadioNames
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNameResult
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.CompletableDeferred
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    private val prefs = MapPreferences()

    /** The codes the view model is handed, in turn; a second one would show a code made again. */
    private val codes = listOf(CODE, 111_111)
    private var codesMade = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        link = FakeRadioLink()
        link.state.value = RadioState.Disconnected
        settings = OffgridSettings(prefs, scope)
        log = RadioLog()
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", Pairing.DEFAULT_CODE)
        viewModel = RadioViewModel(link, settings, log, newPairingCode = { codes[codesMade++] })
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
    fun `on Reticulum a region the radio did not take is said to send nothing`() {
        fun said(result: RadioSettingResult) = RadioViewModel.regionMessage(result, RADIO, "JP", RadioKind.RETICULUM)
        assertTrue(said(RadioSettingResult.NOT_CONFIRMED).contains("sends nothing through it"))
        assertTrue(RadioSettingResult.entries.none { said(it).contains("restart") || said(it).contains("may use it") })
    }

    @Test
    fun `a role the phone could not save is said on the screen and in the log`() {
        prefs.isFull = true
        viewModel.onAction(RadioAction.OnToggleSenderOnly(true))
        idle()
        assertEquals(setOf(OffgridSettings.Choice.ROLE), state.notKept)
        assertTrue(log.lines.value.last().contains("Couldn't save this phone's role"))
        settings.setRadioAddress("AA:BB:CC:DD:EE:01")
        idle()
        assertTrue(log.lines.value.last().contains("Couldn't save the radio you picked"))

        prefs.isFull = false
        val lines = log.lines.value.size
        viewModel.onAction(RadioAction.OnToggleSenderOnly(true))
        idle()
        assertEquals(setOf(OffgridSettings.Choice.RADIO), state.notKept)
        assertEquals("nothing is said of a choice that was saved", lines, log.lines.value.size)
    }

    @Test
    fun `RNode put on over a cable, then the radio found and connected`() {
        val forgotten = mutableListOf<String>()
        val installer = RadioInstaller(
            bluetooth = object : BluetoothWay {
                override fun radios() = emptyFlow<FoundRadio>()
                override suspend fun read(radio: FoundRadio) = RadioReading.NotRead("")
                override suspend fun forgetPairing(address: String) {
                    forgotten += address
                }

                override suspend fun install(address: String, image: RadioImage, isWaiting: Boolean, onPercent: (Int) -> Unit) =
                    error("not asked for")
            },
            cable = object : CableWay {
                override suspend fun find(onProblem: (String) -> Unit) = CableRadio("/dev/1", 1, 2, "T-Echo v1.0")
                override suspend fun install(radio: CableRadio, image: RadioImage, onPercent: (Int) -> Unit) = InstallResult.Installed
            },
            begun = BegunInstall(read = { null }, write = { true }),
            log = log,
            image = { RadioImage(byteArrayOf(1, 2, 3, 4), ByteArray(12) + byteArrayOf(0xC3.toByte(), 0x89.toByte())) },
            letGoOfRadio = {},
            scope = scope,
        )
        val model = RadioViewModel(link, settings, log, installer = installer)
        scope.launch { model.uiState.collect {} }
        idle()
        assertEquals(InstallState.Off, model.uiState.value.install)
        model.onAction(RadioAction.OnClickInstall)
        idle()
        assertEquals(InstallState.Choosing(), model.uiState.value.install)
        model.onAction(RadioAction.OnInstallByCable)
        idle()
        model.onAction(RadioAction.OnConfirmInstall)
        idle()
        assertEquals(InstallState.Done(null), model.uiState.value.install)
        model.onAction(RadioAction.OnClickFoundRadio(FoundRadio("RNode 1234", "AA:01", rssi = null)))
        idle()
        assertEquals("it can be another radio", emptyList<String>(), forgotten)
        assertEquals(InstallState.Off, model.uiState.value.install)
    }

    @Test
    fun `another kind of radio is only used after a restart, and one that can't be kept is said`() {
        var canKeep = true
        val choice = RadioChoice(read = { null }, write = { canKeep })
        val model = RadioViewModel(link, settings, log, choice = choice)
        scope.launch { model.uiState.collect {} }
        idle()
        assertEquals(RadioKind.MESHTASTIC to RadioKind.MESHTASTIC, model.uiState.value.run { kind to chosenKind })

        model.onAction(RadioAction.OnPickKind(RadioKind.RETICULUM))
        idle()
        assertEquals(RadioKind.MESHTASTIC to RadioKind.RETICULUM, model.uiState.value.run { kind to chosenKind })

        canKeep = false
        model.onAction(RadioAction.OnPickKind(RadioKind.MESHTASTIC))
        idle()
        assertEquals(RadioKind.RETICULUM, model.uiState.value.chosenKind)
        assertTrue(log.lines.value.last().contains("could not be kept"))
    }

    @Test
    fun `checking the picked exit shows the network its node runs`() {
        link.state.value = RadioState.Connected
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        viewModel.onAction(RadioAction.OnClickCheckExit)
        // Not idle: that would run the wait for the answer out.
        dispatcher.scheduler.runCurrent()
        assertTrue(state.isCheckingExit)
        val (to, bytes) = link.sent.last()
        val ask = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(bytes)
            as com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.StatusAsk
        assertEquals(EXIT, to)
        scope.launch {
            link.receive(
                EXIT,
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                    com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Status(
                        ask.attempt,
                        com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.BITCOIN.code,
                    ),
                ),
            )
        }
        dispatcher.scheduler.runCurrent()
        // An exit that sends no fee rates is waited for a few seconds more after its status.
        dispatcher.scheduler.advanceTimeBy(com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.FEE_RATES_WAIT_MS)
        dispatcher.scheduler.runCurrent()

        assertFalse(state.isCheckingExit)
        assertTrue(state.exitCheckText, state.exitCheckText.contains("runs on bitcoin (mainnet)"))
        assertTrue(state.exitCheckText, state.exitCheckText.contains("This exit sent no fee rates."))
    }

    @Test
    fun `fee rates sent with the status are kept for the send form, with the exit that sent them`() {
        val rates = ExitFeeRates(elapsedMs = { 1_000_000L }, wallMs = { 1_000_000L })
        val withRates = RadioViewModel(link, settings, log, checker = ExitChecker(link, settings, log, rates))
        scope.launch { withRates.uiState.collect {} }
        link.state.value = RadioState.Connected
        withRates.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        withRates.onAction(RadioAction.OnClickCheckExit)
        dispatcher.scheduler.runCurrent()
        val ask = OffgridCodec.decode(link.sent.last().second) as OffgridMessage.StatusAsk
        scope.launch {
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.FeeRates(ask.attempt, OffgridNetwork.BITCOIN.code, 30, 15, 3, 1, 10)))
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(ask.attempt, OffgridNetwork.BITCOIN.code)))
        }
        dispatcher.scheduler.runCurrent()

        assertEquals(ExitFeeRates.Heard(EXIT, OffgridNetwork.BITCOIN, 30, 15, 1, 990_000L), rates.last.value)
        assertTrue(withRates.uiState.value.exitCheckText.contains("It sent fee rates"))
    }

    @Test
    fun `an ask from the send form shows here, and a second ask waits for the first`() {
        val rates = ExitFeeRates(elapsedMs = { 1_000_000L }, wallMs = { 1_000_000L })
        val checker = ExitChecker(link, settings, log, rates)
        val withChecker = RadioViewModel(link, settings, log, checker = checker)
        scope.launch { withChecker.uiState.collect {} }
        link.state.value = RadioState.Connected
        withChecker.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        // The send form's button runs the same shared check.
        scope.launch { checker.check() }
        dispatcher.scheduler.runCurrent()
        assertTrue(withChecker.uiState.value.isCheckingExit)
        val asksBefore = link.sent.size
        withChecker.onAction(RadioAction.OnClickCheckExit)
        dispatcher.scheduler.runCurrent()
        assertEquals("no second ask while one runs", asksBefore, link.sent.size)

        val ask = OffgridCodec.decode(link.sent.last().second) as OffgridMessage.StatusAsk
        scope.launch {
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.FeeRates(ask.attempt, OffgridNetwork.BITCOIN.code, 30, 15, 3, 1, 10)))
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(ask.attempt, OffgridNetwork.BITCOIN.code)))
        }
        dispatcher.scheduler.runCurrent()

        assertEquals(15, rates.last.value?.halfHourTenths)
        assertFalse(withChecker.uiState.value.isCheckingExit)
        assertTrue(withChecker.uiState.value.exitCheckText.contains("It sent fee rates"))
    }

    @Test
    fun `an exit that later says its node runs another network keeps no earlier fee rates`() {
        val rates = ExitFeeRates(elapsedMs = { 1_000_000L }, wallMs = { 1_000_000L })
        rates.put(EXIT, OffgridNetwork.BITCOIN, OffgridMessage.FeeRates(1, OffgridNetwork.BITCOIN.code, 30, 15, 3, 1, 10))
        val withRates = RadioViewModel(link, settings, log, checker = ExitChecker(link, settings, log, rates))
        scope.launch { withRates.uiState.collect {} }
        link.state.value = RadioState.Connected
        withRates.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        withRates.onAction(RadioAction.OnClickCheckExit)
        dispatcher.scheduler.runCurrent()
        val ask = OffgridCodec.decode(link.sent.last().second) as OffgridMessage.StatusAsk
        scope.launch {
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.FeeRates(ask.attempt, OffgridNetwork.BITCOIN.code, 30, 15, 3, 1, 10)))
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(ask.attempt, OffgridNetwork.SIGNET.code)))
        }
        dispatcher.scheduler.runCurrent()

        assertEquals(null, rates.last.value)
    }

    @Test
    fun `the server switch reads as on by default and is kept when turned off`() {
        val server = MempoolCheck(prefs, { 0L }) { _, _ -> null }
        val withServer = RadioViewModel(link, settings, log, server = server)
        scope.launch { withServer.uiState.collect {} }
        idle()
        assertEquals(true, withServer.uiState.value.usesServer)

        withServer.onAction(RadioAction.OnToggleServer(false))
        idle()

        assertEquals(false, withServer.uiState.value.usesServer)
        assertEquals("off", prefs.strings[PreferenceKeys.OFFGRID_USE_SERVER])
    }

    @Test
    fun `an exit on another network, or with no node, is shown as a problem`() {
        val other = exitCheckOf(
            EXIT,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.ExitStatus.Answered(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.BITCOIN,
                hasNode = true,
            ),
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.SIGNET,
        )
        val none = exitCheckOf(
            EXIT,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.ExitStatus.Answered(null, hasNode = false),
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.SIGNET,
        )

        assertTrue(other.isProblem && other.text.contains("this phone is set to signet"))
        assertTrue(none.isProblem && none.text.contains("no node runs"))
    }

    @Test
    fun `a scan lists each radio once, in the order first seen, with its latest signal`() {
        link.foundRadios = listOf(
            FoundRadio("T-Echo", "AA:01", -80),
            FoundRadio("T-Beam", "AA:02", -70),
            FoundRadio("T-Echo", "AA:01", -60),
        )

        viewModel.onAction(RadioAction.OnClickScan)
        idle()

        assertEquals(listOf("AA:01", "AA:02"), state.foundRadios.map { it.address })
        assertEquals(-60, state.foundRadios.first().rssi)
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
        assertEquals(radio.address, prefs.strings[PreferenceKeys.OFFGRID_RADIO_ADDRESS])
    }

    @Test
    fun `disconnect is passed to the radio and forgets it`() {
        link.state.value = RadioState.Connected
        prefs.strings[PreferenceKeys.OFFGRID_RADIO_ADDRESS] = "AA:01"

        viewModel.onAction(RadioAction.OnClickDisconnect)
        idle()

        assertEquals(RadioState.Disconnected, state.radioState)
        assertEquals("", prefs.strings[PreferenceKeys.OFFGRID_RADIO_ADDRESS])
    }

    @Test
    fun `picking an exit keeps its radio id and writes it to the log`() {
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true))

        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        assertEquals(EXIT, settings.exitId.value)
        assertEquals(EXIT, state.exitId)
        assertEquals(1, state.logLines.count { it.endsWith("Sender: exit set to Exit radio") })
    }

    @Test
    fun `on Reticulum only what is listed as an exit can be picked`() {
        val phone = RadioId.reticulum("ab".repeat(16))!!
        // Someone who wrote to this phone while it was an exit, still in the list.
        link.nodes.value = listOf(RadioNode(phone, "abababab", hasKey = true))
        viewModel.onAction(RadioAction.OnPickExit(phone))
        idle()
        assertEquals(null, settings.exitId.value)
        assertTrue(log.lines.value.last().contains("wasn't picked"))

        link.nodes.value = emptyList()
        viewModel.onAction(RadioAction.OnPickExit(phone))
        idle()
        assertEquals(null, settings.exitId.value)

        link.nodes.value = listOf(RadioNode(phone, "abababab btc exit", hasKey = true))
        viewModel.onAction(RadioAction.OnPickExit(phone))
        idle()
        assertEquals(phone, settings.exitId.value)
    }

    @Test
    fun `picking an exit asks it at once which network it runs`() {
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true))

        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        // Not idle: that would run the wait for the answer out.
        dispatcher.scheduler.runCurrent()

        assertTrue(state.isCheckingExit)
        val (to, bytes) = link.sent.single()
        assertEquals(EXIT, to)
        assertTrue(OffgridCodec.decode(bytes) is OffgridMessage.StatusAsk)
        idle()
        assertFalse(state.isCheckingExit)
        assertTrue(state.exitCheckText, state.exitCheckText.startsWith("No answer from this radio"))
        // What to do next is said for a radio that may be a stranger's, not only for an own exit.
        assertTrue(state.exitCheckText, state.exitCheckText.contains("pick another"))
    }

    @Test
    fun `a second pick stops the first check and gets its own answer`() {
        val checker = ExitChecker(link, settings, log)
        viewModel = RadioViewModel(link, settings, log, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true), RadioNode(OTHER_EXIT, "Other exit", hasKey = true))

        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        // The same exit tapped again while its check runs: nothing more is sent.
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(EXIT), link.sent.map { it.first })

        viewModel.onAction(RadioAction.OnPickExit(OTHER_EXIT))
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf(EXIT, OTHER_EXIT), link.sent.map { it.first })
        assertTrue(state.isCheckingExit)
        val first = OffgridCodec.decode(link.sent.first().second) as OffgridMessage.StatusAsk
        val second = OffgridCodec.decode(link.sent.last().second) as OffgridMessage.StatusAsk

        // The first exit answers late, for the ask that was stopped: it is not taken for the new pick.
        scope.launch { link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(first.attempt, OffgridNetwork.SIGNET.code))) }
        dispatcher.scheduler.runCurrent()
        // Long enough for the first ask to end with that answer, had it not been stopped: it wrote nothing.
        dispatcher.scheduler.advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS)
        dispatcher.scheduler.runCurrent()
        assertNull(checker.last.value)
        assertEquals(0, state.logLines.count { it.contains("Sender: exit check") })
        assertTrue(state.isCheckingExit)
        assertEquals("", state.exitCheckText)

        scope.launch { link.receive(OTHER_EXIT, OffgridCodec.encode(OffgridMessage.Status(second.attempt, OffgridNetwork.BITCOIN.code))) }
        dispatcher.scheduler.runCurrent()
        dispatcher.scheduler.advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS)
        dispatcher.scheduler.runCurrent()

        assertFalse(state.isCheckingExit)
        assertEquals(OTHER_EXIT, state.exitId)
        assertTrue(state.exitCheckText, state.exitCheckText.contains("runs on bitcoin (mainnet)"))
        // One check ended, the second pick's.
        assertEquals(OTHER_EXIT, checker.last.value?.exitId)
        assertEquals(1, state.logLines.count { it.contains("Sender: exit check") })
    }

    @Test
    fun `a check that names something to do on the exit phone also says what to do with a stranger's exit`() {
        val noNode = exitCheckOf(EXIT, OffgridSender.ExitStatus.Answered(null, hasNode = false, feeRates = null), OffgridNetwork.BITCOIN)
        val unknown = exitCheckOf(EXIT, OffgridSender.ExitStatus.Answered(null, hasNode = true, feeRates = null), OffgridNetwork.BITCOIN)
        val other = exitCheckOf(
            EXIT,
            OffgridSender.ExitStatus.Answered(OffgridNetwork.SIGNET, hasNode = true, feeRates = null),
            OffgridNetwork.BITCOIN,
        )
        listOf(noNode, unknown, other).forEach {
            assertTrue(it.text, it.isProblem)
            assertTrue(it.text, it.text.endsWith("If this is someone else's exit, pick another."))
        }
        // No problem, nothing to do: the line is not added.
        val fine = exitCheckOf(
            EXIT,
            OffgridSender.ExitStatus.Answered(OffgridNetwork.BITCOIN, hasNode = true, feeRates = null),
            OffgridNetwork.BITCOIN,
        )
        assertFalse(fine.text, fine.text.contains("someone else"))
    }

    @Test
    fun `an exit whose key changed is said so until the user trusts the new key`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        viewModel = RadioViewModel(link, settings, RadioLog(), exitKeys = keys)
        scope.launch { viewModel.uiState.collect {} }
        fun heard(key: String) { link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = key)) }
        heard("07")
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()
        assertEquals(null, state.changedExitKey)

        heard("08")
        // Tapping the same exit again is not trusting its new key.
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()
        assertEquals("08", state.changedExitKey)

        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        idle()
        assertEquals(null, state.changedExitKey)
    }

    @Test
    fun `an exit picked while an earlier pick waited for its key to be saved stays picked`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        viewModel = RadioViewModel(link, settings, RadioLog(), exitKeys = keys)
        scope.launch { viewModel.uiState.collect {} }
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"), RadioNode(OTHER_EXIT, "Other exit", hasKey = false))
        idle()
        val gate = CompletableDeferred<Unit>()
        prefs.beforeRead = { gate.await() }

        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        viewModel.onAction(RadioAction.OnPickExit(OTHER_EXIT))
        dispatcher.scheduler.runCurrent()
        assertEquals(OTHER_EXIT, state.exitId)
        prefs.beforeRead = {}
        gate.complete(Unit)
        idle()

        assertEquals(OTHER_EXIT, state.exitId)
        // Only the exit picked last was asked.
        assertEquals(listOf(OTHER_EXIT), link.sent.map { it.first }.distinct())
    }

    @Test
    fun `trusting a changed key asks the exit again, so the key warning does not stay`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        viewModel = RadioViewModel(link, settings, RadioLog(), exitKeys = keys)
        scope.launch { viewModel.uiState.collect {} }
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "08"))
        val delivered = link.onSend
        link.onSend = { _, _ -> com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Failed(com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason.KEY_CHANGED) }
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()
        assertTrue(state.exitCheckText, state.exitCheckText.contains("key has changed"))
        val asked = link.sent.size

        link.onSend = delivered
        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        idle()

        assertEquals(asked + 1, link.sent.size)
        assertFalse(state.exitCheckText, state.exitCheckText.contains("key has changed"))
    }

    @Test
    fun `a key accepted while the exit's check still runs stops that check and asks again`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        val checker = ExitChecker(link, settings, log)
        viewModel = RadioViewModel(link, settings, log, exitKeys = keys, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"))
        idle()
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        val first = OffgridCodec.decode(link.sent.single().second) as OffgridMessage.StatusAsk
        // The exit answers under the key kept for it, and the check waits for its fee rates.
        scope.launch { link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(first.attempt, OffgridNetwork.BITCOIN.code))) }
        dispatcher.scheduler.runCurrent()
        assertTrue(state.isCheckingExit)

        // The radio gives another key now, and the user accepts it while that check still runs.
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "08"))
        dispatcher.scheduler.runCurrent()
        assertEquals("08", state.changedExitKey)
        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        dispatcher.scheduler.runCurrent()

        assertEquals(listOf(EXIT, EXIT), link.sent.map { it.first })
        val second = OffgridCodec.decode(link.sent.last().second) as OffgridMessage.StatusAsk
        // Long enough for the first ask to end with its answer, had it not been stopped: it wrote nothing.
        dispatcher.scheduler.advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS)
        dispatcher.scheduler.runCurrent()
        assertNull(checker.last.value)
        assertEquals(0, state.logLines.count { it.contains("Sender: exit check") })
        assertTrue(state.isCheckingExit)
        assertEquals("", state.exitCheckText)

        // What is shown is the answer to the ask made after the key was accepted.
        scope.launch { link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(second.attempt, OffgridMessage.Status.NO_NODE))) }
        dispatcher.scheduler.runCurrent()
        dispatcher.scheduler.advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS)
        dispatcher.scheduler.runCurrent()
        assertFalse(state.isCheckingExit)
        assertFalse(state.exitCheckText, state.exitCheckText.contains("runs on bitcoin (mainnet)"))
        assertEquals(1, state.logLines.count { it.contains("Sender: exit check") })
    }

    @Test
    fun `accepting a new key drops the answer and the fee rates heard under the earlier one`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        val rates = ExitFeeRates(elapsedMs = { 0L }, wallMs = { 0L })
        val checker = ExitChecker(link, settings, log, rates)
        viewModel = RadioViewModel(link, settings, log, exitKeys = keys, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"))
        idle()
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        val first = OffgridCodec.decode(link.sent.single().second) as OffgridMessage.StatusAsk
        scope.launch {
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(first.attempt, OffgridNetwork.BITCOIN.code)))
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.FeeRates(first.attempt, OffgridNetwork.BITCOIN.code, 25, 9, 3, 1, 60)))
        }
        dispatcher.scheduler.runCurrent()
        assertEquals(EXIT, rates.last.value?.exitId)
        assertEquals(EXIT, checker.last.value?.exitId)

        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "08"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        dispatcher.scheduler.runCurrent()

        // The exit is asked again and has not answered: nothing it said before is left.
        assertEquals(2, link.sent.size)
        assertNull(rates.last.value)
        assertNull(checker.last.value)
        assertEquals("", state.exitCheckText)
    }

    @Test
    fun `a key accepted for an exit that is no longer the picked one drops its rates and asks nobody`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        val rates = ExitFeeRates(elapsedMs = { 0L }, wallMs = { 0L })
        val checker = ExitChecker(link, settings, log, rates)
        viewModel = RadioViewModel(link, settings, log, exitKeys = keys, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"), RadioNode(OTHER_EXIT, "Other exit", hasKey = false))
        idle()
        rates.put(EXIT, OffgridNetwork.BITCOIN, OffgridMessage.FeeRates(1, OffgridNetwork.BITCOIN.code, 25, 9, 3, 1, 60))
        viewModel.onAction(RadioAction.OnPickExit(OTHER_EXIT))
        idle()
        val asked = link.sent.size

        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        idle()

        assertNull(rates.last.value)
        assertEquals(asked, link.sent.size)
        assertEquals(OTHER_EXIT, state.exitId)
    }

    @Test
    fun `a new key that can't be saved drops nothing the exit said and asks nobody`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        val rates = ExitFeeRates(elapsedMs = { 0L }, wallMs = { 0L })
        val checker = ExitChecker(link, settings, log, rates)
        viewModel = RadioViewModel(link, settings, log, exitKeys = keys, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"))
        idle()
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        val first = OffgridCodec.decode(link.sent.single().second) as OffgridMessage.StatusAsk
        scope.launch {
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(first.attempt, OffgridNetwork.BITCOIN.code)))
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.FeeRates(first.attempt, OffgridNetwork.BITCOIN.code, 25, 9, 3, 1, 60)))
        }
        idle()
        val said = checker.last.value
        assertEquals(EXIT, said?.exitId)
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "08"))
        idle()
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        idle()
        prefs.failReads = false

        assertEquals(1, link.sent.size)
        assertEquals(EXIT, rates.last.value?.exitId)
        assertEquals(said, checker.last.value)
        assertEquals("08", state.changedExitKey)
        assertTrue(state.logLines.last(), state.logLines.last().contains("couldn't save the new key"))
    }

    @Test
    fun `a key accepted for an exit no longer picked drops the last check of it too`() {
        val checker = ExitChecker(link, settings, log)
        viewModel = RadioViewModel(link, settings, log, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true))
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        val first = OffgridCodec.decode(link.sent.single().second) as OffgridMessage.StatusAsk
        scope.launch { link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(first.attempt, OffgridNetwork.BITCOIN.code))) }
        idle()
        assertEquals(EXIT, checker.last.value?.exitId)
        // Another exit becomes the picked one with no check of it yet.
        settings.setExitId(OTHER_EXIT)

        scope.launch { checker.keyAccepted(EXIT) }
        idle()

        assertNull(checker.last.value)
        assertEquals(1, link.sent.size)
        assertEquals(mapOf(EXIT to 1), checker.keyAccepts.value)
    }

    @Test
    fun `what an exit said under its earlier key is dropped even when the screen that accepted the key goes away`() {
        val rates = ExitFeeRates(elapsedMs = { 0L }, wallMs = { 0L })
        val checker = ExitChecker(link, settings, log, rates)
        settings.setExitId(EXIT)
        val asking = scope.launch { checker.check() }
        dispatcher.scheduler.runCurrent()
        assertEquals(1, link.sent.size)
        rates.put(EXIT, OffgridNetwork.BITCOIN, OffgridMessage.FeeRates(1, OffgridNetwork.BITCOIN.code, 25, 9, 3, 1, 60))

        // Runs up to its wait for the running ask to end, and the caller is stopped right there.
        val accepting = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { checker.keyAccepted(EXIT) }
        assertTrue(accepting.isActive)
        accepting.cancel()
        idle()

        assertTrue(asking.isCompleted)
        assertNull(rates.last.value)
        assertEquals(mapOf(EXIT to 1), checker.keyAccepts.value)
        // Nobody is asked here: that is the caller's next step.
        assertEquals(1, link.sent.size)
        assertFalse(checker.isChecking.value)
    }

    @Test
    fun `a check that waited for a stopped ask asks nobody once another exit is the picked one`() {
        val checker = ExitChecker(link, settings, log)
        val held = CompletableDeferred<Unit>()
        // The first ask cannot end until its send returns, so the next check has to wait for it.
        link.onSend = { _, _ ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { held.await() }
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered
        }
        settings.setExitId(EXIT)
        scope.launch { checker.check() }
        dispatcher.scheduler.runCurrent()
        settings.setExitId(OTHER_EXIT)
        val waiting = scope.launch { checker.check() }
        dispatcher.scheduler.runCurrent()
        assertTrue(waiting.isActive)

        // Picked back while that check waits: the check made for the other exit is no longer wanted.
        settings.setExitId(EXIT)
        held.complete(Unit)
        idle()

        assertEquals(listOf(EXIT), link.sent.map { it.first })
        assertFalse(checker.isChecking.value)
    }

    @Test
    fun `a key accepted as the screen goes away is still saved, and what the exit said before is dropped`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        val rates = ExitFeeRates(elapsedMs = { 0L }, wallMs = { 0L })
        val checker = ExitChecker(link, settings, log, rates)
        viewModel = RadioViewModel(link, settings, log, exitKeys = keys, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"))
        idle()
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        val first = OffgridCodec.decode(link.sent.single().second) as OffgridMessage.StatusAsk
        scope.launch {
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(first.attempt, OffgridNetwork.BITCOIN.code)))
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.FeeRates(first.attempt, OffgridNetwork.BITCOIN.code, 25, 9, 3, 1, 60)))
        }
        idle()
        assertEquals(EXIT, rates.last.value?.exitId)
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "08"))
        idle()
        val saving = CompletableDeferred<Unit>()
        prefs.beforeRead = { saving.await() }

        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        dispatcher.scheduler.runCurrent()
        // The screen goes away while the key is on its way to storage.
        viewModel.viewModelScope.cancel()
        prefs.beforeRead = {}
        saving.complete(Unit)
        idle()

        assertEquals("08", keys.known.value[EXIT])
        assertNull(rates.last.value)
        assertNull(checker.last.value)
        assertTrue(log.lines.value.last(), log.lines.value.last().contains("new key accepted"))
        // Asking the exit again was this screen's next step, and it stopped with the screen.
        assertEquals(1, link.sent.size)
    }

    @Test
    fun `a key save that reports an error after it took effect counts as saved`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        val rates = ExitFeeRates(elapsedMs = { 0L }, wallMs = { 0L })
        val checker = ExitChecker(link, settings, log, rates)
        viewModel = RadioViewModel(link, settings, log, exitKeys = keys, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"))
        idle()
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        val first = OffgridCodec.decode(link.sent.single().second) as OffgridMessage.StatusAsk
        scope.launch {
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.Status(first.attempt, OffgridNetwork.BITCOIN.code)))
            link.receive(EXIT, OffgridCodec.encode(OffgridMessage.FeeRates(first.attempt, OffgridNetwork.BITCOIN.code, 25, 9, 3, 1, 60)))
        }
        idle()
        assertEquals(EXIT, rates.last.value?.exitId)
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "08"))
        idle()
        assertEquals("08", state.changedExitKey)
        prefs.failAfterWrite = true

        viewModel.onAction(RadioAction.OnTrustExitKey(EXIT, "08"))
        dispatcher.scheduler.runCurrent()
        prefs.failAfterWrite = false

        // The new key is the kept one, so what the exit said under the earlier one is gone and it is asked again.
        assertTrue(prefs.strings.values.any { it.contains("08") })
        assertNull(rates.last.value)
        assertNull(state.changedExitKey)
        assertTrue(state.logLines.none { it.contains("couldn't save the new key") })
        assertEquals(2, link.sent.size)
    }

    @Test
    fun `a check waits for an ask to the same exit that was stopped and has not ended yet`() {
        val checker = ExitChecker(link, settings, log)
        val held = CompletableDeferred<Unit>()
        link.onSend = { _, _ ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { held.await() }
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered
        }
        settings.setExitId(EXIT)
        val first = scope.launch { checker.check() }
        dispatcher.scheduler.runCurrent()
        // Its screen went away. The ask is stopped, and cannot end until its send returns.
        first.cancel()
        dispatcher.scheduler.runCurrent()
        assertFalse(first.isCompleted)
        link.onSend = { _, _ -> com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered }

        scope.launch { checker.check() }
        dispatcher.scheduler.runCurrent()
        // Neither skipped as "already running" nor started beside the one that has not ended.
        assertEquals(1, link.sent.size)

        held.complete(Unit)
        dispatcher.scheduler.runCurrent()
        assertEquals(2, link.sent.size)
        assertTrue(checker.isChecking.value)
    }

    @Test
    fun `disconnecting the radio stops a check that still runs`() {
        val checker = ExitChecker(link, settings, log)
        viewModel = RadioViewModel(link, settings, log, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true))
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        assertTrue(state.isCheckingExit)

        viewModel.onAction(RadioAction.OnClickDisconnect)
        dispatcher.scheduler.runCurrent()

        assertFalse(state.isCheckingExit)
        assertEquals(0, state.logLines.count { it.contains("Sender: exit check") })
        assertEquals(1, checker.radioChanges.value)
    }

    @Test
    fun `tapping another radio stops a check that still runs, so the exit can be checked again at once`() {
        val checker = ExitChecker(link, settings, log)
        viewModel = RadioViewModel(link, settings, log, checker = checker)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true))
        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        dispatcher.scheduler.runCurrent()
        assertTrue(state.isCheckingExit)
        assertEquals(1, link.sent.size)

        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T-Echo", "AA:02", -70)))
        dispatcher.scheduler.runCurrent()
        assertFalse(state.isCheckingExit)
        assertEquals(0, state.logLines.count { it.contains("Sender: exit check") })

        viewModel.onAction(RadioAction.OnClickCheckExit)
        dispatcher.scheduler.runCurrent()
        assertEquals(2, link.sent.size)
        assertTrue(state.isCheckingExit)
    }

    @Test
    fun `a check that fails because this phone can't read the exit's kept key says that, not that the radios are too far`() {
        viewModel = RadioViewModel(link, settings, log)
        scope.launch { viewModel.uiState.collect {} }
        link.state.value = RadioState.Connected
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true))
        link.onSend = { _, _ ->
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Failed(com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason.KEY_UNREADABLE)
        }

        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        assertTrue(state.exitCheckText, state.exitCheckText.startsWith("This phone couldn't read the key it keeps for the exit radio"))
        assertFalse(state.exitCheckText, state.exitCheckText.contains("Move the radios closer"))
    }

    @Test
    fun `an exit whose key can't be saved is not picked`() {
        val keys = com.github.jvsena42.mandacaru.data.offgrid.ExitKeys(prefs)
        viewModel = RadioViewModel(link, settings, RadioLog(), exitKeys = keys)
        scope.launch { viewModel.uiState.collect {} }
        link.nodes.value = listOf(RadioNode(EXIT, "Exit radio", hasKey = true, key = "07"))
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnPickExit(EXIT))
        idle()

        assertEquals(null, settings.exitId.value)
        assertTrue(state.logLines.single(), state.logLines.single().contains("wasn't picked"))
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
    fun `Location off asks for it and scans nothing`() {
        link.foundRadios = listOf(FoundRadio("T-Echo", "AA:01", -80))

        viewModel.onAction(RadioAction.OnLocationOff)
        idle()

        assertTrue(state.isLocationOff)
        assertFalse(state.isScanning)
        assertTrue(state.foundRadios.isEmpty())
    }

    @Test
    fun `Location turned on in Settings drops the prompt without a scan`() {
        viewModel.onAction(RadioAction.OnLocationOff)
        idle()

        viewModel.onAction(RadioAction.OnLocationOn)
        idle()

        assertFalse(state.isLocationOff)
        assertFalse(state.isScanning)
    }

    @Test
    fun `a refused permission replaces the Location prompt`() {
        viewModel.onAction(RadioAction.OnLocationOff)
        viewModel.onAction(RadioAction.OnBluetoothPermissionDenied)
        idle()

        assertFalse(state.isLocationOff)
        assertTrue(state.scanMessage.contains("Bluetooth permission"))
    }

    @Test
    fun `scanning again after Location is on drops the prompt`() {
        viewModel.onAction(RadioAction.OnLocationOff)
        idle()

        viewModel.onAction(RadioAction.OnClickScan)
        idle()

        assertFalse(state.isLocationOff)
    }

    private fun offerAndConfirm() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, CODE))
        idle()
    }

    /** An exit phone whose radio gave [name] when asked, with a place to keep old names. */
    private fun exitWithRadioNamed(name: String?, names: RadioNames? = RadioNames(prefs)) {
        link.state.value = RadioState.Connected
        link.nameOnRadio = name
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", Pairing.OWN_CODE, nameRead = name)
        settings.setExitMode(true)
        viewModel = RadioViewModel(link, settings, log, names = names)
        scope.launch { viewModel.uiState.collect {} }
        idle()
    }

    @Test
    fun `naming a radio as an exit shows the new name first and writes nothing`() {
        exitWithRadioNamed("Hilltop station number one")

        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()

        assertEquals(RadioNameOffer(RADIO, "Hilltop station number one", "Hilltop station btc exit", isTakeOff = false), state.nameOffer)
        assertTrue(link.nameWrites.isEmpty())
        assertNull(prefs.strings[PreferenceKeys.OFFGRID_RADIO_NAMES])
    }

    @Test
    fun `the shown name is written once confirmed, after the old name was kept`() {
        exitWithRadioNamed("Hilltop station number one")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop station btc exit"))
        idle()

        assertEquals(listOf(Triple(RADIO, "Hilltop station number one", "Hilltop station btc exit")), link.nameWrites)
        assertEquals("${RADIO.stored()} Hilltop station number one", prefs.strings[PreferenceKeys.OFFGRID_RADIO_NAMES])
        assertNull(state.nameOffer)
        assertFalse(state.isSettingName)
        assertTrue(state.nameMessage, state.nameMessage.contains("\"Hilltop station btc exit\" was sent to radio !a1b2c3d4, which restarts now"))
        assertTrue(state.logLines.last(), state.logLines.last().endsWith("Radio: name Hilltop station btc exit for !a1b2c3d4 sent"))
    }

    @Test
    fun `a name confirmed for one radio is not written to another connected while the old name was kept`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val gate = CompletableDeferred<Unit>()
        prefs.beforeRead = { gate.await() }

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        // Another radio, which gives the same id and the same name.
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T-Echo", "AA:02", -70)))
        prefs.beforeRead = {}
        gate.complete(Unit)
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertFalse(state.isSettingName)
        assertEquals("", state.nameMessage)
    }

    @Test
    fun `nor to another radio connected while the first was asked for its name`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val gate = CompletableDeferred<Unit>()
        link.onNameRead = { gate.await() }

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T-Echo", "AA:02", -70)))
        gate.complete(Unit)
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertFalse(state.isSettingName)
        assertTrue(state.logLines.last(), state.logLines.last().endsWith("not sent, a radio was picked on the Radio tab meanwhile or the exit role was switched"))
        // Nothing is said about the first radio beside the one picked since.
        assertEquals("", state.nameMessage)
    }

    @Test
    fun `nor to the first radio once another was picked and the first picked again meanwhile`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T1000-E", "AA:01", -60)))
        idle()
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        assertNotNull(state.nameOffer)
        val gate = CompletableDeferred<Unit>()
        prefs.beforeRead = { gate.await() }

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        // The yes was taken and waits for the old name to be kept.
        assertTrue(state.isSettingName)
        // Away to another radio and back: the address is the first one's again, the yes is not.
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T-Echo", "AA:02", -70)))
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T1000-E", "AA:01", -60)))
        prefs.beforeRead = {}
        gate.complete(Unit)
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertFalse(state.isSettingName)
        assertEquals("", state.nameMessage)
    }

    @Test
    fun `nor once exit mode went off and on again while the radio was asked for its name`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val gate = CompletableDeferred<Unit>()
        link.onNameRead = { gate.await() }

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnToggleExit(false))
        viewModel.onAction(RadioAction.OnToggleExit(true))
        gate.complete(Unit)
        idle()

        assertTrue(state.isExit)
        assertTrue(link.nameWrites.isEmpty())
        assertTrue(state.nameMessage, state.nameMessage.contains("this phone was switched off as an exit before the name was written"))
    }

    @Test
    fun `a radio is not named once exit mode went off while the old name was kept`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val gate = CompletableDeferred<Unit>()
        prefs.beforeRead = { gate.await() }

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnToggleExit(false))
        prefs.beforeRead = {}
        gate.complete(Unit)
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertFalse(state.isSettingName)
        assertTrue(state.nameMessage, state.nameMessage.contains("this phone was switched off as an exit before the name was written"))
    }

    @Test
    fun `nor once exit mode went off while the radio was asked for its name`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val gate = CompletableDeferred<Unit>()
        link.onNameRead = { gate.await() }

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnToggleExit(false))
        gate.complete(Unit)
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertTrue(state.nameMessage, state.nameMessage.contains("this phone was switched off as an exit before the name was written"))
    }

    @Test
    fun `a radio renamed elsewhere while exit mode went off is told its name changed and offered nothing`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val gate = CompletableDeferred<Unit>()
        link.onNameRead = { gate.await() }
        link.nameOnRadio = "Valley"

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnToggleExit(false))
        gate.complete(Unit)
        idle()

        // No name is offered to a phone that is no exit, and the words point at none.
        assertTrue(link.nameWrites.isEmpty())
        assertNull(state.nameOffer)
        assertTrue(state.nameMessage, state.nameMessage.endsWith("now gives the name \"Valley\", so nothing was sent."))
    }

    @Test
    fun `the exit name still comes off when exit mode goes off meanwhile`() {
        exitWithRadioNamed("Hilltop btc exit")
        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        val gate = CompletableDeferred<Unit>()
        link.onNameRead = { gate.await() }

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnToggleExit(false))
        gate.complete(Unit)
        idle()

        assertEquals(listOf(Triple(RADIO, "Hilltop btc exit", "Hilltop")), link.nameWrites)
    }

    @Test
    fun `an offer leaves the tab and cannot be confirmed until this connection gave the name it was made from`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        assertNotNull(state.nameOffer)

        // The same radio connected again by itself: its name is not read yet.
        link.ownRadio.value = link.ownRadio.value?.copy(nameRead = null, isNameAnswered = false)
        idle()
        assertNull(state.nameOffer)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()

        // The read ended with no name.
        link.ownRadio.value = link.ownRadio.value?.copy(nameRead = null, isNameAnswered = true)
        idle()
        assertNull(state.nameOffer)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()

        // It gives the name the offer was made from: the offer is back, and nothing was written meanwhile.
        link.ownRadio.value = link.ownRadio.value?.copy(nameRead = "Hilltop", isNameAnswered = true)
        idle()
        assertEquals("Hilltop btc exit", state.nameOffer?.to)
        assertTrue(link.nameWrites.isEmpty())

        // It gives another name now.
        link.ownRadio.value = link.ownRadio.value?.copy(nameRead = "Valley", isNameAnswered = true)
        idle()
        assertNull(state.nameOffer)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        assertTrue(link.nameWrites.isEmpty())

        // The offer left behind does not stand in the way of a new one.
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        assertEquals("Valley btc exit", state.nameOffer?.to)
    }

    @Test
    fun `a naming offer left when exit mode went off does not block taking the exit name off`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        viewModel.onAction(RadioAction.OnToggleExit(false))
        idle()
        assertNull(state.nameOffer)
        // Named from another phone meanwhile.
        link.ownRadio.value = link.ownRadio.value?.copy(nameRead = "Hilltop btc exit", isNameAnswered = true)
        idle()

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()

        assertEquals("Hilltop", state.nameOffer?.to)
    }

    @Test
    fun `only the name on screen, for the radio on screen, is ever written`() {
        exitWithRadioNamed("Hilltop")
        // No offer yet: a confirm has nothing to confirm.
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Another btc exit"))
        viewModel.onAction(RadioAction.OnConfirmName(OTHER_RADIO, "Hilltop btc exit"))
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertNotNull(state.nameOffer)
    }

    @Test
    fun `a cancelled name is never written, and a new radio drops the offer`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        viewModel.onAction(RadioAction.OnCancelName)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        assertTrue(link.nameWrites.isEmpty())
        assertNull(state.nameOffer)

        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        assertNotNull(state.nameOffer)
        // Another radio is the connected one now: the offer made for the first is not shown beside it.
        link.ownRadio.value = OwnRadio(OTHER_RADIO, "Other", "JP", nameRead = "Other")
        idle()
        assertNull(state.nameOffer)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        assertTrue(link.nameWrites.isEmpty())
    }

    @Test
    fun `a radio is not renamed when its old name cannot be kept`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        prefs.failReads = false

        assertTrue(link.nameWrites.isEmpty())
        assertTrue(state.nameMessage, state.nameMessage.startsWith("The radio's old name could not be kept on this phone, so nothing was sent"))
        assertNull(state.nameOffer)
    }

    @Test
    fun `a view model with nowhere to keep old names never renames a radio`() {
        exitWithRadioNamed("Hilltop", names = null)
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()

        assertTrue(link.nameWrites.isEmpty())
    }

    @Test
    fun `a radio that gives another name at the write gets nothing written and its new name shown`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        // Renamed from another phone since this connection read the name.
        link.nameOnRadio = "Valley"

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertEquals(RadioNameOffer(RADIO, "Valley", "Valley btc exit", isTakeOff = false), state.nameOffer)
        assertTrue(state.nameMessage, state.nameMessage.contains("now gives the name \"Valley\", so nothing was sent"))

        // The new name, once confirmed, is written from the name the radio has now.
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Valley btc exit"))
        idle()
        assertEquals(listOf(Triple(RADIO, "Valley", "Valley btc exit")), link.nameWrites)
    }

    @Test
    fun `a radio found already named at the write is said so, in its own words`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        link.nameOnRadio = "Hilltop btc exit"

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertNull(state.nameOffer)
        assertEquals("Radio !a1b2c3d4 is already named as an exit. Nothing was sent.", state.nameMessage)
    }

    @Test
    fun `a radio that gives no name at the write, or does not confirm, is said so`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        link.nameOnRadio = null
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        assertTrue(state.nameMessage, state.nameMessage.startsWith("No change was sent to radio !a1b2c3d4"))

        link.nameOnRadio = "Hilltop"
        link.onRename = { RadioNameResult.NotConfirmed }
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        assertTrue(state.nameMessage, state.nameMessage.contains("did not confirm the name \"Hilltop btc exit\": it may have it, or still the earlier name"))

        // A call that throws counts the same: the name may have left. The radio gave its name
        // again first: nothing is known of it after a write.
        link.ownRadio.value = link.ownRadio.value?.copy(nameRead = "Hilltop", isNameAnswered = true)
        var threw = false
        link.onRename = {
            threw = true
            error("link dropped")
        }
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        // The words of the try before are gone, so the ones read below are this try's.
        assertEquals("", state.nameMessage)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        assertTrue(threw)
        assertEquals(2, link.nameWrites.size)
        assertTrue(state.nameMessage, state.nameMessage.contains("did not confirm"))
        assertFalse(state.isSettingName)
    }

    @Test
    fun `a name is not offered while a region is on its way, or for a radio that gave no name`() {
        exitWithRadioNamed("Hilltop")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSetRegion = { gate.await(); RadioSettingResult.SENT }
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        dispatcher.scheduler.runCurrent()
        assertTrue(state.isWritingSetting)

        viewModel.onAction(RadioAction.OnClickNameAsExit)
        dispatcher.scheduler.runCurrent()
        assertNull(state.nameOffer)
        gate.complete(Unit)
        idle()

        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", nameRead = null)
        idle()
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        assertNull(state.nameOffer)
    }

    @Test
    fun `no region or pairing code is written while a name is on its way`() {
        exitWithRadioNamed("Hilltop")
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", Pairing.DEFAULT_CODE, nameRead = "Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onRename = { gate.await(); RadioNameResult.Sent }
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        assertTrue(state.isSettingName)

        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        dispatcher.scheduler.runCurrent()

        assertTrue(link.regionWrites.isEmpty())
        assertNull(state.pairingCodeOffer)
        gate.complete(Unit)
        idle()
        assertFalse(state.isWritingSetting)
    }

    @Test
    fun `a name is not offered once another write started while it was worked out`() {
        exitWithRadioNamed("Hilltop btc exit")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSetRegion = { gate.await(); RadioSettingResult.SENT }

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        // Tapped before the kept name is read.
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        dispatcher.scheduler.runCurrent()

        assertTrue(state.isSettingRegion)
        assertNull(state.nameOffer)
        assertEquals("", state.nameMessage)
        gate.complete(Unit)
        idle()
        assertNull(state.nameOffer)
    }

    @Test
    fun `a kept name that cannot be read is said also while another write is on its way`() {
        exitWithRadioNamed("Hilltop btc exit")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSetRegion = { gate.await(); RadioSettingResult.SENT }
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        dispatcher.scheduler.runCurrent()
        prefs.failReads = false

        assertTrue(state.isSettingRegion)
        assertNull(state.nameOffer)
        assertEquals(RadioViewModel.KEPT_NAME_UNREADABLE, state.nameMessage)
        gate.complete(Unit)
        idle()
    }

    @Test
    fun `an exit name that cannot come off is said so also while another write is on its way`() {
        exitWithRadioNamed("\u3164 btc exit")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSetRegion = { gate.await(); RadioSettingResult.SENT }

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        dispatcher.scheduler.runCurrent()

        assertTrue(state.isSettingRegion)
        assertNull(state.nameOffer)
        assertEquals(RadioViewModel.NOTHING_LEFT_OF_NAME, state.nameMessage)
        gate.complete(Unit)
        idle()
    }

    @Test
    fun `a kept name that cannot be read takes an offer already shown off the tab`() {
        exitWithRadioNamed("Hilltop btc exit")
        // Two taps before the first read ends: the first read works, the second does not.
        prefs.failReadsFrom = prefs.stringReads + 1

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        prefs.failReadsFrom = Int.MAX_VALUE

        assertNull(state.nameOffer)
        assertEquals(RadioViewModel.KEPT_NAME_UNREADABLE, state.nameMessage)
    }

    @Test
    fun `a code or name already offered is not confirmed while another write is on its way`() {
        exitWithRadioNamed("Hilltop")
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", Pairing.DEFAULT_CODE, nameRead = "Hilltop")
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        val code = requireNotNull(state.pairingCodeOffer)
        assertNotNull(state.nameOffer)

        // The name is on its way: the code that was offered before is not written.
        val nameGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onRename = { nameGate.await(); RadioNameResult.NotConfirmed }
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, code))
        dispatcher.scheduler.runCurrent()
        assertTrue(link.pairingCodes.isEmpty())
        nameGate.complete(Unit)
        idle()

        // A region is on its way: the name that was offered before is not written. The radio
        // gave its name again first: nothing is known of it after a write.
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", Pairing.DEFAULT_CODE, nameRead = "Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        assertNotNull(state.nameOffer)
        link.nameWrites.clear()
        val regionGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSetRegion = { regionGate.await(); RadioSettingResult.SENT }
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        dispatcher.scheduler.runCurrent()
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        dispatcher.scheduler.runCurrent()
        assertTrue(link.nameWrites.isEmpty())
        assertFalse(state.isSettingName)
        regionGate.complete(Unit)
        idle()
    }

    @Test
    fun `a kept name that cannot be read when the radio gives another name is said too`() {
        exitWithRadioNamed("Hilltop btc exit")
        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        assertEquals("Hilltop", state.nameOffer?.to)
        // Named again from another phone since, and the kept names cannot be read now.
        link.nameOnRadio = "Valley btc exit"
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop"))
        idle()
        prefs.failReads = false

        assertTrue(link.nameWrites.isEmpty())
        assertNull(state.nameOffer)
        assertTrue(state.nameMessage, state.nameMessage.contains("now gives the name \"Valley btc exit\", so nothing was sent."))
        assertTrue(state.nameMessage, state.nameMessage.endsWith(RadioViewModel.KEPT_NAME_UNREADABLE))
        assertTrue(state.logLines.any { it.endsWith(", and the name kept for it could not be read") })
    }

    @Test
    fun `an exit name found already off is said so alone, the kept name is not read for it`() {
        exitWithRadioNamed("Valley btc exit")
        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        link.nameOnRadio = "Valley"
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Valley"))
        idle()
        prefs.failReads = false

        assertTrue(link.nameWrites.isEmpty())
        assertEquals("The exit name is already off radio !a1b2c3d4. Nothing was sent.", state.nameMessage)
        assertTrue(state.logLines.any { it.endsWith("not sent, the radio's name is now Valley") })
    }

    @Test
    fun `a kept name that cannot be read is not said about another radio connected meanwhile`() {
        exitWithRadioNamed("Hilltop btc exit")
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        // Another radio is the connected one before the read ends.
        link.ownRadio.value = OwnRadio(OTHER_RADIO, "Other", "JP", nameRead = "Other")
        idle()
        prefs.failReads = false

        assertEquals("", state.nameMessage)
        assertNull(state.nameOffer)
    }

    @Test
    fun `an exit name with nothing that draws in front of it is not taken off without a word`() {
        // Named by hand in another app: a blank letter, then the exit part.
        exitWithRadioNamed("\u3164 btc exit")

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()

        assertNull(state.nameOffer)
        assertEquals(RadioViewModel.NOTHING_LEFT_OF_NAME, state.nameMessage)
        assertTrue(link.nameWrites.isEmpty())
    }

    @Test
    fun `a kept name that cannot be read is not said once the user went to another radio`() {
        exitWithRadioNamed("Hilltop btc exit")
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        // Tapped before the read ends. The link still gives the first radio as its own for a moment.
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("Other", "AA:BB", -60)))
        assertEquals(RADIO, link.ownRadio.value?.id)
        idle()
        prefs.failReads = false

        assertEquals("", state.nameMessage)
        assertNull(state.nameOffer)
    }

    @Test
    fun `a radio that gives no name at all at the write is said so in plain words`() {
        val offer = RadioNameOffer(RADIO, "Hilltop", "Hilltop btc exit", isTakeOff = false)
        val text = RadioViewModel.nameMessage(RadioNameResult.Differs(""), offer)
        assertTrue(text, text.contains("now gives no name, so nothing was sent."))
        // The log says the same, with no empty name at its end.
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        link.onRename = { RadioNameResult.Differs("") }
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        idle()
        assertTrue(state.logLines.any { it.endsWith("not sent, the radio now gives no name") })
        assertFalse(text, text.contains("\"\""))
    }

    @Test
    fun `naming is an exit's to do, also for an offer made before the role was turned off`() {
        exitWithRadioNamed("Hilltop")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        assertNotNull(state.nameOffer)

        settings.setExitMode(false)
        idle()
        assertNull(state.nameOffer)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop btc exit"))
        viewModel.onAction(RadioAction.OnCancelName)
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertNull(state.nameOffer)
        // No offer was made behind the screen either: none shows when the role comes back.
        settings.setExitMode(true)
        idle()
        assertNull(state.nameOffer)
    }

    @Test
    fun `a kept name that cannot be read is not taken for none kept`() {
        exitWithRadioNamed("Hilltop station btc exit")
        prefs.strings[PreferenceKeys.OFFGRID_RADIO_NAMES] = "${RADIO.stored()} Hilltop station number one"
        prefs.failReads = true

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        prefs.failReads = false

        // Not offered the cut name in place of the full one it could not read.
        assertNull(state.nameOffer)
        assertEquals(RadioViewModel.KEPT_NAME_UNREADABLE, state.nameMessage)

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        assertEquals("Hilltop station number one", state.nameOffer?.to)
        assertEquals("", state.nameMessage)
    }

    @Test
    fun `an already named radio is offered no second tag`() {
        exitWithRadioNamed("Hilltop btc exit")

        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()

        assertNull(state.nameOffer)
    }

    @Test
    fun `taking the exit name off puts back the name kept when the radio was named`() {
        exitWithRadioNamed("Hilltop station number one")
        viewModel.onAction(RadioAction.OnClickNameAsExit)
        idle()
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop station btc exit"))
        idle()
        // The radio restarted and is connected again: it gives its new name.
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", nameRead = "Hilltop station btc exit")
        idle()

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        assertEquals(
            RadioNameOffer(RADIO, "Hilltop station btc exit", "Hilltop station number one", isTakeOff = true),
            state.nameOffer,
        )
        assertEquals(1, link.nameWrites.size)

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Hilltop station number one"))
        idle()
        assertEquals(Triple(RADIO, "Hilltop station btc exit", "Hilltop station number one"), link.nameWrites.last())
        assertTrue(state.nameMessage, state.nameMessage.contains("\"Hilltop station number one\" was sent"))
    }

    @Test
    fun `any phone can take the exit name off, and with no name kept the tag alone goes`() {
        link.state.value = RadioState.Connected
        link.nameOnRadio = "Valley btc exit"
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", nameRead = "Valley btc exit")
        idle()
        assertFalse(state.isExit)

        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        assertEquals(RadioNameOffer(RADIO, "Valley btc exit", "Valley", isTakeOff = true), state.nameOffer)
        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Valley"))
        idle()

        assertEquals(listOf(Triple(RADIO, "Valley btc exit", "Valley")), link.nameWrites)
    }

    @Test
    fun `a radio whose exit name is already off when asked gets nothing written`() {
        link.state.value = RadioState.Connected
        link.nameOnRadio = "Valley btc exit"
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", nameRead = "Valley btc exit")
        idle()
        viewModel.onAction(RadioAction.OnClickTakeExitNameOff)
        idle()
        link.nameOnRadio = "Valley"

        viewModel.onAction(RadioAction.OnConfirmName(RADIO, "Valley"))
        idle()

        assertTrue(link.nameWrites.isEmpty())
        assertNull(state.nameOffer)
        assertEquals("The exit name is already off radio !a1b2c3d4. Nothing was sent.", state.nameMessage)
    }

    @Test
    fun `a new pairing code is shown first and the shown one is set once confirmed`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        idle()

        assertEquals(CODE, state.pairingCodeOffer)
        assertTrue("nothing set before the user confirms", link.pairingCodes.isEmpty())

        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, CODE))
        idle()

        assertEquals(listOf(RADIO to CODE), link.pairingCodes)
        assertEquals("one code made, not another at confirm", 1, codesMade)
        assertNull(state.pairingCodeOffer)
    }

    @Test
    fun `a sent code is called sent, never set`() {
        offerAndConfirm()

        val message = state.pairingMessage
        assertTrue(message, message.contains("$CODE") && message.contains("!a1b2c3d4"))
        assertTrue(message, message.contains("was sent") && message.contains("Keep the code"))
        assertTrue(message, message.contains("\"custom fixed code\" and no red warning mean it no longer pairs with 123456"))
        assertFalse(message, message.contains("from now on") || message.contains("Done"))
    }

    @Test
    fun `an unconfirmed pairing code says either setting may be in use`() {
        link.onSetPairingCode = { RadioSettingResult.NOT_CONFIRMED }
        offerAndConfirm()

        val message = state.pairingMessage
        assertTrue(message, message.contains("$CODE") && message.contains("did not confirm"))
        assertTrue(message, message.contains("Keep the code") && message.contains("earlier setting"))
    }

    @Test
    fun `a failed pairing code call counts as not confirmed`() {
        link.onSetPairingCode = { error("the radio went away") }
        offerAndConfirm()

        assertTrue(state.pairingMessage, state.pairingMessage.contains("did not confirm"))
        assertFalse(state.isSettingPairingCode)
    }

    @Test
    fun `the pairing code never goes to the log`() {
        offerAndConfirm()

        assertTrue(state.logLines.any { it.contains("pairing code") })
        assertTrue(state.logLines.none { it.contains("$CODE") })
    }

    @Test
    fun `a cancelled pairing code is never set`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnCancelPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, CODE))
        idle()

        assertTrue(link.pairingCodes.isEmpty())
        assertNull(state.pairingCodeOffer)
    }

    @Test
    fun `a code offered for one radio is never set on another`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        link.ownRadio.value = OwnRadio(OTHER_RADIO, "Other radio", "JP", Pairing.DEFAULT_CODE)
        idle()

        assertNull("the offer is not shown beside the other radio", state.pairingCodeOffer)

        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, CODE))
        idle()

        assertEquals("asked only for the radio it was offered for", listOf(RADIO to CODE), link.pairingCodes)
    }

    @Test
    fun `connecting to a radio drops a code not yet set`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T1000-E", "AA:03", -60)))
        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, CODE))
        idle()

        assertTrue(link.pairingCodes.isEmpty())
        assertNull(state.pairingCodeOffer)
    }

    @Test
    fun `disconnecting drops a code not yet set`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnClickDisconnect)
        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, CODE))
        idle()

        assertTrue(link.pairingCodes.isEmpty())
    }

    @Test
    fun `no code is offered with no radio connected`() {
        link.ownRadio.value = null
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        idle()

        assertNull(state.pairingCodeOffer)
        assertEquals(0, codesMade)
    }

    @Test
    fun `a second tap while the code is being set sends it once`() {
        val answer = CompletableDeferred<RadioSettingResult>()
        link.onSetPairingCode = { answer.await() }
        offerAndConfirm()
        assertTrue(state.isSettingPairingCode)

        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, CODE))
        answer.complete(RadioSettingResult.SENT)
        idle()

        assertEquals(listOf(RADIO to CODE), link.pairingCodes)
        assertFalse(state.isSettingPairingCode)
    }

    @Test
    fun `a confirm for a code no longer shown sets nothing`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode(RADIO, 111_111))
        idle()

        assertTrue(link.pairingCodes.isEmpty())
        assertEquals("the shown offer stays", CODE, state.pairingCodeOffer)
    }

    @Test
    fun `an open offer is never replaced by a new one`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        idle()

        assertEquals(CODE, state.pairingCodeOffer)
        assertEquals(1, codesMade)
    }

    @Test
    fun `no new offer while a code is being set, and the late result stays with its radio`() {
        val answer = CompletableDeferred<RadioSettingResult>()
        link.onSetPairingCode = { answer.await() }
        offerAndConfirm()

        // The user moves on to another radio while the first one's write still runs.
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("Other radio", "AA:04", -60)))
        link.ownRadio.value = OwnRadio(OTHER_RADIO, "Other radio", "JP", Pairing.DEFAULT_CODE)
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        idle()
        assertNull(state.pairingCodeOffer)
        assertEquals(1, codesMade)

        answer.complete(RadioSettingResult.SENT)
        idle()

        assertEquals("the first radio's code is not shown beside the other one", "", state.pairingMessage)
        link.ownRadio.value = null
        idle()
        assertEquals("nor while the other radio is still connecting", "", state.pairingMessage)
    }

    @Test
    fun `nothing sent says so`() {
        link.onSetPairingCode = { RadioSettingResult.NOT_SENT }
        offerAndConfirm()

        val message = state.pairingMessage
        assertTrue(message, message.startsWith("No change was sent") && message.contains("could not be read"))
        assertFalse(message, message.contains("may use it"))
    }

    @Test
    fun `a confirm for the same digits on another radio sets nothing`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        viewModel.onAction(RadioAction.OnConfirmPairingCode(OTHER_RADIO, CODE))
        idle()

        assertTrue(link.pairingCodes.isEmpty())
    }

    @Test
    fun `a result stays through its radio's restart and goes once another radio is picked`() {
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T1000-E", "AA:01", -60)))
        link.ownRadio.value = OwnRadio(RADIO, "T1000-E", "JP", Pairing.DEFAULT_CODE)
        offerAndConfirm()
        link.ownRadio.value = null
        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("T1000-E", "AA:01", -60)))
        idle()
        assertTrue("kept while reconnecting the same radio", state.pairingMessage.contains("$CODE"))

        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("Other", "AA:02", -60)))
        idle()

        assertEquals("", state.pairingMessage)
    }

    @Test
    fun `an offer left from another radio does not block one for the radio connected now`() {
        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        link.ownRadio.value = OwnRadio(OTHER_RADIO, "Other radio", "JP", Pairing.DEFAULT_CODE)
        idle()

        viewModel.onAction(RadioAction.OnClickNewPairingCode)
        idle()

        assertEquals(111_111, state.pairingCodeOffer)
        viewModel.onAction(RadioAction.OnConfirmPairingCode(OTHER_RADIO, 111_111))
        idle()
        assertEquals(listOf(OTHER_RADIO to 111_111), link.pairingCodes)
    }

    @Test
    fun `the screen lists the regions the radio can be set to`() {
        assertEquals(link.regions, state.regions)
    }

    @Test
    fun `a picked region goes to that radio and the screen says it was sent`() {
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "EU_868"))
        idle()

        assertEquals(listOf(RADIO to "EU_868"), link.regionWrites)
        assertFalse(state.isSettingRegion)
        assertEquals(
            "Region EU_868 was sent to radio !a1b2c3d4, which may restart. " +
                "Once it has reconnected, the region line shows the radio's own setting.",
            state.regionMessage,
        )
        assertTrue(log.lines.value.any { it.endsWith("Radio: region EU_868 for !a1b2c3d4 sent") })
    }

    @Test
    fun `a second pick while a region is being set sends nothing`() {
        val answer = CompletableDeferred<RadioSettingResult>()
        link.onSetRegion = { answer.await() }
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        idle()
        assertTrue(state.isSettingRegion)

        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "US"))
        idle()
        answer.complete(RadioSettingResult.SENT)
        idle()

        assertEquals(listOf(RADIO to "JP"), link.regionWrites)
        assertFalse(state.isSettingRegion)
    }

    @Test
    fun `a region nothing was sent for says so, and picking a radio clears it`() {
        link.onSetRegion = { RadioSettingResult.NOT_SENT }
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        idle()
        assertEquals(
            "No change was sent to radio !a1b2c3d4: it is not the radio connected now, or its radio settings could not be read.",
            state.regionMessage,
        )

        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("Other", "AA:02", -60)))
        idle()

        assertEquals("", state.regionMessage)
    }

    @Test
    fun `a region result that comes after another radio was picked is not shown`() {
        val answer = CompletableDeferred<RadioSettingResult>()
        link.onSetRegion = { answer.await() }
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        idle()

        viewModel.onAction(RadioAction.OnClickFoundRadio(FoundRadio("Other", "AA:02", -60)))
        answer.complete(RadioSettingResult.SENT)
        idle()

        assertEquals("", state.regionMessage)
        assertFalse(state.isSettingRegion)
        assertTrue(log.lines.value.any { it.endsWith("Radio: region JP for !a1b2c3d4 sent") })
    }

    @Test
    fun `a region write that throws counts as not confirmed`() {
        link.onSetRegion = { error("link lost") }
        viewModel.onAction(RadioAction.OnPickRegion(RADIO, "JP"))
        idle()

        assertFalse(state.isSettingRegion)
        assertEquals("Radio !a1b2c3d4 did not confirm region JP: it may use it, or still the earlier region.", state.regionMessage)
    }

    private companion object {
        val EXIT = mesh(0x0000_00E1L)
        const val CODE = 482_913
        val RADIO = mesh(0xA1B2C3D4L)
        val OTHER_RADIO = mesh(0x0BADF00DL)
        val OTHER_EXIT = mesh(0x0000_00E2L)
    }
}
