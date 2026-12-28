package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.wallet.OfflineWalletStore
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SavedWallets
import com.github.jvsena42.mandacaru.data.wallet.ScannedSends
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures
import com.github.jvsena42.mandacaru.domain.model.WalletDescriptorStatus
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.domain.scan.BdkTransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.DefaultQrTransactionScanner
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Transaction
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * One payment all the way on the sender phone, with its own files: built, signed, sent by radio
 * to an exit that broadcasts it, and something going wrong on the way. The person then pays the
 * same address again, as they would. Whatever went wrong, the network never gets two payments
 * that could both go through.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStdlibApi::class)
class WholePaymentTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val spendable = WalletFixtures.spendable()
    private val preferences = MapPreferences().apply { strings[PreferenceKeys.CURRENT_NETWORK] = "SIGNET" }
    private val radio = FakeRadioLink()

    // What the exit passed on, as raw hex.
    private val network = mutableListOf<String>()
    private var answer: (OffgridMessage.Sent) -> OffgridMessage.Sent? = { it }
    private var answerKey = "07"
    private lateinit var phone: Phone

    /** The app as it starts: everything it knows comes from its files. */
    private inner class Phone {
        val pending = PendingSend(File(folder.root, "pending"))
        val store = OfflineWalletStore(folder.root, dispatcher, tried = pending.tried)
        val scope = CoroutineScope(dispatcher + Job())
        val settings = OffgridSettings(preferences, scope).apply { setExitId(EXIT) }
        val wallets = SavedWallets(preferences)
        val send = SendViewModel(
            descriptors = MutableStateFlow(WalletDescriptorStatus(listOf(WalletFixtures.WPKH), isKnown = true)),
            preferences = preferences,
            runningNode = { null },
            isSenderOnly = { true },
            store = store,
            pending = pending,
            nodeWaitLimit = kotlin.time.Duration.parse("1m"),
        )
        val confirm = TransactionViewModel(
            FakeFlorestaRpc(), DefaultQrTransactionScanner(), BdkTransactionDecoder(), radio, settings, RadioLog(), dispatcher, pending,
            onBuiltSent = { wallet, hex -> store.applySent(wallet, hex, 2).map { } },
            onScannedSent = { hex -> ScannedSends(store, wallets).record(hex, 2) },
            hasBadSignature = { hex -> ScannedSends(store, wallets).hasBadSignature(hex) },
        )

        fun close() {
            send.viewModelScope.cancel()
            confirm.viewModelScope.cancel()
            scope.cancel()
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        radio.exitKey = "07"
        val parts = mutableMapOf<Int, ByteArray>()
        radio.onSend = { _, bytes ->
            (OffgridCodec.decode(bytes) as? OffgridMessage.TxPart)?.let { part ->
                parts[part.index] = part.data
                if (parts.size == part.count) {
                    val raw = (0 until part.count).map { parts.getValue(it) }.reduce(ByteArray::plus)
                    parts.clear()
                    network += raw.toHexString()
                    val txid = Transaction(raw).use { it.computeTxid().toString() }.hexToByteArray()
                    answer(OffgridMessage.Sent(part.sessionId, txid, part.attempt))
                        ?.let { radio.receive(EXIT, OffgridCodec.encode(it), key = answerKey) }
                }
            }
            SendResult.Delivered
        }
    }

    @After
    fun tearDown() {
        phone.close()
        Dispatchers.resetMain()
    }

    // Two coins, each enough for the payment alone.
    private suspend fun TestScope.start() {
        phone = Phone()
        phone.wallets.add(spendable.network, spendable.text)
        addCoin(0x11)
        addCoin(0x12)
        restart()
    }

    private suspend fun addCoin(prevByte: Int) = phone.store.withWallet(spendable) { wallet, persister ->
        val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
        WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000, prevByte = prevByte))
        wallet.persist(persister)
    }.getOrThrow()

    private fun TestScope.restart() {
        phone.close()
        phone = Phone()
        advanceUntilIdle()
    }

    private fun TestScope.build(rate: String = "2"): String? {
        phone.send.onAction(SendAction.OnAddressChanged(PAYEE))
        phone.send.onAction(SendAction.OnAmountChanged("30000"))
        phone.send.onAction(SendAction.OnFeeRateChanged(rate))
        phone.send.onAction(SendAction.OnBuild)
        advanceUntilIdle()
        return phone.pending.current()?.built?.psbtBase64
    }

    private fun TestScope.scan(signedHex: String) {
        phone.confirm.onAction(TransactionAction.OnClickScan)
        phone.confirm.onAction(TransactionAction.OnScanPasteSubmitted(signedHex))
        advanceUntilIdle()
        assertNotNull(phone.confirm.uiState.value.scanError, phone.confirm.uiState.value.decodedTx)
    }

    private fun TestScope.sendByRadio() {
        phone.confirm.onAction(TransactionAction.OnSendByRadio)
        advanceUntilIdle()
    }

    private fun TestScope.startOver() {
        phone.send.onAction(SendAction.OnStartOver)
        advanceUntilIdle()
        assertNull(phone.pending.current())
    }

    private fun TestScope.pay(rate: String = "2") {
        scan(WalletFixtures.signed(build(rate)!!))
        sendByRadio()
    }

    private fun inputsOf(hex: String): Set<String> = Transaction(hex.hexToByteArray()).use { tx ->
        tx.input().map { "${it.previousOutput.txid}:${it.previousOutput.vout}" }.toSet()
    }

    private fun assertOnlyOneCanGoThrough(sent: Int) {
        assertEquals(sent, network.distinct().size)
        val coins = network.distinct().map(::inputsOf)
        coins.forEachIndexed { i, a -> coins.drop(i + 1).forEach { b -> assertTrue("$a and $b share no coin", a.any { it in b }) } }
    }

    @Test
    fun `nothing goes wrong, and a second payment is one the person asked for`() = runTest(dispatcher) {
        start()
        pay()
        assertTrue(phone.confirm.uiState.value.isRadioResultGood)
        assertNull(phone.pending.current())
        assertTrue(phone.pending.tried.all.value.isEmpty())
        assertEquals(1, network.size)
        assertEquals("the form no longer offers to pay it again", "", phone.send.uiState.value.address)
        assertEquals("", phone.send.uiState.value.amount)
        pay()
        assertNull(phone.send.uiState.value.payAgain)
        assertEquals(2, network.distinct().size)
    }

    @Test
    fun `the exit's answer is lost`() = runTest(dispatcher) {
        start()
        answer = { null }
        pay()
        assertTrue(phone.send.uiState.value.isMaybeSent)
        startOver()
        pay(rate = "5")
        assertOnlyOneCanGoThrough(sent = 2)
    }

    @Test
    fun `the app is closed while the exit's answer is waited for`() = runTest(dispatcher) {
        start()
        answer = { null }
        scan(WalletFixtures.signed(build()!!))
        phone.confirm.onAction(TransactionAction.OnSendByRadio)
        testScheduler.runCurrent()
        assertEquals(1, network.size)
        restart()
        assertTrue(phone.send.uiState.value.isMaybeSent)
        startOver()
        restart()
        pay(rate = "5")
        assertOnlyOneCanGoThrough(sent = 2)
    }

    @Test
    fun `it is started over before the signed one is scanned, and the answer is lost`() = runTest(dispatcher) {
        start()
        answer = { null }
        val signed = WalletFixtures.signed(build()!!)
        startOver()
        scan(signed)
        sendByRadio()
        assertEquals(1, network.size)
        restart()
        pay(rate = "5")
        assertOnlyOneCanGoThrough(sent = 2)
    }

    @Test
    fun `a read of the coins finds it went after it was started over`() = runTest(dispatcher) {
        start()
        answer = { null }
        pay()
        startOver()
        phone.store.applySent(spendable, network.single(), 2).getOrThrow()
        assertNull(build())
        assertTrue(phone.send.uiState.value.error, phone.send.uiState.value.error.contains("went out after all"))
        assertEquals("", phone.send.uiState.value.address)
        assertOnlyOneCanGoThrough(sent = 1)
    }

    @Test
    fun `the network is changed between the scan and the send`() = runTest(dispatcher) {
        start()
        val signed = WalletFixtures.signed(build()!!)
        // With no draft left, only the addresses shown say which network it was checked for.
        startOver()
        scan(signed)
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "BITCOIN"
        sendByRadio()
        assertTrue(network.isEmpty())
        assertTrue(radio.sent.isEmpty())
    }

    @Test
    fun `a signed copy kept from before is asked about once another payment may have gone`() = runTest(dispatcher) {
        start()
        answer = { null }
        val kept = WalletFixtures.signed(build()!!)
        startOver()
        // Never sent, so nothing ties the next build to its coin: the wallet picks at random, here the other.
        var next = build()!!
        while (inputsOf(WalletFixtures.signed(next)) == inputsOf(kept)) {
            startOver()
            next = build()!!
        }
        scan(WalletFixtures.signed(next))
        sendByRadio()
        startOver()
        assertEquals(1, network.distinct().size)

        scan(kept)
        sendByRadio()
        assertEquals("nothing leaves before the person says so", 1, network.distinct().size)
        assertEquals(SendWay.RADIO, phone.confirm.uiState.value.payAgain?.way)
        phone.confirm.onAction(TransactionAction.OnPayAgain(yes = false))
        advanceUntilIdle()
        assertOnlyOneCanGoThrough(sent = 1)

        sendByRadio()
        phone.confirm.onAction(TransactionAction.OnPayAgain(yes = true))
        advanceUntilIdle()
        assertEquals("they said to", 2, network.distinct().size)
    }

    @Test
    fun `a scanned send that went takes its payee off the form`() = runTest(dispatcher) {
        start()
        val signed = WalletFixtures.signed(build()!!)
        startOver()
        assertEquals(PAYEE, phone.send.uiState.value.address)
        scan(signed)
        sendByRadio()
        assertTrue(phone.confirm.uiState.value.isRadioResultGood)
        assertEquals("", phone.send.uiState.value.address)
        assertEquals("", phone.send.uiState.value.amount)
    }

    @Test
    fun `a scanned one with a made up signature over the wallet's coins never leaves`() = runTest(dispatcher) {
        start()
        val psbt = build()!!
        startOver()
        scan(WalletFixtures.signedLooking(psbt))
        sendByRadio()
        val sheet = phone.confirm.uiState.value
        assertTrue(sheet.radioResult, sheet.radioResult.contains("isn't valid for your coin"))
        assertTrue(!sheet.isRadioResultGood)
        assertTrue(radio.sent.isEmpty())
        assertTrue("it has no say in the next build", phone.pending.tried.all.value.isEmpty())

        // The same one, signed for real, still goes.
        scan(WalletFixtures.signed(psbt))
        sendByRadio()
        assertTrue(phone.confirm.uiState.value.isRadioResultGood)
        assertEquals(1, network.size)
    }

    @Test
    fun `the answer comes by another key than the exit's`() = runTest(dispatcher) {
        start()
        answerKey = "08"
        pay()
        assertTrue(!phone.confirm.uiState.value.isRadioResultGood)
        assertTrue(phone.send.uiState.value.isMaybeSent)
        startOver()
        pay(rate = "5")
        assertOnlyOneCanGoThrough(sent = 2)
    }

    private companion object {
        val EXIT = mesh(0xE1L)
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
    }
}
