package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.wallet.BuiltOutput
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OfflineWalletStore
import com.github.jvsena42.mandacaru.data.wallet.OutputKind
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures
import com.github.jvsena42.mandacaru.domain.model.WalletDescriptorStatus
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
    private val pending = PendingSend()
    private lateinit var store: OfflineWalletStore

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = OfflineWalletStore(folder.root, dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val preferences = MapPreferences().apply { strings[PreferenceKeys.CURRENT_NETWORK] = "SIGNET" }
    private var senderOnly = false

    private fun TestScope.viewModel(): SendViewModel = SendViewModel(
        descriptors = status,
        preferences = preferences,
        electrumUrl = { "tcp://127.0.0.1:1" },
        isNodeRunning = { false },
        isSenderOnly = { senderOnly },
        store = store,
        pending = pending,
    ).also { advanceUntilIdle() }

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
        viewModel()

        senderOnly = true
        status.value = WalletDescriptorStatus()
        val vm = viewModel()

        val wallet = vm.uiState.value.wallet as SendWallet.Ready
        assertEquals(1, wallet.summary?.coinCount)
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
    fun `a payment request fills the address and amount`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAction(SendAction.OnSendAllChanged(true))

        vm.onAction(SendAction.OnAddressChanged("bitcoin:$OTHER?amount=0.0002"))

        assertEquals(OTHER, vm.uiState.value.address)
        assertEquals("20000", vm.uiState.value.amount)
        assertFalse(vm.uiState.value.isSendAll)
    }

    @Test
    fun `a fee over a tenth of the amount or above 100 sat per vB is flagged`() {
        fun state(fee: Long, rate: Long, paid: Long) = SendUiState(
            built = BuiltSend(
                psbtBase64 = "",
                inputs = emptyList(),
                outputs = listOf(BuiltOutput(OTHER, paid, OutputKind.RECIPIENT), BuiltOutput(OTHER, 5, OutputKind.CHANGE)),
                feeSats = fee,
                feeRateSatPerVb = rate,
            ),
        )
        assertFalse(state(fee = 1_000, rate = 10, paid = 100_000_000).isFeeHigh)
        assertTrue(state(fee = 11_000, rate = 10, paid = 100_000).isFeeHigh)
        assertTrue(state(fee = 282_000, rate = 2_000, paid = 100_000_000).isFeeHigh)
    }

    private companion object {
        const val OTHER = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
    }
}
