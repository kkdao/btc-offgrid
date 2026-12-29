package com.github.jvsena42.mandacaru.presentation.ui.screens.settings

import com.github.jvsena42.mandacaru.presentation.utils.RestartRequests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import android.content.Context
import com.github.jvsena42.mandacaru.common.CoroutineDispatchers
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.model.WalletDescriptorStatus
import com.github.jvsena42.mandacaru.domain.scan.DescriptorQrScanner
import com.github.jvsena42.mandacaru.domain.scan.DescriptorScanState
import com.github.jvsena42.mandacaru.fakes.FakeAppUpdateRepository
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeGeoIpDatabaseRepository
import com.github.jvsena42.mandacaru.fakes.FakeWalletDescriptorRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock

/**
 * Covers the copy-descriptor-to-clipboard flow added in #113: tapping a loaded descriptor
 * surfaces the "copied" confirmation, and clearing it resets the message. The clipboard
 * write itself lives in the Composable; the ViewModel only owns the confirmation message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var rpc: FakeFlorestaRpc
    private lateinit var preferences: FakePreferences
    private val restarts = RestartRequests()
    private lateinit var appUpdateRepository: FakeAppUpdateRepository
    private lateinit var descriptorScanner: FakeDescriptorQrScanner
    private lateinit var walletDescriptorRepository: FakeWalletDescriptorRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        rpc = FakeFlorestaRpc()
        preferences = FakePreferences()
        appUpdateRepository = FakeAppUpdateRepository()
        descriptorScanner = FakeDescriptorQrScanner()
        walletDescriptorRepository = FakeWalletDescriptorRepository()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val exitMode = kotlinx.coroutines.flow.MutableStateFlow(false)

    private fun buildViewModel(): SettingsViewModel {
        val vm = SettingsViewModel(
            florestaRpc = rpc,
            preferencesDataSource = preferences,
            appUpdateRepository = appUpdateRepository,
            geoIpDatabaseRepository = FakeGeoIpDatabaseRepository(),
            descriptorScanner = descriptorScanner,
            walletDescriptorRepository = walletDescriptorRepository,
            context = mock(Context::class.java),
            logFile = { null },
            exitMode = exitMode,
            dispatchers = CoroutineDispatchers(io = dispatcher, default = dispatcher),
            restarts = restarts,
        )
        // runCurrent (not advanceUntilIdle): observeRescanState is an infinite delay loop
        // that would never let advanceUntilIdle return; runCurrent parks it at the first delay.
        dispatcher.scheduler.runCurrent()
        return vm
    }

    @Test
    fun `sharing a descriptor opens the share sheet and dismissing closes it`() {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnClickShareDescriptor(DESCRIPTOR))
        dispatcher.scheduler.runCurrent()
        assertEquals(DESCRIPTOR, vm.uiState.value.descriptorToShare)

        vm.onAction(SettingsAction.OnDismissDescriptorShareSheet)
        dispatcher.scheduler.runCurrent()
        assertEquals(null, vm.uiState.value.descriptorToShare)
    }

    @Test
    fun `clearing the snackbar resets the message`() {
        val vm = buildViewModel()
        // Seed a message synchronously via the private-key rejection path.
        vm.onAction(SettingsAction.OnDescriptorChanged("xprv9s21ZrQH143K3GJpoapnV8SFfuZcECeGTqTKP9HYSnmgYfq6"))
        vm.onAction(SettingsAction.OnClickUpdateDescriptor)
        dispatcher.scheduler.runCurrent()
        assertTrue(vm.uiState.value.snackBarMessage.isNotEmpty())

        vm.onAction(SettingsAction.ClearSnackBarMessage)
        dispatcher.scheduler.runCurrent()

        assertEquals("", vm.uiState.value.snackBarMessage)
    }

    @Test
    fun `an exit with no wallet gets no descriptor badge, and turning exit off brings it back`() {
        exitMode.value = true
        val vm = buildViewModel()
        walletDescriptorRepository.status.value = WalletDescriptorStatus(isKnown = true)
        dispatcher.scheduler.runCurrent()

        assertEquals(false, vm.uiState.value.needsDescriptor)

        exitMode.value = false
        dispatcher.scheduler.runCurrent()

        assertEquals(true, vm.uiState.value.needsDescriptor)
    }

    @Test
    fun `descriptors come from the repository`() {
        val vm = buildViewModel()

        walletDescriptorRepository.status.value =
            WalletDescriptorStatus(descriptors = listOf(DESCRIPTOR), isKnown = true)
        dispatcher.scheduler.runCurrent()

        assertEquals(listOf(DESCRIPTOR), vm.uiState.value.descriptors)
    }

    @Test
    fun `loading a descriptor refreshes the repository so the prompts clear immediately`() =
        runTest(dispatcher) {
            // A signet key: on mainnet, the default, it is refused as another network's.
            preferences.setString(PreferenceKeys.CURRENT_NETWORK, "SIGNET")
            rpc.loadDescriptorResult = Result.success(JSONObject())
            val vm = buildViewModel()

            vm.onAction(SettingsAction.OnDescriptorChanged(DESCRIPTOR))
            vm.onAction(SettingsAction.OnClickUpdateDescriptor)
            runCurrent()

            assertEquals(1, walletDescriptorRepository.refreshCount)
            assertEquals(listOf(DESCRIPTOR), rpc.loadedDescriptors)
            assertTrue(vm.uiState.value.isLoading)

            // The loading state is held for a moment after the answer
            advanceTimeBy(LOADING_HOLD_MS)
            runCurrent()
            assertFalse(vm.uiState.value.isLoading)

            // observeRescanState polls forever; runTest would otherwise wait for it
            vm.viewModelScope.cancel()
        }

    @Test
    fun `a wallet the node has already is told in plain words`() = runTest(dispatcher) {
        // A signet key: on mainnet, the default, it is refused as another network's.
        preferences.setString(PreferenceKeys.CURRENT_NETWORK, "SIGNET")
        rpc.loadDescriptorResult = Result.failure(Exception("Descriptor already cached"))
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnDescriptorChanged(DESCRIPTOR))
        vm.onAction(SettingsAction.OnClickUpdateDescriptor)
        runCurrent()

        assertEquals("This wallet is already loaded.", vm.uiState.value.snackBarMessage)
        vm.viewModelScope.cancel()
    }

    @Test
    fun `another load failure keeps the node's words`() = runTest(dispatcher) {
        // A signet key: on mainnet, the default, it is refused as another network's.
        preferences.setString(PreferenceKeys.CURRENT_NETWORK, "SIGNET")
        rpc.loadDescriptorResult = Result.failure(Exception("Invalid descriptor"))
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnDescriptorChanged(DESCRIPTOR))
        vm.onAction(SettingsAction.OnClickUpdateDescriptor)
        runCurrent()

        assertEquals("Invalid descriptor", vm.uiState.value.snackBarMessage)
        vm.viewModelScope.cancel()
    }

    @Test
    fun `with Sender only a wallet is kept on the phone and the node is not asked`() = runTest(dispatcher) {
        preferences.setString(PreferenceKeys.CURRENT_NETWORK, "SIGNET")
        val vm = SettingsViewModel(
            florestaRpc = rpc,
            preferencesDataSource = preferences,
            appUpdateRepository = appUpdateRepository,
            geoIpDatabaseRepository = FakeGeoIpDatabaseRepository(),
            descriptorScanner = descriptorScanner,
            walletDescriptorRepository = walletDescriptorRepository,
            context = mock(Context::class.java),
            logFile = { null },
            exitMode = exitMode,
            dispatchers = CoroutineDispatchers(io = dispatcher, default = dispatcher),
            isSenderOnly = { true },
        )
        runCurrent()

        try {
            vm.onAction(SettingsAction.OnDescriptorChanged(DESCRIPTOR))
            vm.onAction(SettingsAction.OnClickUpdateDescriptor)
            runCurrent()

            val kept = com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences)
                .inUse(org.bitcoindevkit.Network.SIGNET)
            assertEquals("Wallet loaded", vm.uiState.value.snackBarMessage)
            assertTrue(rpc.loadedDescriptors.isEmpty())
            // The field, Scan and Load are usable again.
            assertFalse(vm.uiState.value.isLoading)
            assertTrue(kept.orEmpty(), kept.orEmpty().contains("tpubDC8msFGeGuwnKG9Upg7DM2b4DaRqg3CUZa5g8v2SRQ6K4NSkxUgd7HsL2XVWbVm39yBA4LAxysQAm397zwQSQoQgewGiYZqrA9DsP4zbQ1M"))
            assertEquals(listOf(kept), vm.uiState.value.keptWallets)
        } finally {
            // observeRescanState polls forever; runTest would otherwise wait for it
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `typed descriptor text loses any whitespace`() {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnDescriptorChanged(" $ZPUB\n"))
        dispatcher.scheduler.runCurrent()

        assertEquals(ZPUB, vm.uiState.value.descriptorText)
    }

    @Test
    fun `a corrupted extended key is rejected before reaching the node`() = runTest(dispatcher) {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnDescriptorChanged(ZPUB.dropLast(1)))
        vm.onAction(SettingsAction.OnClickUpdateDescriptor)
        runCurrent()

        assertTrue(vm.uiState.value.snackBarMessage.contains("checksum"))
        assertEquals(emptyList<String>(), rpc.loadedDescriptors)
        assertFalse(vm.uiState.value.isLoading)
        vm.viewModelScope.cancel()
    }

    @Test
    fun `a key of another network than the one picked is neither kept nor sent to the node`() = runTest(dispatcher) {
        preferences.setString(PreferenceKeys.CURRENT_NETWORK, "SIGNET")
        val vm = buildViewModel()
        // A failed check must still stop its rescan polling, or the run waits on it forever.
        try {
            // A mainnet key while signet is picked.
            vm.onAction(SettingsAction.OnDescriptorChanged(ZPUB))
            vm.onAction(SettingsAction.OnClickUpdateDescriptor)
            runCurrent()

            assertTrue(vm.uiState.value.snackBarMessage, vm.uiState.value.snackBarMessage.startsWith("This key is for another network"))
            assertEquals(emptyList<String>(), rpc.loadedDescriptors)
            assertEquals(
                emptyList<String>(),
                com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).list(org.bitcoindevkit.Network.SIGNET),
            )
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `a key cut short is neither kept nor sent to the node`() = runTest(dispatcher) {
        preferences.setString(PreferenceKeys.CURRENT_NETWORK, "SIGNET")
        val vm = buildViewModel()
        // A failed check must still stop its rescan polling, or the run waits on it forever.
        try {
            // A signer's key text with the end of its key lost while pasting.
            vm.onAction(SettingsAction.OnDescriptorChanged("[73c5da0a/84h/1h/0h]" + DESCRIPTOR.substringAfter("]").take(72)))
            vm.onAction(SettingsAction.OnClickUpdateDescriptor)
            runCurrent()

            assertTrue(vm.uiState.value.snackBarMessage, vm.uiState.value.snackBarMessage.startsWith("This doesn't read as"))
            assertEquals(emptyList<String>(), rpc.loadedDescriptors)
            assertEquals(
                emptyList<String>(),
                com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences).list(org.bitcoindevkit.Network.SIGNET),
            )
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `expanding descriptors is idempotent unlike toggling`() {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.ExpandDescriptors)
        vm.onAction(SettingsAction.ExpandDescriptors)
        dispatcher.scheduler.runCurrent()

        assertTrue(vm.uiState.value.isDescriptorsExpanded)
    }

    @Test
    fun `a valid electrum port is saved and shown with the tcp suffix`() {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnElectrumPortChanged("50002"))
        vm.onAction(SettingsAction.OnClickApplyElectrumPort)
        dispatcher.scheduler.runCurrent()

        assertEquals("127.0.0.1:50002:t", vm.uiState.value.electrumAddress)
        assertEquals("50002", vm.uiState.value.savedElectrumPort)
        assertTrue(vm.uiState.value.isLoading)
    }

    @Test
    fun `an electrum port that collides with rpc is rejected without restarting`() {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnElectrumPortChanged("8332"))
        vm.onAction(SettingsAction.OnClickApplyElectrumPort)
        dispatcher.scheduler.runCurrent()

        assertEquals(R.string.electrum_port_error_rpc, vm.uiState.value.electrumPortError)
        assertEquals("", vm.uiState.value.savedElectrumPort)
        assertEquals(false, vm.uiState.value.isLoading)
    }

    @Test
    fun `typing the default electrum port does not restart`() {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnElectrumPortChanged("50001"))
        vm.onAction(SettingsAction.OnClickApplyElectrumPort)
        dispatcher.scheduler.runCurrent()

        assertEquals(false, vm.uiState.value.isLoading)
        assertEquals("", vm.uiState.value.electrumPortText)
    }

    @Test
    fun `electrum port input keeps only up to five digits`() {
        val vm = buildViewModel()

        vm.onAction(SettingsAction.OnElectrumPortChanged("5a00021"))

        assertEquals("50002", vm.uiState.value.electrumPortText)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.loadWithYear(
        year: Int,
        result: Result<JSONObject>?,
        holdMs: Long = LOADING_HOLD_MS,
    ): SettingsViewModel {
        preferences.setString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, "2024")
        rpc.loadDescriptorResult = result
        val vm = buildViewModel()
        vm.onAction(SettingsAction.OnLoadYearSelected(year))
        vm.onAction(SettingsAction.OnDescriptorChanged(ZPUB))
        vm.onAction(SettingsAction.OnClickUpdateDescriptor)
        runCurrent()
        assertEquals(1, rpc.loadedDescriptors.size)
        advanceTimeBy(holdMs)
        runCurrent()
        return vm
    }

    private suspend fun searchedFrom() = preferences.getString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, "")
    private suspend fun isRescanOwed() = preferences.getBoolean(PreferenceKeys.WALLET_NEEDS_RESCAN, false)

    @Test
    fun `an older year picked for a wallet is kept once the node has the wallet, and its coins are looked for`() = runTest(dispatcher) {
        val vm = loadWithYear(2019, Result.success(JSONObject()))
        assertEquals("2019", searchedFrom())
        assertTrue(isRescanOwed())
        assertEquals(2019, vm.uiState.value.walletBirthdayYear)
        assertEquals(null, vm.uiState.value.loadFromYear)
        vm.viewModelScope.cancel()
    }

    @Test
    fun `the restart for an older year is asked for with nobody on the page, and after the page has gone`() = runTest(dispatcher) {
        val vm = loadWithYear(2019, Result.success(JSONObject()), holdMs = 0)
        assertEquals("2019", searchedFrom())
        var asks = 0
        val reader = launch { restarts.asked.collect { asks++ } }
        runCurrent()
        assertEquals(0, asks)
        // The app was closed in the second between the save and the restart.
        vm.viewModelScope.cancel()
        advanceTimeBy(RESTART_HOLD_MS)
        runCurrent()
        assertEquals(1, asks)
        reader.cancel()
    }

    @Test
    fun `an app closed while the wallet loads still keeps its older year, saved with no pause`() = runTest(dispatcher) {
        preferences.setString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, "2024")
        rpc.loadDescriptorResult = Result.success(JSONObject())
        val answer = CompletableDeferred<Unit>()
        rpc.beforeLoadAnswer = { answer.await() }
        val vm = buildViewModel()
        vm.onAction(SettingsAction.OnLoadYearSelected(2019))
        vm.onAction(SettingsAction.OnDescriptorChanged(ZPUB))
        vm.onAction(SettingsAction.OnClickUpdateDescriptor)
        runCurrent()
        assertEquals(1, rpc.loadedDescriptors.size)
        assertEquals("2024", searchedFrom())

        vm.viewModelScope.cancel()
        answer.complete(Unit)
        runCurrent()
        // No time has passed since the node's answer.
        assertEquals("2019", searchedFrom())
        assertTrue(isRescanOwed())
        advanceTimeBy(RESTART_HOLD_MS)
        runCurrent()
        assertEquals(Unit, withTimeoutOrNull(1) { restarts.asked.first() })
    }

    @Test
    fun `the network, mobile data and the server port ask for a restart too, also when the app is closed`() = runTest(dispatcher) {
        val changes = listOf<(SettingsViewModel) -> Unit>(
            { it.onAction(SettingsAction.OnNetworkSelected("SIGNET")) },
            { it.onAction(SettingsAction.OnToggleMobileData(true)) },
            {
                it.onAction(SettingsAction.OnElectrumPortChanged("50002"))
                it.onAction(SettingsAction.OnClickApplyElectrumPort)
            },
        )
        for (change in changes) {
            preferences = FakePreferences()
            val vm = buildViewModel()
            val held = CompletableDeferred<Unit>()
            preferences.beforeWrite = { held.await() }
            change(vm)
            runCurrent()
            // The app is closed while the setting is being saved.
            vm.viewModelScope.cancel()
            held.complete(Unit)
            runCurrent()
            advanceTimeBy(RESTART_HOLD_MS)
            runCurrent()
            assertEquals(Unit, withTimeoutOrNull(1) { restarts.asked.first() })
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `a wallet the node did not take changes no year, and the pick stays for the next try`() = runTest(dispatcher) {
        // Refused, then no answer at all.
        for (result in listOf(Result.failure<JSONObject>(Exception("Invalid descriptor")), null)) {
            rpc.loadedDescriptors.clear()
            val vm = loadWithYear(2019, result)
            assertEquals("2024", searchedFrom())
            assertFalse(isRescanOwed())
            assertEquals(2019, vm.uiState.value.loadFromYear)
            assertFalse(vm.uiState.value.isLoading)
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `a wallet the node has already can be loaded again for an older year`() = runTest(dispatcher) {
        val vm = loadWithYear(2019, Result.failure(Exception("Descriptor already cached")))
        assertEquals("2019", searchedFrom())
        assertTrue(isRescanOwed())
        vm.viewModelScope.cancel()
    }

    @Test
    fun `a year the phone could not save is said, and the pick stays`() = runTest(dispatcher) {
        for (full in listOf(PreferenceKeys.WALLET_NEEDS_RESCAN, PreferenceKeys.WALLET_BIRTHDAY_YEAR)) {
            preferences = FakePreferences()
            rpc.loadedDescriptors.clear()
            preferences.setString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, "2024")
            preferences.fullFor = full
            rpc.loadDescriptorResult = Result.success(JSONObject())
            val vm = buildViewModel()
            vm.onAction(SettingsAction.OnLoadYearSelected(2019))
            vm.onAction(SettingsAction.OnDescriptorChanged(ZPUB))
            vm.onAction(SettingsAction.OnClickUpdateDescriptor)
            runCurrent()
            assertEquals(1, rpc.loadedDescriptors.size)
            advanceTimeBy(LOADING_HOLD_MS)
            runCurrent()
            assertEquals("2024", searchedFrom())
            // The note comes first, so it is there only when the year is what failed.
            assertEquals(full == PreferenceKeys.WALLET_BIRTHDAY_YEAR, isRescanOwed())
            assertEquals(2024, vm.uiState.value.walletBirthdayYear)
            assertEquals(2019, vm.uiState.value.loadFromYear)
            assertTrue(vm.uiState.value.snackBarMessage.startsWith("Couldn't save the year"))
            assertFalse(vm.uiState.value.isLoading)
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `with no year picked the fixed one is shown`() = runTest(dispatcher) {
        val vm = buildViewModel()
        runCurrent()
        assertEquals("", searchedFrom())
        assertEquals(2024, vm.uiState.value.walletBirthdayYear)
        vm.viewModelScope.cancel()
    }

    @Test
    fun `an older year set while the wallet loads still stands`() = runTest(dispatcher) {
        preferences.setString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, "2024")
        rpc.loadDescriptorResult = Result.success(JSONObject())
        val answer = CompletableDeferred<Unit>()
        rpc.beforeLoadAnswer = { answer.await() }
        val vm = buildViewModel()
        vm.onAction(SettingsAction.OnLoadYearSelected(2019))
        vm.onAction(SettingsAction.OnDescriptorChanged(ZPUB))
        vm.onAction(SettingsAction.OnClickUpdateDescriptor)
        runCurrent()
        assertEquals(1, rpc.loadedDescriptors.size)
        assertEquals("2024", searchedFrom())
        vm.onAction(SettingsAction.OnBirthdayYearSelected(2012))
        vm.onAction(SettingsAction.OnConfirmBirthdayRestart)
        runCurrent()
        assertEquals("2012", searchedFrom())
        // Only now the node answers the load that was started with 2019.
        answer.complete(Unit)
        runCurrent()
        vm.viewModelScope.cancel()
        assertEquals("2012", searchedFrom())
    }

    @Test
    fun `the year in use or a later one never moves the search`() = runTest(dispatcher) {
        for (year in listOf(2024, 2026)) {
            rpc.loadedDescriptors.clear()
            val vm = loadWithYear(year, Result.success(JSONObject()))
            assertEquals("2024", searchedFrom())
            assertFalse(isRescanOwed())
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `the year is asked on mainnet only, and not on a phone with no node`() {
        assertTrue(SettingsUiState(selectedNetwork = "BITCOIN").isLoadYearAsked)
        assertFalse(SettingsUiState(selectedNetwork = "SIGNET").isLoadYearAsked)
        assertFalse(SettingsUiState(selectedNetwork = "BITCOIN", isNodeOff = true).isLoadYearAsked)
    }

    private class FakePreferences : PreferencesDataSource {
        private val strings = mutableMapOf<PreferenceKeys, String>()
        private val booleans = mutableMapOf<PreferenceKeys, Boolean>()
        var fullFor: PreferenceKeys? = null

        /** Runs before each write, to hold it back. */
        var beforeWrite: suspend () -> Unit = {}
        override suspend fun setString(key: PreferenceKeys, value: String) {
            beforeWrite()
            if (key == fullFor) throw java.io.IOException("no space left")
            strings[key] = value
        }
        override suspend fun getString(key: PreferenceKeys, defaultValue: String): String =
            strings[key] ?: defaultValue
        override suspend fun setBoolean(key: PreferenceKeys, value: Boolean) {
            beforeWrite()
            if (key == fullFor) throw java.io.IOException("no space left")
            booleans[key] = value
        }
        override suspend fun getBoolean(key: PreferenceKeys, defaultValue: Boolean): Boolean =
            booleans[key] ?: defaultValue
    }

    private class FakeDescriptorQrScanner : DescriptorQrScanner {
        override fun ingest(raw: String): DescriptorScanState = DescriptorScanState.Idle
        override fun reset() = Unit
    }

    private companion object {
        const val LOADING_HOLD_MS = 2_001L
        const val RESTART_HOLD_MS = 1_001L
        const val DESCRIPTOR =
            "wpkh([73c5da0a/84h/1h/0h]tpubDC8msFGeGuwnKG9Upg7DM2b4DaRqg3CUZa5g8v2SRQ6K4NSkxUgd7HsL2XVWbVm39yBA4LAxysQAm397zwQSQoQgewGiYZqrA9DsP4zbQ1M/0/*)"
        const val ZPUB =
            "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs"
    }

}
