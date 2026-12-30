package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import org.bitcoindevkit.Network
import com.github.jvsena42.mandacaru.data.wallet.BuiltOutput
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OfflineWalletStore
import com.github.jvsena42.mandacaru.data.wallet.OutputKind
import com.github.jvsena42.mandacaru.data.wallet.OfflineSend
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.ReceiveAddress
import com.github.jvsena42.mandacaru.data.wallet.SendRequest
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.model.WalletDescriptorStatus
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.bitcoindevkit.KeychainKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SendViewModelTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val status = MutableStateFlow(WalletDescriptorStatus())
    private lateinit var store: OfflineWalletStore

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = OfflineWalletStore(folder.root, dispatcher, tried = pending.tried)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val preferences = MapPreferences().apply { strings[PreferenceKeys.CURRENT_NETWORK] = "SIGNET" }

    // The node's Electrum server answers for signet in these tests unless a test says otherwise.
    private var peersOn = false
    private val wifiWaiting = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val peerReads = mutableListOf<com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor>()
    private var peerAnswer: Result<com.github.jvsena42.mandacaru.data.wallet.WalletSummary> =
        Result.failure(IllegalStateException("no peers in this test"))
    private var senderOnly = false
    private var node: RunningNode? = null
    private var pending = PendingSend()

    @Test
    fun `the ask button asks the picked exit by radio and shows what it said`() = runTest(dispatcher) {
        val link = com.github.jvsena42.mandacaru.fakes.FakeRadioLink()
        val radioScope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.Job())
        val settings = com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings(MapPreferences(), radioScope)
        settings.setExitId(EXIT_ID)
        val checker = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ExitChecker(
            link,
            settings,
            com.github.jvsena42.mandacaru.domain.offgrid.RadioLog(),
        )
        val canAsk = kotlinx.coroutines.flow.MutableStateFlow(false)
        val vm = SendViewModel(
            status, preferences, { node }, { senderOnly }, store, pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"),
            readFromPeers = null, exitChecker = checker, canAskExit = canAsk, exitId = settings.exitId,
        )
        runCurrent()
        assertFalse(vm.uiState.value.canAskExit)
        canAsk.value = true
        runCurrent()
        assertTrue(vm.uiState.value.canAskExit)

        vm.onAction(SendAction.OnAskExitRates)
        runCurrent()
        assertTrue(vm.uiState.value.isAskingExit)
        val ask = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(link.sent.single().second)
        assertTrue(ask is com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.StatusAsk)
        assertEquals(EXIT_ID, link.sent.single().first)

        // No answer: the form says so once the wait ends.
        advanceTimeBy(600_000)
        runCurrent()
        assertFalse(vm.uiState.value.isAskingExit)
        assertTrue(vm.uiState.value.exitAskText, vm.uiState.value.exitAskText.startsWith("No answer from this radio"))
        assertEquals(EXIT_ID, vm.uiState.value.exitCheck?.exitId)
        // Another exit picked: what the last one said no longer shows as this one's.
        settings.setExitId(EXIT_ID + 1)
        runCurrent()
        assertEquals("", vm.uiState.value.exitAskText)
        radioScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun `a failed fee ask still shows when the last rates are too old to offer`() {
        val old = com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates.Heard(
            exitId = EXIT_ID, network = com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.SIGNET,
            fastTenths = 30, halfHourTenths = 20, minimumTenths = 1, fetchedAtMs = 0L,
        )
        val state = SendUiState(exitRates = old, exitAskText = "No answer from the exit.")
        assertFalse(isAskExitTextShown(state, nowMs = 60_000L))
        assertTrue(isAskExitTextShown(state, nowMs = 31 * 60_000L))
        // A half hour rate over the cap hides it, leaving only the minimum: the ask's words still show.
        val minimumOnly = state.copy(exitRates = old.copy(fastTenths = 4_000, halfHourTenths = 3_000))
        assertTrue(isAskExitTextShown(minimumOnly, nowMs = 60_000L))
    }

    @Test
    fun `with no exit to ask the form says where a fee rate comes from`() {
        val fresh = com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates.Heard(
            exitId = EXIT_ID, network = com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.SIGNET,
            fastTenths = 30, halfHourTenths = 20, minimumTenths = 1, fetchedAtMs = 0L,
        )
        // No radio or no exit picked, nothing heard: the hint shows.
        assertTrue(isPickExitHintShown(SendUiState(canAskExit = false), nowMs = 60_000L))
        // An exit that can be asked has its own button instead.
        assertFalse(isPickExitHintShown(SendUiState(canAskExit = true), nowMs = 60_000L))
        // The radio dropped, but the exit's rate is still on screen: no hint beside it.
        val heard = SendUiState(canAskExit = false, exitRates = fresh)
        assertFalse(isPickExitHintShown(heard, nowMs = 60_000L))
        // Once that rate is too old to offer, the hint is back.
        assertTrue(isPickExitHintShown(heard, nowMs = 31 * 60_000L))
        // A phone that is itself an exit can pick none, so it is never told to.
        assertFalse(isPickExitHintShown(SendUiState(canAskExit = false, isExit = true), nowMs = 60_000L))
    }

    @Test
    fun `an exit with no server for the network is not told to turn its server on`() {
        val text = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.confirmText(
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.ConfirmStatus.Answered(
                com.github.jvsena42.mandacaru.domain.offgrid.TxState.NO_SERVER, 0,
            ),
        )
        assertFalse(text, text.contains("Turn on"))
        assertTrue(text, text.contains("for this network"))
    }

    @Test
    fun `a question this phone could not send for want of the exit's kept key says that`() {
        val text = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.confirmText(
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.ConfirmStatus.NotDelivered(
                com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Failed(
                    com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason.KEY_UNREADABLE,
                ),
            ),
        )
        assertTrue(text, text.startsWith("This phone couldn't read the key it keeps for the exit radio"))
    }

    @Test
    fun `a new key accepted for the picked exit drops what it said about sends before`() = runTest(dispatcher) {
        val link = com.github.jvsena42.mandacaru.fakes.FakeRadioLink()
        val radioScope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.Job())
        val settings = com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings(MapPreferences(), radioScope)
        settings.setExitId(EXIT_ID)
        val log = com.github.jvsena42.mandacaru.domain.offgrid.RadioLog()
        val asker = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ConfirmAsker(link, settings, log)
        val checker = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ExitChecker(link, settings, log)
        val vm = SendViewModel(
            status, preferences, { node }, { senderOnly }, store, pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"),
            readFromPeers = null, exitChecker = checker, confirmAsker = asker, exitId = settings.exitId,
        )
        runCurrent()
        val txid = "ab".repeat(32)
        vm.onAction(SendAction.OnAskConfirmed(txid))
        runCurrent()
        val ask = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(link.sent.single().second)
            as com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.ConfirmAsk
        link.receive(
            EXIT_ID,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Confirmation(
                    ask.attempt, ask.txid, com.github.jvsena42.mandacaru.domain.offgrid.TxState.CONFIRMED, 12,
                ),
            ),
        )
        runCurrent()
        assertEquals("The exit's server says it is in block 12.", vm.uiState.value.confirmTexts[txid])

        // A key accepted for another exit changes nothing here.
        radioScope.launch { checker.keyAccepted(EXIT_ID + 1) }
        runCurrent()
        assertEquals(1, vm.uiState.value.confirmTexts.size)

        // Another radio picked for this phone: a question that waits lets go, what was answered stays.
        vm.onAction(SendAction.OnAskConfirmed("ef".repeat(32)))
        runCurrent()
        assertEquals("ef".repeat(32), vm.uiState.value.askingConfirmTxid)
        radioScope.launch { checker.radioChanged() }
        runCurrent()
        assertEquals(null, vm.uiState.value.askingConfirmTxid)
        assertEquals(1, vm.uiState.value.confirmTexts.size)
        // A late answer to the question that was let go is not shown.
        val late = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(link.sent.last().second)
            as com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.ConfirmAsk
        assertEquals("ef".repeat(32), late.txid.joinToString("") { "%02x".format(it) })
        link.receive(
            EXIT_ID,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Confirmation(
                    late.attempt, late.txid, com.github.jvsena42.mandacaru.domain.offgrid.TxState.CONFIRMED, 13,
                ),
            ),
        )
        runCurrent()
        assertEquals(1, vm.uiState.value.confirmTexts.size)

        // An ask that still waits lets go too, so the exit can be asked again under its new key.
        val other = "cd".repeat(32)
        vm.onAction(SendAction.OnAskConfirmed(other))
        runCurrent()
        assertEquals(other, vm.uiState.value.askingConfirmTxid)
        radioScope.launch { checker.keyAccepted(EXIT_ID) }
        runCurrent()

        assertTrue(vm.uiState.value.confirmTexts.isEmpty())
        assertEquals(null, vm.uiState.value.askingConfirmTxid)
        radioScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    /** A send form with its own radio, exit checker and block question, for the timing tests below. */
    private inner class AskSetup {
        val link = com.github.jvsena42.mandacaru.fakes.FakeRadioLink()
        val radioScope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.Job())
        val prefs = MapPreferences()
        val settings = com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings(prefs, radioScope).apply { setExitId(EXIT_ID) }
        val log = com.github.jvsena42.mandacaru.domain.offgrid.RadioLog()
        val rates = com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates(elapsedMs = { 0L }, wallMs = { 0L })
        val checker = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ExitChecker(link, settings, log, rates)
        val asker = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ConfirmAsker(link, settings, log)
        val vm = SendViewModel(
            status, preferences, { node }, { senderOnly }, store, pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"),
            readFromPeers = null, exitChecker = checker, confirmAsker = asker, exitId = settings.exitId,
        )

        /** Status asks wait here and can't be cut short, as a radio that is slow to let go. */
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()

        fun holdStatusAsks() {
            link.onSend = { _, bytes ->
                val asked = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(bytes)
                if (asked is com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.StatusAsk) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { held.await() }
                }
                com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered
            }
        }

        fun questions() = link.sent.mapNotNull {
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(it.second)
                as? com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.ConfirmAsk
        }

        suspend fun answer(ask: com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.ConfirmAsk) = link.receive(
            EXIT_ID,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Confirmation(
                    ask.attempt, ask.txid, com.github.jvsena42.mandacaru.domain.offgrid.TxState.CONFIRMED, 12,
                ),
            ),
        )

        fun end() = radioScope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun `an exit that answered counts as ready until another radio is picked`() = runTest(dispatcher) {
        val s = AskSetup()
        runCurrent()
        s.radioScope.launch { s.checker.check() }
        runCurrent()
        val ask = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(s.link.sent.last().second)
            as com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.StatusAsk
        s.link.receive(
            EXIT_ID,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Status(
                    ask.attempt, com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.BITCOIN.code,
                ),
            ),
        )
        s.link.receive(
            EXIT_ID,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.FeeRates(
                    ask.attempt, com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.BITCOIN.code, 25, 9, 3, 1, 60,
                ),
            ),
        )
        advanceTimeBy(600_000)
        runCurrent()
        assertTrue(s.vm.uiState.value.exitCheck!!.isAnswered)
        assertTrue(s.vm.uiState.value.exitAskText.isNotEmpty())
        assertEquals(EXIT_ID, s.rates.last.value?.exitId)

        s.radioScope.launch { s.checker.radioChanged() }
        runCurrent()
        assertEquals(null, s.vm.uiState.value.exitCheck)
        assertEquals("", s.vm.uiState.value.exitAskText)
        assertEquals(null, s.rates.last.value)
        s.end()
    }

    @Test
    fun `an answer of the exit through the radio before is not taken after another one was picked`() = runTest(dispatcher) {
        val s = AskSetup()
        // The send of the ask ends, and its answer comes, only after the other radio was picked.
        s.holdStatusAsks()
        runCurrent()
        s.radioScope.launch { s.checker.check() }
        runCurrent()
        val ask = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(s.link.sent.last().second)
            as com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.StatusAsk
        s.radioScope.launch { s.checker.radioChanged() }
        runCurrent()
        s.link.receive(
            EXIT_ID,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Status(
                    ask.attempt, com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.BITCOIN.code,
                ),
            ),
        )
        s.held.complete(Unit)
        advanceTimeBy(600_000)
        runCurrent()
        assertFalse(s.checker.isChecking.value)
        assertEquals("", s.vm.uiState.value.exitAskText)
        assertEquals(null, s.checker.last.value)
        assertEquals(null, s.rates.last.value)
        s.end()
    }

    @Test
    fun `a block answer that comes while a radio change still waits for the check is not shown`() = runTest(dispatcher) {
        val s = AskSetup()
        s.holdStatusAsks()
        runCurrent()
        s.radioScope.launch { s.checker.check() }
        s.vm.onAction(SendAction.OnAskConfirmed("ab".repeat(32)))
        runCurrent()
        assertTrue(s.checker.isChecking.value)
        val change = s.radioScope.launch { s.checker.radioChanged() }
        runCurrent()
        assertTrue("the change still waits for the check", change.isActive)

        s.answer(s.questions().single())
        runCurrent()

        assertTrue(s.vm.uiState.value.confirmTexts.isEmpty())
        assertEquals(null, s.vm.uiState.value.askingConfirmTxid)
        s.held.complete(Unit)
        runCurrent()
        assertTrue(change.isCompleted)
        assertTrue(s.vm.uiState.value.confirmTexts.isEmpty())
        s.end()
    }

    @Test
    fun `a block question not sent yet when the radio or the key changes is never sent or logged`() = runTest(dispatcher) {
        val changes = listOf<suspend (AskSetup) -> Unit>({ it.checker.radioChanged() }, { it.checker.keyAccepted(EXIT_ID) })
        for (change in changes) {
            val s = AskSetup()
            runCurrent()
            val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
            s.prefs.beforeRead = { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { reading.await() } }
            s.vm.onAction(SendAction.OnAskConfirmed("ab".repeat(32)))
            runCurrent()
            assertEquals("ab".repeat(32), s.vm.uiState.value.askingConfirmTxid)
            val linesBefore = s.log.lines.value.size

            s.radioScope.launch { change(s) }
            runCurrent()
            assertEquals(null, s.vm.uiState.value.askingConfirmTxid)
            reading.complete(Unit)
            runCurrent()

            assertTrue(s.link.sent.isEmpty())
            assertEquals(linesBefore, s.log.lines.value.size)
            s.end()
        }
    }

    @Test
    fun `a block question let go on a radio change stops, also while it is being sent`() = runTest(dispatcher) {
        val s = AskSetup()
        var hasStopped = false
        s.link.onSend = { _, _ ->
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                hasStopped = true
            }
        }
        runCurrent()
        s.vm.onAction(SendAction.OnAskConfirmed("ab".repeat(32)))
        runCurrent()
        assertEquals(1, s.questions().size)
        assertFalse(hasStopped)

        s.radioScope.launch { s.checker.radioChanged() }
        runCurrent()

        assertTrue(hasStopped)
        s.end()
    }

    @Test
    fun `an ask no longer wanted is not sent, and one no longer wanted when answered is not logged`() = runTest(dispatcher) {
        val s = AskSetup()
        assertEquals(null, s.asker.ask("ab".repeat(32), EXIT_ID) { false })
        assertTrue(s.link.sent.isEmpty())

        var isWanted = true
        val text = async { s.asker.ask("ab".repeat(32), EXIT_ID) { isWanted } }
        runCurrent()
        isWanted = false
        s.answer(s.questions().single())
        runCurrent()

        assertTrue(text.isCompleted)
        assertEquals(null, text.await())
        assertTrue(s.log.lines.value.none { it.contains("asked the exit about") })
        s.end()
    }

    @Test
    fun `a new key drops the exit's rates and block answers at once, before the running check has ended`() = runTest(dispatcher) {
        val s = AskSetup()
        s.holdStatusAsks()
        runCurrent()
        s.vm.onAction(SendAction.OnAskConfirmed("ab".repeat(32)))
        runCurrent()
        s.answer(s.questions().single())
        runCurrent()
        assertEquals(1, s.vm.uiState.value.confirmTexts.size)
        val said = com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.FeeRates(1, 0, 25, 9, 3, 1, 60)
        s.rates.put(EXIT_ID, com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.BITCOIN, said)
        s.radioScope.launch { s.checker.check() }
        runCurrent()
        assertTrue(s.checker.isChecking.value)
        assertNotNull(s.rates.last.value)

        val accept = s.radioScope.launch { s.checker.keyAccepted(EXIT_ID) }
        runCurrent()

        assertTrue("the accept still waits for the check", accept.isActive)
        assertNull(s.rates.last.value)
        assertTrue(s.vm.uiState.value.confirmTexts.isEmpty())
        // What the check that is ending still puts back goes as well.
        s.rates.put(EXIT_ID, com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.BITCOIN, said)
        s.held.complete(Unit)
        runCurrent()
        assertTrue(accept.isCompleted)
        assertNull(s.rates.last.value)
        s.end()
    }

    @Test
    fun `with this phone's network unknown the exit is not asked about a send`() = runTest(dispatcher) {
        val link = com.github.jvsena42.mandacaru.fakes.FakeRadioLink()
        val prefs = MapPreferences().apply { strings[PreferenceKeys.CURRENT_NETWORK] = "NOWHERE" }
        val radioScope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.Job())
        val asker = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ConfirmAsker(
            link,
            com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings(prefs, radioScope),
            com.github.jvsena42.mandacaru.domain.offgrid.RadioLog(),
        )

        val text = asker.ask("ab".repeat(32), EXIT_ID)

        assertEquals(com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ConfirmAsker.NETWORK_UNKNOWN, text)
        assertTrue(link.sent.isEmpty())
        radioScope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun `asking the exit about a waiting send shows its answer under that send`() = runTest(dispatcher) {
        val link = com.github.jvsena42.mandacaru.fakes.FakeRadioLink()
        val radioScope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.Job())
        val settings = com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings(MapPreferences(), radioScope)
        settings.setExitId(EXIT_ID)
        val log = com.github.jvsena42.mandacaru.domain.offgrid.RadioLog()
        val asker = com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ConfirmAsker(
            link,
            settings,
            log,
        )
        val vm = SendViewModel(
            status, preferences, { node }, { senderOnly }, store, pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"),
            readFromPeers = null, confirmAsker = asker, exitId = settings.exitId,
        )
        runCurrent()
        val txid = "ab".repeat(32)
        vm.onAction(SendAction.OnAskConfirmed(txid))
        runCurrent()
        assertEquals(txid, vm.uiState.value.askingConfirmTxid)
        val ask = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(link.sent.single().second)
            as com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.ConfirmAsk
        link.receive(
            EXIT_ID,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Confirmation(
                    ask.attempt, ask.txid, com.github.jvsena42.mandacaru.domain.offgrid.TxState.CONFIRMED, 12,
                ),
            ),
        )
        runCurrent()
        assertEquals(null, vm.uiState.value.askingConfirmTxid)
        assertEquals("The exit's server says it is in block 12.", vm.uiState.value.confirmTexts[txid])
        assertTrue("the log names no block", log.lines.value.last().endsWith("it is in a block"))
        settings.setExitId(EXIT_ID + 1)
        runCurrent()
        assertTrue(vm.uiState.value.confirmTexts.isEmpty())

        // An ask the old exit never answers lets go when another exit is picked, so the new one can be asked.
        vm.onAction(SendAction.OnAskConfirmed(txid))
        runCurrent()
        assertEquals(EXIT_ID + 1, link.sent.last().first)
        advanceTimeBy(1_000)
        settings.setExitId(EXIT_ID + 2)
        runCurrent()
        assertEquals(null, vm.uiState.value.askingConfirmTxid)
        vm.onAction(SendAction.OnAskConfirmed(txid))
        runCurrent()
        assertEquals(EXIT_ID + 2, link.sent.last().first)
        // The old ask lets go: its wait running out later can't end the new ask early.
        advanceTimeBy(com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.RESULT_TIMEOUT_MS - 500)
        runCurrent()
        assertEquals(txid, vm.uiState.value.askingConfirmTxid)

        // That exit answering only after another is picked shows nothing under the new one.
        val late = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(link.sent.last().second)
            as com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.ConfirmAsk
        settings.setExitId(EXIT_ID + 3)
        runCurrent()
        link.receive(
            EXIT_ID + 2,
            com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Confirmation(
                    late.attempt, late.txid, com.github.jvsena42.mandacaru.domain.offgrid.TxState.WAITING,
                ),
            ),
        )
        runCurrent()
        assertTrue(vm.uiState.value.confirmTexts.isEmpty())
        radioScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun TestScope.viewModel(): SendViewModel = SendViewModel(
        descriptors = status,
        preferences = preferences,
        runningNode = { node },
        isSenderOnly = { senderOnly },
        store = store,
        pending = pending,
        // A phone waits for its node with no end; a test that runs until idle can't.
        nodeWaitLimit = kotlin.time.Duration.parse("1m"),
        readFromPeers = if (peersOn) { { d, _ -> peerReads += d; peerAnswer } } else null,
        waitingForWifi = wifiWaiting,
        paymentWatch = watch,
    ).also { advanceUntilIdle() }

    private val watchLink = com.github.jvsena42.mandacaru.fakes.FakeRadioLink(EXIT_ID + 1)
    private val watch = com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch(
        watchLink, MutableStateFlow(EXIT_ID), { com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.SIGNET }, preferences,
        com.github.jvsena42.mandacaru.domain.offgrid.RadioLog({ 0 }),
    )

    private suspend fun oneWallet() {
        fund(50_000)
        com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).add(Network.SIGNET, WalletFixtures.spendable().text)
        senderOnly = true
    }

    @Test
    fun `yes on the Receive sheet watches the address, also when it is closed at once`() = runTest(dispatcher) {
        oneWallet()
        val vm = viewModel()
        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        val address = vm.uiState.value.receive!!.address
        assertTrue("nothing is watched before a yes", watch.state.value.addresses.isEmpty())

        vm.onAction(SendAction.OnWatchWanted(true))
        vm.onAction(SendAction.OnDismissReceive)
        advanceUntilIdle()

        assertEquals(listOf(address), watch.state.value.addresses.map { it.address })
        assertEquals(listOf(address), vm.uiState.value.watch.addresses.map { it.address })
    }

    @Test
    fun `no on the Receive sheet asks the exit nothing`() = runTest(dispatcher) {
        oneWallet()
        val running = launch { watch.run() }
        val vm = viewModel()
        repeat(2) {
            vm.onAction(SendAction.OnShowReceive)
            advanceUntilIdle()
            vm.onAction(SendAction.OnWatchWanted(false))
            advanceUntilIdle()
        }
        assertEquals(false, vm.uiState.value.watch.isWanted)
        assertTrue(watchLink.sent.isEmpty())
        running.cancel()
    }

    @Test
    fun `Receive gives the next address once the radio said one is paid`() = runTest(dispatcher) {
        oneWallet()
        val vm = viewModel()
        vm.onAction(SendAction.OnWatchWanted(true))
        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        val first = vm.uiState.value.receive!!
        // The coins were not read since: only the watching knows of the payment.
        val told = com.github.jvsena42.mandacaru.data.offgrid.ToldPayment(
            WalletFixtures.spendable().fileKey, com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork.SIGNET, first.address,
            watch.state.value.addresses.single().scriptHash, "cd".repeat(32),
        )
        // Also when that address itself is not watched any more.
        val kept = watch.state.value.copy(addresses = emptyList(), told = listOf(told))
        preferences.strings[PreferenceKeys.OFFGRID_PAYMENT_WATCH] = kept.stored()
        val restarted = com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch(
            watchLink, MutableStateFlow(EXIT_ID), { null }, preferences, com.github.jvsena42.mandacaru.domain.offgrid.RadioLog({ 0 }),
        ).apply { load() }
        val again = SendViewModel(
            status, preferences, { node }, { senderOnly }, store, pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"), readFromPeers = null, paymentWatch = restarted,
        ).also { advanceUntilIdle() }
        repeat(2) {
            again.onAction(SendAction.OnShowReceive)
            advanceUntilIdle()
            assertEquals("", again.uiState.value.error)
            assertEquals(first.index + 1, again.uiState.value.receive?.index)
            // Closed, as a user does: what is shown next is not what was still open.
            again.onAction(SendAction.OnDismissReceive)
        }
        assertEquals("the coins stay as they were", 1, (again.uiState.value.wallet as SendWallet.Ready).summary?.coinCount)
    }

    @Test
    fun `Receive still shows the address when what it waits for cannot be saved`() = runTest(dispatcher) {
        oneWallet()
        val vm = viewModel()
        vm.onAction(SendAction.OnWatchWanted(true))
        advanceUntilIdle()
        preferences.isFull = true
        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        assertEquals(1L, vm.uiState.value.receive?.index)
        assertEquals("", vm.uiState.value.error)
        assertEquals(1, watch.state.value.addresses.size)
    }

    @Test
    fun `what is watched shows only with its own wallet`() = runTest(dispatcher) {
        oneWallet()
        val vm = viewModel()
        vm.onAction(SendAction.OnWatchWanted(true))
        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        val other = "pkh(${WalletFixtures.ORIGIN_84}${WalletFixtures.XPUB_84}/<0;1>/*)"
        com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).add(Network.SIGNET, other)
        vm.onAction(SendAction.OnUseWallet(other))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.watch.addresses.isEmpty())
        assertEquals("it is still waited for", 1, watch.state.value.addresses.size)
    }

    @Test
    fun `a removed wallet is no longer watched`() = runTest(dispatcher) {
        oneWallet()
        val vm = viewModel()
        vm.onAction(SendAction.OnWatchWanted(true))
        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        assertEquals(1, watch.state.value.addresses.size)
        vm.onAction(SendAction.OnRemoveWallet(vm.uiState.value.wallets.first().descriptor))
        advanceUntilIdle()
        assertTrue(watch.state.value.addresses.isEmpty())
    }

    @Test
    fun `paid, closed, restarted, opened again, another wallet and back`() = runTest(dispatcher) {
        oneWallet()
        val other = "pkh(${WalletFixtures.ORIGIN_84}${WalletFixtures.XPUB_84}/<0;1>/*)"
        com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).add(Network.SIGNET, other)
        val before = viewModel()
        val mine = before.uiState.value.wallets.first { it.descriptor != other }.descriptor
        before.onAction(SendAction.OnUseWallet(mine))
        advanceUntilIdle()
        before.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        before.onAction(SendAction.OnWatchWanted(true))
        advanceUntilIdle()
        val first = before.uiState.value.receive!!
        val at = watch.state.value.addresses.single()
        val told = com.github.jvsena42.mandacaru.data.offgrid.ToldPayment(at.wallet, at.network, at.address, at.scriptHash, "cd".repeat(32), 10_000)
        preferences.strings[PreferenceKeys.OFFGRID_PAYMENT_WATCH] = watch.state.value.copy(told = listOf(told)).stored()

        // The app starts again.
        val watching = com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch(
            watchLink, MutableStateFlow(EXIT_ID), { null }, preferences, com.github.jvsena42.mandacaru.domain.offgrid.RadioLog({ 0 }),
        )
        val vm = SendViewModel(
            status, preferences, { node }, { senderOnly }, store, pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"), readFromPeers = null, paymentWatch = watching,
        ).also { advanceUntilIdle() }
        fun receive(wallet: String): ReceiveAddress {
            vm.onAction(SendAction.OnUseWallet(wallet))
            advanceUntilIdle()
            vm.onAction(SendAction.OnShowReceive)
            advanceUntilIdle()
            assertEquals("", vm.uiState.value.error)
            return checkNotNull(vm.uiState.value.receive).also { vm.onAction(SendAction.OnDismissReceive) }
        }
        val next = receive(mine)
        assertEquals(first.index + 1, next.index)
        // Nothing of the other wallet is paid: its first address stays.
        val others = receive(other)
        assertEquals(0L, others.index)
        assertEquals(others, receive(other))
        assertEquals(next, receive(mine))
        // The same key written another way is another wallet here, with the same paid address.
        val sameKey = com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor.check(mine.substringBefore('#').replace(Regex("\\[[^]]*]"), ""), Network.SIGNET)
        val twin = (sameKey as com.github.jvsena42.mandacaru.data.wallet.SpendableCheck.Usable).descriptor
        assertTrue(twin.fileKey != at.wallet)
        assertEquals("not given out again", setOf(at.scriptHash), WalletWatch(watching).paid(twin))
        vm.onAction(SendAction.OnUseWallet(other))
        advanceUntilIdle()
        assertTrue("a payment of one wallet never shows with another", vm.uiState.value.watch.earlier.isEmpty())
        vm.onAction(SendAction.OnUseWallet(mine))
        advanceUntilIdle()
        assertEquals(listOf(10_000L), vm.uiState.value.watch.earlier.map { it.sats })
        assertEquals("asked once, all are watched", setOf(first.address, next.address, others.address), watching.state.value.addresses.map { it.address }.toSet())
    }

    @Test
    fun `a removed wallet that comes back does not give out a paid address again`() = runTest(dispatcher) {
        oneWallet()
        val vm = viewModel()
        vm.onAction(SendAction.OnWatchWanted(true))
        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        val first = vm.uiState.value.receive!!
        val watched = watch.state.value.addresses.single()
        val told = com.github.jvsena42.mandacaru.data.offgrid.ToldPayment(
            watched.wallet, watched.network, first.address, watched.scriptHash, "cd".repeat(32),
        )
        preferences.strings[PreferenceKeys.OFFGRID_PAYMENT_WATCH] = watch.state.value.copy(told = listOf(told)).stored()
        val restarted = com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch(
            watchLink, MutableStateFlow(EXIT_ID), { null }, preferences, com.github.jvsena42.mandacaru.domain.offgrid.RadioLog({ 0 }),
        ).apply { load() }
        restarted.forget(watched.wallet)
        assertEquals("only its hash stays", listOf(""), restarted.state.value.told.map { it.address })
        val again = SendViewModel(
            status, preferences, { node }, { senderOnly }, store, pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"), readFromPeers = null, paymentWatch = restarted,
        ).also { advanceUntilIdle() }
        again.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        assertEquals(first.index + 1, again.uiState.value.receive?.index)
    }

    private suspend fun fund(sats: Long) {
        store.withWallet(WalletFixtures.spendable()) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, sats))
            wallet.persist(persister)
        }.getOrThrow()
    }

    private fun loaded(vararg descriptors: String) {
        status.value = WalletDescriptorStatus(descriptors.toList(), isKnown = true)
    }

    @Test
    fun `waits for the node's answer, then says when there is no wallet`() = runTest(dispatcher) {
        val vm = viewModel()
        assertEquals(SendWallet.Loading, vm.uiState.value.wallet)

        status.value = WalletDescriptorStatus(emptyList(), isKnown = true)
        advanceUntilIdle()

        assertEquals(SendWallet.NoWallet, vm.uiState.value.wallet)
    }

    @Test
    fun `a multisig wallet is not used`() = runTest(dispatcher) {
        val key = WalletFixtures.ORIGIN_84 + WalletFixtures.XPUB_84
        loaded("wsh(sortedmulti(1,$key/<0;1>/*,$key/<2;3>/*))")

        val vm = viewModel()

        assertEquals(SendWallet.Unusable(SendWallet.Reason.NOT_SINGLE_KEY), vm.uiState.value.wallet)
    }

    @Test
    fun `with the node off it shows the saved coins and says so`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)

        val vm = viewModel()

        val wallet = vm.uiState.value.wallet as SendWallet.Ready
        assertEquals(1, wallet.summary?.coinCount)
        assertTrue(wallet.hasKeyOrigin)
        assertTrue(vm.uiState.value.syncNote.isNotEmpty())
        assertFalse(vm.uiState.value.isSyncing)
    }

    @Test
    fun `with no node it uses the wallet the node listed on an earlier run`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        // Remembered only from a node running on the wallet's network.
        node = RunningNode("SIGNET", "38332", java.io.File("cookie"), "127.0.0.1:1")
        viewModel()

        senderOnly = true
        status.value = WalletDescriptorStatus()
        val vm = viewModel()

        val wallet = vm.uiState.value.wallet as SendWallet.Ready
        assertEquals(1, wallet.summary?.coinCount)
    }

    @Test
    fun `on signet the coins are read from the network's nodes, with this phone's node not synced`() = runTest(dispatcher) {
        peersOn = true
        fund(50_000)
        peerAnswer = Result.success(store.summary(WalletFixtures.spendable()).getOrThrow().copy(tipHeight = 334_584))
        loaded(WalletFixtures.WPKH)
        // The node runs but its Electrum server would not answer: it is never asked.
        node = RunningNode("SIGNET", "38332", java.io.File("cookie"), "127.0.0.1:1")

        val vm = viewModel()

        assertEquals(listOf(WalletFixtures.spendable()), peerReads)
        val wallet = vm.uiState.value.wallet as SendWallet.Ready
        assertEquals(334_584L, wallet.summary?.tipHeight)
        // When it was read is kept, and shown.
        assertNotNull(wallet.readAt)
        assertEquals("", vm.uiState.value.syncNote)
        assertFalse(vm.uiState.value.isSyncing)
        // Remembered for Sender only runs, as a read from the node is.
        assertTrue(preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS].orEmpty().startsWith("SIGNET "))
    }

    @Test
    fun `a wallet on bitcoin is read from this phone's node, never from other nodes`() = runTest(dispatcher) {
        peersOn = true
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "BITCOIN"
        // BIP84's account key for the test mnemonic on bitcoin.
        loaded(
            "wpkh([73c5da0a/84'/0'/0']xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvq" +
                "AQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V/<0;1>/*)",
        )
        node = RunningNode("BITCOIN", "8332", java.io.File("cookie"), "127.0.0.1:1")

        val vm = viewModel()

        assertTrue(vm.uiState.value.wallet is SendWallet.Ready)
        assertTrue(peerReads.isEmpty())
        assertTrue(vm.uiState.value.syncNote.startsWith("Couldn't read the coins from this phone's node"))
    }

    @Test
    fun `a failed read from the network's nodes keeps the saved coins and says why`() = runTest(dispatcher) {
        peersOn = true
        fund(50_000)
        loaded(WalletFixtures.WPKH)

        val vm = viewModel()

        assertEquals(1, peerReads.size)
        val wallet = vm.uiState.value.wallet as SendWallet.Ready
        assertEquals(1, wallet.summary?.coinCount)
        assertTrue(vm.uiState.value.syncNote.startsWith("Couldn't read the coins from the network's nodes"))
        assertTrue(vm.uiState.value.syncNote.contains("no peers in this test"))
    }

    @Test
    fun `a Sender only run reads signet coins from the network's nodes only when asked`() = runTest(dispatcher) {
        peersOn = true
        fund(50_000)
        preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS] = "SIGNET " + WalletFixtures.WPKH
        senderOnly = true

        val vm = viewModel()

        assertTrue(peerReads.isEmpty())
        assertEquals(1, (vm.uiState.value.wallet as SendWallet.Ready).summary?.coinCount)
        assertTrue(vm.uiState.value.syncNote.contains("tap Read the coins again"))

        vm.onAction(SendAction.OnRefresh)
        advanceUntilIdle()

        assertEquals(1, peerReads.size)
    }

    @Test
    fun `with Tor for every peer the network's nodes are not asked`() = runTest(dispatcher) {
        peersOn = true
        preferences.strings[PreferenceKeys.TOR_MODE] = "ALL"
        fund(50_000)
        loaded(WalletFixtures.WPKH)

        val vm = viewModel()

        assertTrue(peerReads.isEmpty())
        assertTrue(vm.uiState.value.syncNote.contains("Tor for every peer is on"))
    }

    @Test
    fun `with Wi-Fi only set and no Wi-Fi the network's nodes are not asked`() = runTest(dispatcher) {
        peersOn = true
        wifiWaiting.value = true
        fund(50_000)
        loaded(WalletFixtures.WPKH)

        val vm = viewModel()

        assertTrue(peerReads.isEmpty())
        assertTrue(vm.uiState.value.syncNote.contains("No Wi-Fi"))
    }

    @Test
    fun `the read from the network's nodes waits for Wi-Fi to come`() = runTest(dispatcher) {
        peersOn = true
        wifiWaiting.value = true
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        backgroundScope.launch {
            kotlinx.coroutines.delay(5_000)
            wifiWaiting.value = false
        }

        viewModel()

        assertEquals(1, peerReads.size)
    }

    @Test
    fun `Tor for every peer set while waiting for Wi-Fi stops the read`() = runTest(dispatcher) {
        peersOn = true
        wifiWaiting.value = true
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        backgroundScope.launch {
            kotlinx.coroutines.delay(5_000)
            preferences.strings[PreferenceKeys.TOR_MODE] = "ALL"
            wifiWaiting.value = false
        }

        val vm = viewModel()

        assertTrue(peerReads.isEmpty())
        assertTrue(vm.uiState.value.syncNote.contains("Tor for every peer is on"))
    }

    @Test
    fun `with no node and no wallet saved it says so`() = runTest(dispatcher) {
        senderOnly = true

        val vm = viewModel()

        assertEquals(SendWallet.NoneSaved, vm.uiState.value.wallet)
    }

    @Test
    fun `builds from the saved coins and keeps it for the signer`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()

        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnAmountChanged("30000"))
        vm.onAction(SendAction.OnFeeRateChanged("2"))
        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()

        val built = vm.uiState.value.built
        assertNotNull(built)
        assertEquals(built, pending.built.value)
        assertEquals(30_000L, built!!.outputs.single { it.kind == OutputKind.RECIPIENT }.sats)
        assertEquals("", vm.uiState.value.error)
    }

    @Test
    fun `a missing field or a refusal builds nothing and says why`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()

        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.error.isNotEmpty())

        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnAmountChanged("90000"))
        vm.onAction(SendAction.OnFeeRateChanged("2"))
        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.error.startsWith("Not enough coins"))
        assertNull(vm.uiState.value.built)
        assertNull(pending.built.value)
    }

    @Test
    fun `start over forgets the built transaction`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnSendAllChanged(true))
        vm.onAction(SendAction.OnFeeRateChanged("2"))
        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()
        assertNotNull(pending.built.value)

        vm.onAction(SendAction.OnStartOver)

        assertNull(pending.built.value)
        assertNull(vm.uiState.value.built)
    }

    @Test
    fun `a build of too many coins for the radio says so before it is signed`() = runTest(dispatcher) {
        store.withWallet(WalletFixtures.spendable()) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            repeat(28) { WalletFixtures.receive(wallet, WalletFixtures.payment(script, 10_000, prevByte = 0x30 + it)) }
            wallet.persist(persister)
        }.getOrThrow()
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        vm.onAction(SendAction.OnAddressChanged(WalletFixtures.FIRST_ADDRESS_84))
        vm.onAction(SendAction.OnFeeRateChanged("2"))
        // 28 coins of 149 bytes each are over 4096, two are not.
        listOf("270000" to true, "15000" to false).forEach { (amount, isTooBig) ->
            vm.onAction(SendAction.OnAmountChanged(amount))
            vm.onAction(SendAction.OnBuild)
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.error, pending.built.value)
            assertEquals(isTooBig, vm.uiState.value.isTooBigForRadio)
            vm.onAction(SendAction.OnStartOver)
            advanceUntilIdle()
        }
    }

    // As TransactionViewModel does when the built transaction leaves for the exit.
    private fun tryIt(draft: PendingSend.Draft): String {
        val hex = WalletFixtures.signed(draft.built.psbtBase64)
        val txid = org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() }
        pending.tried.add(draft, txid).getOrThrow()
        return hex
    }

    @Test
    fun `a build that may have been sent says so, and after Start over the next build says it takes its place`() =
        runTest(dispatcher) {
            fund(50_000)
            loaded(WalletFixtures.WPKH)
            val vm = viewModel()
            buildOne(vm)
            assertFalse(vm.uiState.value.isMaybeSent)
            assertFalse(vm.uiState.value.isReplacingTried)

            tryIt(pending.current()!!)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.isMaybeSent)
            // The same after the app was closed and opened.
            assertTrue(viewModel().uiState.value.isMaybeSent)

            vm.onAction(SendAction.OnStartOver)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isMaybeSent)
            assertTrue(vm.uiState.value.isReplacingTried)
            assertTrue(viewModel().uiState.value.isReplacingTried)
        }

    // A send with no clear answer, started over, then found by the next read of the coins.
    private suspend fun TestScope.startedOverAndWent(vm: SendViewModel) {
        buildOne(vm)
        val hex = tryIt(pending.current()!!)
        vm.onAction(SendAction.OnStartOver)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isReplacingTried)
        assertTrue(vm.uiState.value.address.isNotEmpty())
        store.applySent(WalletFixtures.spendable(), hex, 2).getOrThrow()
        // Other coins enough to build the same payment again.
        store.withWallet(WalletFixtures.spendable()) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 1u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 70_000, prevByte = 0x44))
            wallet.persist(persister)
        }.getOrThrow()
        peerAnswer = store.summary(WalletFixtures.spendable())
    }

    @Test
    fun `a send started over that went after all is told, and its payee leaves the form`() = runTest(dispatcher) {
        peersOn = true
        fund(50_000)
        peerAnswer = store.summary(WalletFixtures.spendable())
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        startedOverAndWent(vm)

        vm.onAction(SendAction.OnRefresh)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.error, vm.uiState.value.error.contains("went out after all"))
        assertEquals("", vm.uiState.value.address)
        assertEquals("", vm.uiState.value.amount)
        assertFalse(vm.uiState.value.isSendAll)
        assertFalse(vm.uiState.value.isReplacingTried)
        assertTrue(pending.tried.all.value.isEmpty())
        // Told once: a payment typed afterwards is built.
        buildOne(vm)
        assertNotNull(pending.built.value)
    }

    @Test
    fun `a send started over that went after all stops the next build until it is told`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        startedOverAndWent(vm)
        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()

        assertNull(pending.built.value)
        assertTrue(vm.uiState.value.error, vm.uiState.value.error.contains("went out after all"))
        assertEquals("", vm.uiState.value.address)
    }

    @Test
    fun `a payee typed since stays when an earlier send to someone else is told as gone`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        startedOverAndWent(vm)
        vm.onAction(SendAction.OnAddressChanged(WalletFixtures.FIRST_ADDRESS_84))
        vm.onAction(SendAction.OnAmountChanged("5000"))
        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.error, vm.uiState.value.error.contains("went out after all"))
        assertEquals(WalletFixtures.FIRST_ADDRESS_84, vm.uiState.value.address)
        assertEquals("5000", vm.uiState.value.amount)
    }

    @Test
    fun `a build the wallet reads as sent is never told to be built again`() = runTest(dispatcher) {
        peersOn = true
        fund(50_000)
        peerAnswer = store.summary(WalletFixtures.spendable())
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        buildOne(vm)
        val hex = tryIt(pending.current()!!)
        // The exit sent it and its answer was lost: the next read finds it.
        store.applySent(WalletFixtures.spendable(), hex, 2).getOrThrow()

        vm.onAction(SendAction.OnRefresh)
        advanceUntilIdle()

        assertNull(pending.built.value)
        assertTrue(vm.uiState.value.error, vm.uiState.value.error.contains("was sent"))
        assertFalse(vm.uiState.value.error, vm.uiState.value.error.contains("Build it again"))
        assertEquals("", vm.uiState.value.address)
        assertEquals("", vm.uiState.value.amount)
        assertFalse(vm.uiState.value.isReplacingTried)
    }

    @Test
    fun `a payment request fills the address and amount`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAction(SendAction.OnSendAllChanged(true))

        vm.onAction(SendAction.OnAddressChanged("bitcoin:$OTHER?amount=0.0002"))

        assertEquals(OTHER, vm.uiState.value.address)
        assertEquals("20000", vm.uiState.value.amount)
        assertFalse(vm.uiState.value.isSendAll)
    }

    @Test
    fun `a new payee starts with no amount and no send all`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAction(SendAction.OnAmountChanged("30000"))
        vm.onAction(SendAction.OnSendAllChanged(true))

        vm.onAction(SendAction.OnPaymentScanned(OTHER))

        assertEquals(OTHER, vm.uiState.value.address)
        assertEquals("", vm.uiState.value.amount)
        assertFalse(vm.uiState.value.isSendAll)
    }

    @Test
    fun `a payment request this app can't honour is not used`() = runTest(dispatcher) {
        val vm = viewModel()

        vm.onAction(SendAction.OnPaymentScanned("bitcoin:$OTHER?amount=0.0002&amount=0.0003"))

        assertEquals("", vm.uiState.value.address)
        assertEquals("", vm.uiState.value.amount)
        assertTrue(vm.uiState.value.error.isNotEmpty())
    }

    @Test
    fun `an amount that is not a whole number, or a fee rate with more than one decimal, builds nothing`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        listOf(
            Triple("1.5", "2", "whole number"),
            Triple("-1000", "2", "whole number"),
            Triple("30000", "2.55", "one decimal"),
            Triple("30000", "-2", "one decimal"),
            Triple("30000", "abc", "one decimal"),
        ).forEach { (amount, rate, said) ->
            vm.onAction(SendAction.OnAmountChanged(amount))
            vm.onAction(SendAction.OnFeeRateChanged(rate))

            vm.onAction(SendAction.OnBuild)
            advanceUntilIdle()

            assertTrue("$amount at $rate", vm.uiState.value.error.contains(said))
            assertNull(pending.built.value)
        }
    }

    @Test
    fun `a fee rate of a tenth of a sat per vB builds`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnAmountChanged("30000"))
        vm.onAction(SendAction.OnFeeRateChanged("0.1"))

        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()

        val built = vm.uiState.value.built
        assertNotNull(vm.uiState.value.error, built)
        assertTrue("${built!!.feeRateSatPerVb}", built.feeRateSatPerVb in 0.09..0.2)
    }

    @Test
    fun `fee rates are read in tenths, with a point or a comma, and nothing else`() {
        assertEquals(20L, feeRateTenths("2"))
        assertEquals(1L, feeRateTenths("0.1"))
        assertEquals(25L, feeRateTenths(" 2,5 "))
        assertEquals(0L, feeRateTenths("0"))
        listOf("", ".5", "2.", "2.55", "-1", "1e3", "abc", "1234567").forEach { assertNull(it, feeRateTenths(it)) }
    }

    @Test
    fun `a build that can't be kept for the check is not offered to the signer`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        // Its folder is a file, so the saved copy can't be written.
        val blocked = folder.newFile("blocked")
        pending = PendingSend(java.io.File(blocked, "pending-send.json"))
        val vm = viewModel()
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnAmountChanged("30000"))
        vm.onAction(SendAction.OnFeeRateChanged("2"))

        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()

        assertNull(vm.uiState.value.built)
        assertNull(pending.built.value)
        assertTrue(vm.uiState.value.error.startsWith("Couldn't save the built transaction"))
    }

    @Test
    fun `a node on another network is neither asked nor remembered for this one`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        node = RunningNode("BITCOIN", "8332", java.io.File("cookie"), "127.0.0.1:1")

        val vm = viewModel()

        assertFalse(vm.uiState.value.isSyncing)
        assertEquals(SendWallet.Unusable(SendWallet.Reason.NODE_OTHER_NETWORK), vm.uiState.value.wallet)
        assertNull(preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS])
    }

    private fun TestScope.buildOne(vm: SendViewModel) {
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnAmountChanged("30000"))
        vm.onAction(SendAction.OnFeeRateChanged("2"))
        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()
    }

    @Test
    fun `a build that may pay twice is made only once the person says so`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        buildOne(vm)
        // The same payment, left from other coins.
        val built = pending.built.value!!
        val other = built.copy(inputs = built.inputs.map { it.copy(outpoint = "ab".repeat(32) + ":0") })
        pending.clear()
        advanceUntilIdle()
        pending.tried.assume(PendingSend().set(other, WalletFixtures.spendable()).getOrThrow(), "cd".repeat(32))

        buildOne(vm)
        assertEquals("cd".repeat(32), vm.uiState.value.payAgain?.earlierTxid)
        assertNull(pending.built.value)
        vm.onAction(SendAction.OnPayAgain(yes = false))
        advanceUntilIdle()
        assertNull(vm.uiState.value.payAgain)
        assertNull(pending.built.value)
        assertEquals("what was typed stays", OTHER, vm.uiState.value.address)

        vm.onAction(SendAction.OnBuild)
        advanceUntilIdle()
        vm.onAction(SendAction.OnPayAgain(yes = true))
        advanceUntilIdle()
        assertNotNull(pending.built.value)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a send whose coins couldn't be marked spent is recorded on Read the coins again`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        buildOne(vm)
        val draft = pending.current()!!
        assertTrue(pending.markSent(draft, WalletFixtures.signed(draft.built.psbtBase64)))
        advanceUntilIdle()
        // Sent: the card offers recording it, not sending or dropping it.
        assertTrue(vm.uiState.value.isSentNotRecorded)

        vm.onAction(SendAction.OnRefresh)
        advanceUntilIdle()

        assertNull(pending.current())
        // The coin is spent; its change waits for a block.
        val summary = store.summary(WalletFixtures.spendable()).getOrThrow()
        assertEquals(0, summary.coinCount)
        assertTrue(summary.awaitingSats > 0)
    }

    @Test
    fun `a kept sent transaction that isn't the build is not recorded`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        buildOne(vm)
        val draft = pending.current()!!
        // Kept in memory as if the saved copy said so; the build itself pays someone else.
        pending.markSent(draft, WalletFixtures.unsignedHex(draft.built.psbtBase64))

        vm.onAction(SendAction.OnRefresh)
        advanceUntilIdle()

        assertEquals(draft.built, pending.built.value)
        assertEquals(1, store.summary(WalletFixtures.spendable()).getOrThrow().coinCount)
        assertTrue(vm.uiState.value.error.contains("isn't the one built here"))
    }

    @Test
    fun `a saved draft that spends a coin this wallet doesn't have is removed`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        // Built from another coin, to the same addresses: its summary describes it right.
        pending.set(WalletFixtures.built(coin = 60_000), WalletFixtures.spendable())

        val vm = viewModel()

        assertNull(pending.built.value)
        assertTrue(vm.uiState.value.error.contains("didn't match this wallet"))
    }

    @Test
    fun `a saved draft whose shown fee rate was worked out another way is kept, with today's rate`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        buildOne(viewModel())
        val built = pending.built.value!!
        val draft = pending.set(built.copy(feeRateSatPerVb = 2.0), WalletFixtures.spendable()).getOrThrow()

        val vm = viewModel()

        // The same draft, its rate worked out again and shown.
        assertEquals(draft.id, pending.current()?.id)
        assertEquals(built, pending.built.value)
        assertEquals(built, vm.uiState.value.built)
    }

    @Test
    fun `a saved draft spending change a block doesn't have yet is removed`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        // A first send went: its change waits for a block.
        val first = store.build(WalletFixtures.spendable(), SendRequest(OTHER, 30_000, 20)).getOrThrow()
        store.applySent(WalletFixtures.spendable(), WalletFixtures.signed(first.psbtBase64), 2).getOrThrow()
        // A draft spending that change, as no build here would.
        val onChange = store.withWallet(WalletFixtures.spendable()) { wallet, _ ->
            val change = wallet.listUnspent().single()
            val script = org.bitcoindevkit.Address(OTHER, org.bitcoindevkit.Network.SIGNET).scriptPubkey()
            org.bitcoindevkit.TxBuilder()
                .addUtxos(listOf(change.outpoint))
                .manuallySelectedOnly()
                .addRecipient(script, org.bitcoindevkit.Amount.fromSat(5_000uL))
                .feeRate(org.bitcoindevkit.FeeRate.fromSatPerVb(2uL))
                .finish(wallet)
                .use { OfflineSend.describe(it, wallet, org.bitcoindevkit.Network.SIGNET) }
        }.getOrThrow()
        pending.set(onChange, WalletFixtures.spendable())

        val vm = viewModel()

        assertNull(pending.built.value)
        assertTrue(vm.uiState.value.error.contains("didn't match this wallet"))
    }

    @Test
    fun `a draft that doesn't match and can't be removed is held from sending`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val file = folder.newFolder().resolve("pending.json")
        pending = PendingSend(file)
        pending.set(WalletFixtures.built(coin = 60_000), WalletFixtures.spendable())
        // A folder with something in it can be neither removed nor emptied.
        file.delete()
        file.mkdirs()
        file.resolve("x").writeText("x")

        val vm = viewModel()

        assertEquals(PendingSend.Hold.MISMATCH, pending.current()!!.hold)
        assertEquals(PendingSend.Hold.MISMATCH, vm.uiState.value.hold)
        // Not shown to the signer while held.
        vm.onAction(SendAction.OnShowQr)
        assertFalse(vm.uiState.value.isQrVisible)
    }

    @Test
    fun `the signer's QR closes once the draft is sent and doesn't open again`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        buildOne(vm)
        vm.onAction(SendAction.OnShowQr)
        assertTrue(vm.uiState.value.isQrVisible)

        pending.markSent(pending.current()!!, "aa")
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.uiState.value.isQrVisible)

        vm.onAction(SendAction.OnShowQr)
        assertFalse(vm.uiState.value.isQrVisible)
    }

    @Test
    fun `a draft whose wallet can't be opened is held, and a later check that passes lifts it`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        buildOne(viewModel())
        val draft = pending.current()!!
        pending.hold(draft, PendingSend.Hold.UNCHECKED)

        val vm = viewModel()

        assertNull(pending.current()!!.hold)
        assertNull(vm.uiState.value.hold)
    }

    @Test
    fun `a draft read back after a restart is held until its check passes`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val file = folder.newFolder().resolve("pending.json")
        pending = PendingSend(file)
        buildOne(viewModel())
        pending = PendingSend(file)
        assertEquals(PendingSend.Hold.UNCHECKED, pending.current()!!.hold)

        val vm = viewModel()

        assertNull(pending.current()!!.hold)
        vm.onAction(SendAction.OnShowQr)
        assertTrue(vm.uiState.value.isQrVisible)
    }

    @Test
    fun `a waiting send is sped up, kept as a draft, and still offered after a restart`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val first = store.build(WalletFixtures.spendable(), com.github.jvsena42.mandacaru.data.wallet.SendRequest(OTHER, 30_000, 20)).getOrThrow()
        val firstHex = WalletFixtures.signed(first.psbtBase64)
        store.applySent(WalletFixtures.spendable(), firstHex, 2).getOrThrow()
        val file = folder.newFolder().resolve("pending.json")
        pending = PendingSend(file)
        val vm = viewModel()
        val waiting = vm.uiState.value.history.first()
        assertTrue(waiting.canSpeedUp)

        vm.onAction(SendAction.OnBump(waiting.txid, "6"))
        advanceUntilIdle()

        assertEquals(waiting.txid, vm.uiState.value.built?.replacesTxid)
        pending = PendingSend(file)
        val again = viewModel()
        assertNull(pending.current()!!.hold)
        assertEquals(waiting.txid, again.uiState.value.built?.replacesTxid)
        again.onAction(SendAction.OnShowQr)
        assertTrue(again.uiState.value.isQrVisible)
    }

    @Test
    fun `a speed up at a rate that isn't higher says so and builds nothing`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val first = store.build(WalletFixtures.spendable(), com.github.jvsena42.mandacaru.data.wallet.SendRequest(OTHER, 30_000, 40)).getOrThrow()
        val firstHex = WalletFixtures.signed(first.psbtBase64)
        store.applySent(WalletFixtures.spendable(), firstHex, 2).getOrThrow()
        val vm = viewModel()

        vm.onAction(SendAction.OnBump(vm.uiState.value.history.first().txid, "4"))
        advanceUntilIdle()

        val state = vm.uiState.value
        assertNull(state.built)
        // Said by the speed up's own button, with the rate that works, not under the send form.
        assertTrue(state.bumpError, state.bumpError.contains("too low to replace") && state.bumpError.contains("or more"))
        assertEquals(state.history.first().txid, state.bumpTxid)
        assertEquals("", state.error)
    }

    @Test
    fun `Start over while the build is being sent says so and keeps it`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val vm = viewModel()
        buildOne(vm)
        val draft = pending.current()!!
        assertTrue(pending.reserve(draft))

        vm.onAction(SendAction.OnStartOver)

        assertEquals(draft.id, pending.current()?.id)
        assertTrue(vm.uiState.value.error.contains("being sent"))
    }

    @Test
    fun `a draft whose wallet file can't be opened is held from sending`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        // The draft names another wallet whose file is a folder, so it can't be opened.
        val other = WalletFixtures.spendable("pkh(${WalletFixtures.ORIGIN_84}${WalletFixtures.XPUB_84}/<0;1>/*)")
        java.io.File(folder.root, other.fileKey + ".sqlite").mkdirs()
        pending.set(WalletFixtures.built(), other)

        val vm = viewModel()

        assertEquals(PendingSend.Hold.UNCHECKED, pending.current()!!.hold)
        assertEquals(PendingSend.Hold.UNCHECKED, vm.uiState.value.hold)
    }

    @Test
    fun `the wallet added last is used, another kept one can be put in use, and one can be removed`() =
        runTest(dispatcher) {
            fund(50_000)
            val other = "pkh(${WalletFixtures.ORIGIN_84}${WalletFixtures.XPUB_84}/<0;1>/*)"
            val wallets = com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences)
            wallets.add(Network.SIGNET, other)
            wallets.add(Network.SIGNET, WalletFixtures.spendable().text)
            senderOnly = true

            val vm = viewModel()

            assertEquals(2, vm.uiState.value.wallets.size)
            assertTrue(vm.uiState.value.wallets.first().isInUse)
            assertEquals(1, (vm.uiState.value.wallet as SendWallet.Ready).summary?.coinCount)

            vm.onAction(SendAction.OnUseWallet(other))
            advanceUntilIdle()
            assertEquals(other, wallets.inUse(Network.SIGNET))
            // The other wallet holds none of the coins funded here.
            assertEquals(0, (vm.uiState.value.wallet as SendWallet.Ready).summary?.coinCount ?: 0)
            assertEquals(other, vm.uiState.value.wallets.first().descriptor)

            vm.onAction(SendAction.OnRemoveWallet(other))
            advanceUntilIdle()
            assertEquals(listOf(WalletFixtures.spendable().text), wallets.list(Network.SIGNET))
            assertTrue(vm.uiState.value.wallet is SendWallet.Ready)
        }

    @Test
    fun `Receive shows the wallet's next unpaid address, and hides it`() = runTest(dispatcher) {
        fund(50_000)
        com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).add(Network.SIGNET, WalletFixtures.spendable().text)
        senderOnly = true
        val vm = viewModel()

        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()

        // Address 0 was paid by the funding, so the next one is shown.
        assertEquals(1L, vm.uiState.value.receive?.index)
        assertFalse(vm.uiState.value.isReceiveWaiting)
        vm.onAction(SendAction.OnDismissReceive)
        assertNull(vm.uiState.value.receive)
    }

    @Test
    fun `the wallet can't be changed while a built transaction waits`() = runTest(dispatcher) {
        fund(50_000)
        com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).add(Network.SIGNET, WalletFixtures.spendable().text)
        senderOnly = true
        val vm = viewModel()
        buildOne(vm)
        val inUse = vm.uiState.value.wallets.first().descriptor

        vm.onAction(SendAction.OnRemoveWallet(inUse))
        advanceUntilIdle()

        assertTrue(vm.uiState.value.error.startsWith("Send or start over"))
        assertEquals(inUse, com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).inUse(Network.SIGNET))
    }

    @Test
    fun `a wallet loaded elsewhere while a draft waits doesn't take the draft's place on the card`() = runTest(dispatcher) {
        fund(50_000)
        val wallets = com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences)
        wallets.add(Network.SIGNET, WalletFixtures.spendable().text)
        senderOnly = true
        val vm = viewModel()
        buildOne(vm)
        val draftWallet = pending.current()!!.wallet

        // As Settings does on a load: the new wallet goes first in the list.
        val other = "pkh(${WalletFixtures.ORIGIN_84}${WalletFixtures.XPUB_84}/<0;1>/*)"
        wallets.add(Network.SIGNET, other)
        advanceUntilIdle()

        assertEquals(draftWallet.text, vm.uiState.value.wallets.single { it.isInUse }.descriptor)
        assertEquals(1, (vm.uiState.value.wallet as SendWallet.Ready).summary?.coinCount)
    }

    @Test
    fun `a wallet removed from the list is not taken back from the node`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        node = RunningNode("SIGNET", "38332", java.io.File("cookie"), "127.0.0.1:1")
        val vm = viewModel()
        val inUse = vm.uiState.value.wallets.single().descriptor

        vm.onAction(SendAction.OnRemoveWallet(inUse))
        advanceUntilIdle()

        // As on a phone whose node never had one.
        assertEquals(SendWallet.NoWallet, vm.uiState.value.wallet)
        vm.onAction(SendAction.OnShowReceive)
        advanceUntilIdle()
        assertNull(vm.uiState.value.receive)
    }

    @Test
    fun `with Sender only a wallet loaded in Settings shows on an open card`() = runTest(dispatcher) {
        fund(50_000)
        senderOnly = true
        val vm = viewModel()
        assertEquals(SendWallet.NoneSaved, vm.uiState.value.wallet)

        com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).add(Network.SIGNET, WalletFixtures.spendable().text)
        advanceUntilIdle()

        assertEquals(1, (vm.uiState.value.wallet as SendWallet.Ready).summary?.coinCount)
    }

    @Test
    fun `a draft built on another network than the one picked now is not shown to the signer`() = runTest(dispatcher) {
        fund(50_000)
        com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).add(Network.SIGNET, WalletFixtures.spendable().text)
        pending.set(WalletFixtures.built(), WalletFixtures.spendable()).getOrThrow()
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "BITCOIN"
        senderOnly = true
        val vm = viewModel()

        vm.onAction(SendAction.OnShowQr)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isDraftOtherNetwork)
        assertFalse(vm.uiState.value.isQrVisible)
        assertTrue(vm.uiState.value.error.startsWith("This transaction was built on another network"))
        assertEquals(WalletFixtures.spendable().text, vm.uiState.value.wallets.single { it.isInUse }.descriptor)
    }

    @Test
    fun `a speed up is not built while a draft waits`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        val first = store.build(WalletFixtures.spendable(), com.github.jvsena42.mandacaru.data.wallet.SendRequest(OTHER, 30_000, 20)).getOrThrow()
        store.applySent(WalletFixtures.spendable(), WalletFixtures.signed(first.psbtBase64), 2).getOrThrow()
        val vm = viewModel()
        val waiting = vm.uiState.value.history.first()
        // A draft still to be signed, as a build leaves it.
        val draft = pending.set(WalletFixtures.built(), WalletFixtures.spendable()).getOrThrow()

        vm.onAction(SendAction.OnBump(waiting.txid, "9"))
        advanceUntilIdle()

        assertEquals(draft.id, pending.current()?.id)
        assertTrue(vm.uiState.value.error.startsWith("Send or start over"))
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a saved draft that says it replaces a waiting send it doesn't replace is removed`() = runTest(dispatcher) {
        fund(50_000)
        store.withWallet(WalletFixtures.spendable()) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 40_000, prevByte = 0x22))
            wallet.persist(persister)
        }.getOrThrow()
        loaded(WalletFixtures.WPKH)
        val first = store.build(WalletFixtures.spendable(), com.github.jvsena42.mandacaru.data.wallet.SendRequest(OTHER, 30_000, 20)).getOrThrow()
        store.applySent(WalletFixtures.spendable(), WalletFixtures.signed(first.psbtBase64), 2).getOrThrow()
        val waiting = org.bitcoindevkit.Transaction(WalletFixtures.unsignedHex(first.psbtBase64).hexToByteArray())
            .use { tx -> tx.computeTxid().use { it.toString() } }
        // A new payment from the other coin, with a replaces label it has no right to.
        val unrelated = store.build(WalletFixtures.spendable(), com.github.jvsena42.mandacaru.data.wallet.SendRequest(OTHER, 10_000, 90)).getOrThrow()
        pending.set(unrelated.copy(replacesTxid = waiting), WalletFixtures.spendable())

        val vm = viewModel()

        assertNull(pending.built.value)
        assertTrue(vm.uiState.value.error.contains("didn't match this wallet"))
    }

    @Test
    fun `the card reads the coins once the node counts as running`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        node = null
        // Not left to run until idle, which would let the wait for the node run out.
        val vm = SendViewModel(status, preferences, { node }, { senderOnly }, store, pending, readFromPeers = null)
        runCurrent()
        assertTrue(vm.uiState.value.syncNote.contains("isn't running"))

        // Longer than the five minutes it used to wait.
        advanceTimeBy(600_000)
        runCurrent()
        assertNull(preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS])
        node = RunningNode("SIGNET", "38332", java.io.File("cookie"), "127.0.0.1:1")
        advanceTimeBy(6_000)
        runCurrent()

        // Remembered for Sender only runs without a tap.
        assertNotNull(preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS])
    }

    @Test
    fun `a saved draft that this wallet doesn't describe the same way is removed`() = runTest(dispatcher) {
        fund(50_000)
        loaded(WalletFixtures.WPKH)
        buildOne(viewModel())
        val built = pending.built.value!!
        // The change shown as a payment: what the saved summary says no longer matches the PSBT.
        val relabelled = built.copy(outputs = built.outputs.map { it.copy(kind = OutputKind.RECIPIENT) })
        pending.set(relabelled, WalletFixtures.spendable())

        val vm = viewModel()

        assertNull(pending.built.value)
        assertTrue(vm.uiState.value.error.contains("didn't match this wallet"))
    }

    @Test
    fun `an address pasted over another starts with no amount`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnSendAllChanged(true))

        vm.onAction(SendAction.OnAddressChanged(WalletFixtures.FIRST_ADDRESS_84))

        assertFalse(vm.uiState.value.isSendAll)

        // An address being typed keeps its amount until it is a whole address.
        vm.onAction(SendAction.OnAddressChanged(""))
        vm.onAction(SendAction.OnAmountChanged("1000"))
        vm.onAction(SendAction.OnAddressChanged("tb1q"))
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        assertEquals("1000", vm.uiState.value.amount)

        // The same address pasted again, with spaces around it or in capitals, is the same payee.
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnAddressChanged(" $OTHER "))
        vm.onAction(SendAction.OnAddressChanged(OTHER.uppercase()))
        assertEquals("1000", vm.uiState.value.amount)

        // Mixed case is no address: another payee.
        vm.onAction(SendAction.OnAmountChanged("1000"))
        vm.onAction(SendAction.OnAddressChanged(OTHER.replaceFirst("q", "Q")))
        assertEquals("", vm.uiState.value.amount)
        vm.onAction(SendAction.OnAddressChanged(OTHER))
        vm.onAction(SendAction.OnAmountChanged("1000"))

        // A whole address edited, even keeping its start, is another payee.
        vm.onAction(SendAction.OnAddressChanged(OTHER.dropLast(6)))
        assertEquals("", vm.uiState.value.amount)
    }

    @Test
    fun `a built transaction keeps the card shown with no wallet`() {
        val state = SendUiState(wallet = SendWallet.NoWallet, built = WalletFixtures.built())

        assertTrue(state.isShown(needsDescriptor = false))
    }

    @Test
    fun `a rate above 100 sat per vB is a warning, and a fee over a tenth of the amount is a plain note`() {
        fun state(fee: Long, rate: Long, paid: Long) = SendUiState(
            built = BuiltSend(
                psbtBase64 = "",
                inputs = emptyList(),
                outputs = listOf(BuiltOutput(OTHER, paid, OutputKind.RECIPIENT), BuiltOutput(OTHER, 5, OutputKind.CHANGE)),
                feeSats = fee,
                feeRateSatPerVb = rate.toDouble(),
            ),
        )
        state(fee = 1_000, rate = 10, paid = 100_000_000).let {
            assertFalse(it.isFeeRateHigh)
            assertNull(it.feeSharePercent)
        }
        state(fee = 141, rate = 1, paid = 1_000).let {
            assertFalse(it.isFeeRateHigh)
            assertEquals(14L, it.feeSharePercent)
        }
        assertTrue(state(fee = 282_000, rate = 2_000, paid = 100_000_000).isFeeRateHigh)
    }

    private companion object {
        const val OTHER = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
        val EXIT_ID = mesh(0x0000_0002L)
    }
}
