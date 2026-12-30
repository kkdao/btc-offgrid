package com.github.jvsena42.mandacaru

import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ConfirmAsker
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ExitChecker
import android.app.Application
import android.content.Context
import android.os.SystemClock
import com.github.jvsena42.mandacaru.domain.floresta.WalletSearch
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.radioHolds
import com.github.jvsena42.mandacaru.presentation.utils.AwaitedPreferences
import com.github.jvsena42.mandacaru.presentation.utils.RestartRequests
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.AppUpdateRepository
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.data.GeoIpDatabaseRepository
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import com.github.jvsena42.mandacaru.data.PreferencesDataSourceImpl
import com.github.jvsena42.mandacaru.data.WalletDescriptorRepository
import com.github.jvsena42.mandacaru.data.floresta.FlorestaDaemonImpl
import com.github.jvsena42.mandacaru.data.floresta.FlorestaRpcImpl
import com.github.jvsena42.mandacaru.data.geoip.GeoIpDatabase
import com.github.jvsena42.mandacaru.data.geoip.GeoIpDatabaseRepositoryImpl
import com.github.jvsena42.mandacaru.data.geoip.MmdbPeerCountryLookup
import com.github.jvsena42.mandacaru.data.network.NetworkPolicy
import com.github.jvsena42.mandacaru.data.network.NetworkPolicyManager
import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.ExitKeys
import com.github.jvsena42.mandacaru.data.offgrid.RadioNames
import com.github.jvsena42.mandacaru.data.offgrid.MempoolCheck
import com.github.jvsena42.mandacaru.data.offgrid.MeshtasticRadioLink
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch
import com.github.jvsena42.mandacaru.data.offgrid.PhoneSecretBox
import com.github.jvsena42.mandacaru.data.offgrid.RadioChoice
import com.github.jvsena42.mandacaru.data.offgrid.install.AndroidUsb
import com.github.jvsena42.mandacaru.data.offgrid.install.BegunInstall
import com.github.jvsena42.mandacaru.data.offgrid.install.BluetoothInstall
import com.github.jvsena42.mandacaru.data.offgrid.install.CableInstall
import com.github.jvsena42.mandacaru.data.offgrid.install.NordicInstall
import com.github.jvsena42.mandacaru.data.offgrid.install.RadioImage
import com.github.jvsena42.mandacaru.data.offgrid.install.RadioInstaller
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumRadioLink
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumState
import com.github.jvsena42.mandacaru.data.offgrid.RnsLibrary
import com.github.jvsena42.mandacaru.data.tor.Socks5TorProxyProbe
import com.github.jvsena42.mandacaru.data.tor.TorProxyProbe
import com.github.jvsena42.mandacaru.data.update.AppUpdateRepositoryImpl
import com.github.jvsena42.mandacaru.data.wallet.OfflineWalletStore
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SavedWallets
import com.github.jvsena42.mandacaru.data.wallet.ScannedSends
import com.github.jvsena42.mandacaru.data.wallet.WalletDescriptorRepositoryImpl
import com.github.jvsena42.mandacaru.domain.floresta.FlorestaDaemon
import com.github.jvsena42.mandacaru.domain.geoip.PeerCountryLookup
import com.github.jvsena42.mandacaru.domain.floresta.UtreexoBridgeAutoConnect
import com.github.jvsena42.mandacaru.domain.floresta.UtreexoSnapshotService
import com.github.jvsena42.mandacaru.domain.offgrid.ExitRelay
import com.github.jvsena42.mandacaru.domain.offgrid.ExitRunner
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentWatcher
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentWatches
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.StampGate
import com.github.jvsena42.mandacaru.domain.offgrid.keepTryingLastRadio
import com.github.jvsena42.mandacaru.domain.offgrid.reconnectLastRadio
import com.github.jvsena42.mandacaru.domain.scan.BdkTransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.DefaultDescriptorQrScanner
import com.github.jvsena42.mandacaru.domain.scan.DefaultQrTransactionScanner
import com.github.jvsena42.mandacaru.domain.scan.DescriptorQrScanner
import com.github.jvsena42.mandacaru.domain.scan.QrTransactionScanner
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.domain.settings.getSelectedNetwork
import com.github.jvsena42.mandacaru.presentation.service.PaymentNotifier
import com.github.jvsena42.mandacaru.presentation.ui.screens.blockchain.BlockchainViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.logs.DeveloperLogsViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.node.NodeViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.RadioViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.SendViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.TransactionViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.settings.SettingsViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.settings.tor.TorSettingsViewModel
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.android.ext.android.inject
import org.koin.core.context.startKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.bind
import org.koin.dsl.module
import java.io.File

private const val GEOIP_DATABASE_FILE = "dbip-country.mmdb"
private const val OFFLINE_WALLETS_DIR = "offline-wallets"
private const val PENDING_SEND_FILE = "pending-send.json"
private const val MILLIS_PER_SECOND = 1000L
private const val WATCH_RETRY_MS = 60_000L
private const val RADIO_CHOICE_FILE = "radio-choice"
private const val RADIO_CHOICE = "kind"
private const val BEGUN_INSTALL = "begun_install"

val Context.florestaDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "floresta",
    produceMigrations = { context ->
        listOf(SharedPreferencesMigration(context, "floresta"))
    }
)

class MandacaruApplication : Application() {
    private val networkPolicyManager: NetworkPolicyManager by inject()
    private val radioLink: RadioLink by inject()
    private val radioChoice: RadioChoice by inject()
    private val offgridSettings: OffgridSettings by inject()
    private val paymentWatch: PaymentWatch by inject()

    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidLogger()
            androidContext(this@MandacaruApplication)
            modules(
                presentationModule,
                dataModule
            )
        }
        // Bind the process network before the service starts the daemon, so the
        // very first peer socket already respects the WiFi-only policy.
        networkPolicyManager.apply()
        // Also runs when Android restarts the app for the node service alone, as it can for an exit.
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            runSuspendCatching {
                when (radioChoice.inUse) {
                    RadioKind.MESHTASTIC -> reconnectLastRadio(radioLink, offgridSettings.radioAddress())
                    RadioKind.RETICULUM -> keepTryingLastRadio(radioLink) { offgridSettings.radioAddress() }
                }
            }
        }
        waitForPayments()
    }

    /** Runs for as long as the app does, also when an alarm or the service alone started it. */
    private fun waitForPayments() {
        PaymentNotifier.createChannel(this)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { for (payment in paymentWatch.received) runCatching { PaymentNotifier.notify(this@MandacaruApplication, payment) } }
        scope.launch {
            while (true) {
                runSuspendCatching { paymentWatch.run() }
                delay(WATCH_RETRY_MS)
            }
        }
    }
}

val presentationModule = module {
    viewModel {
        NodeViewModel(
            florestaRpc = get(),
            snapshotService = get(),
            florestaDaemon = get(),
            preferencesDataSource = get(),
            networkPolicyManager = get(),
            peerCountryLookup = get(),
            torProxyProbe = get(),
            exitMode = get<OffgridSettings>().exitMode,
            exitSends = get<ExitSends>().list,
            restarts = get(),
        )
    }
    viewModel {
        SettingsViewModel(
            florestaRpc = get(),
            preferencesDataSource = get(),
            appUpdateRepository = get(),
            geoIpDatabaseRepository = get(),
            descriptorScanner = get(),
            walletDescriptorRepository = get(),
            context = androidContext(),
            logFile = get<FlorestaDaemon>()::logFile,
            exitMode = get<OffgridSettings>().exitMode,
            isSenderOnly = get<OffgridSettings>()::isSenderOnly,
            canReachOnion = get<FlorestaDaemon>().let { daemon -> { daemon.runningTorRoute() != null } },
            walletSearch = get(),
            restarts = get(),
        )
    }
    viewModel {
        MainViewModel(
            appUpdateRepository = get(),
            geoIpDatabaseRepository = get(),
            walletDescriptorRepository = get(),
            exitMode = get<OffgridSettings>().exitMode,
            keptWallet = keptWalletFlow(get()),
        )
    }
    viewModel { TorSettingsViewModel(preferencesDataSource = get(), torProxyProbe = get(), restarts = get()) }
    viewModel { DeveloperLogsViewModel(context = androidContext(), logFile = get<FlorestaDaemon>()::logFile) }
    viewModel {
        val daemon = get<FlorestaDaemon>()
        TransactionViewModel(
            florestaRpc = get(),
            qrScanner = get(),
            transactionDecoder = get(),
            radioLink = get(),
            offgridSettings = get(),
            radioLog = get(),
            pending = get(),
            onBuiltSent = { wallet, signedRawHex ->
                get<OfflineWalletStore>()
                    .applySent(wallet, signedRawHex, System.currentTimeMillis() / MILLIS_PER_SECOND)
                    .map { }
            },
            onScannedSent = { signedRawHex ->
                ScannedSends(get(), SavedWallets(get())).record(signedRawHex, System.currentTimeMillis() / MILLIS_PER_SECOND)
            },
            hasBadSignature = { signedRawHex -> ScannedSends(get(), SavedWallets(get())).hasBadSignature(signedRawHex) },
            runningNode = daemon::runningNode,
        )
    }
    viewModel {
        val preferences = get<PreferencesDataSource>()
        val offgrid = get<OffgridSettings>()
        SendViewModel(
            descriptors = get<WalletDescriptorRepository>().status,
            preferences = preferences,
            runningNode = get<FlorestaDaemon>()::runningNode,
            isSenderOnly = offgrid::isSenderOnly,
            store = get(),
            pending = get(),
            waitingForWifi = get<NetworkPolicy>().isWaitingForWifi,
            // Only the picked exit's rates, and only for the network this phone is set to now.
            exitRates = kotlinx.coroutines.flow.combine(get<ExitFeeRates>().last, offgrid.exitId) { heard, exit ->
                heard?.takeIf { it.exitId == exit }
            }.map { heard -> heard?.takeIf { it.network == runCatching { offgrid.network() }.getOrNull() } },
            exitChecker = get(),
            confirmAsker = ConfirmAsker(link = get(), settings = offgrid, log = get()),
            exitId = offgrid.exitId,
            canAskExit = kotlinx.coroutines.flow.combine(get<RadioLink>().state, offgrid.exitId) { state, exit ->
                state == RadioState.Connected && exit != null
            },
            isExit = offgrid.exitMode,
            paymentWatch = get(),
            isRadioConnected = get<RadioLink>().state.map { it == RadioState.Connected },
            // The kept keys are read here too: nothing else may have read them yet.
            radioHolds = radioHolds(
                link = get(),
                knownKeys = get<ExitKeys>().let { keys -> keys.known.onStart { runSuspendCatching { keys.load() } } },
                exitId = offgrid.exitId,
            ),
        )
    }
    viewModel { BlockchainViewModel(florestaRpc = get()) }
    viewModel {
        RadioViewModel(
            link = get(),
            settings = get(),
            log = get(),
            sends = get(),
            server = get(),
            checker = get(),
            exitKeys = get(),
            names = get(),
            choice = get(),
            installer = get(),
        )
    }
}

val dataModule = module {
    single<FlorestaDaemon> {
        FlorestaDaemonImpl(
            datadir = androidContext().filesDir.toString(),
            preferencesDataSource = get()
        )
    }
    single<FlorestaRpc> {
        val daemon: FlorestaDaemon = get()
        FlorestaRpcImpl(
            gson = Gson(),
            preferencesDataSource = get(),
            rpcCookieFile = daemon::rpcCookieFile,
        )
    }
    single<AppUpdateRepository> {
        AppUpdateRepositoryImpl(gson = Gson(), preferencesDataSource = get())
    }
    single<WalletDescriptorRepository> { WalletDescriptorRepositoryImpl(florestaRpc = get()) }
    single { GeoIpDatabase(databaseFile = File(androidContext().filesDir, GEOIP_DATABASE_FILE)) }
    single<PeerCountryLookup> {
        MmdbPeerCountryLookup(database = get(), preferencesDataSource = get())
    }
    single<GeoIpDatabaseRepository> {
        GeoIpDatabaseRepositoryImpl(
            database = get(),
            preferencesDataSource = get(),
            networkPolicy = get(),
            cacheDir = androidContext().cacheDir,
        )
    }
    single<PreferencesDataSource> {
        AwaitedPreferences(
            store = PreferencesDataSourceImpl(dataStore = androidContext().florestaDataStore),
            restarts = get(),
        )
    }
    single {
        NetworkPolicyManager(
            context = androidContext(),
            preferencesDataSource = get()
        )
    } bind NetworkPolicy::class
    single { UtreexoBridgeAutoConnect(florestaRpc = get(), preferencesDataSource = get()) }
    single { UtreexoSnapshotService(daemon = get()) }
    single<TorProxyProbe> { Socks5TorProxyProbe() }
    factory<QrTransactionScanner> { DefaultQrTransactionScanner() }
    factory<DescriptorQrScanner> { DefaultDescriptorQrScanner() }
    single<TransactionDecoder> { BdkTransactionDecoder() }
    single { RadioLog() }
    single { ExitSends() }
    single { OfflineWalletStore(dir = File(androidContext().filesDir, OFFLINE_WALLETS_DIR), tried = get<PendingSend>().tried) }
    single { PendingSend(File(File(androidContext().filesDir, OFFLINE_WALLETS_DIR), PENDING_SEND_FILE)) }
    single {
        val stored = androidContext().getSharedPreferences(RADIO_CHOICE_FILE, Context.MODE_PRIVATE)
        RadioChoice(
            read = { stored.getString(RADIO_CHOICE, null) },
            write = { stored.edit().putString(RADIO_CHOICE, it).commit() },
        )
    }
    single { OffgridSettings(preferences = get(), kind = get<RadioChoice>().inUse, saveQueued = get<RestartRequests>()::saveQueued) }
    single { ExitKeys(preferences = get()) }
    single { WalletSearch(preferences = get()) }
    single { RestartRequests() }
    single { RadioNames(preferences = get()) }
    single<RadioLink> {
        when (get<RadioChoice>().inUse) {
            RadioKind.MESHTASTIC ->
                MeshtasticRadioLink(log = get(), checkKey = get<ExitKeys>()::check, isOtherKey = get<ExitKeys>()::isOther)
            RadioKind.RETICULUM -> ReticulumRadioLink(
                log = get(),
                kept = ReticulumState(preferences = get(), box = PhoneSecretBox()),
                library = RnsLibrary(),
                isExit = get<OffgridSettings>().exitMode,
                pickedExit = get<OffgridSettings>().exitId,
            )
        }
    }
    single {
        val stored = androidContext().getSharedPreferences(RADIO_CHOICE_FILE, Context.MODE_PRIVATE)
        val assets = androidContext().assets
        val link: RadioLink = get()
        val settings: OffgridSettings = get()
        RadioInstaller(
            // A link of its own: the app's is for the kind of radio in use, and the one to change runs Meshtastic.
            bluetooth = BluetoothInstall(link = MeshtasticRadioLink(log = get()), library = NordicInstall(androidContext())),
            cable = CableInstall(AndroidUsb(androidContext())),
            begun = BegunInstall(
                read = { stored.getString(BEGUN_INSTALL, null) },
                write = { stored.edit().putString(BEGUN_INSTALL, it).commit() },
            ),
            log = get(),
            image = {
                RadioImage(
                    firmware = assets.open(RadioImage.FIRMWARE_FILE).use { it.readBytes() },
                    init = assets.open(RadioImage.INIT_FILE).use { it.readBytes() },
                )
            },
            letGoOfRadio = {
                settings.setRadioAddress(null)
                link.disconnect()
            },
            installBegins = get<RestartRequests>()::installBegins,
        )
    }
    single { MempoolCheck(preferences = get(), nowMs = SystemClock::elapsedRealtime) }
    single { ExitFeeRates() }
    single { PaymentWatches(nowMs = SystemClock::elapsedRealtime) }
    single {
        PaymentWatcher(link = get(), web = get<MempoolCheck>(), watches = get(), log = get(), nowMs = SystemClock::elapsedRealtime)
    }
    single {
        val settings: OffgridSettings = get()
        PaymentWatch(link = get(), exitId = settings.exitId, network = settings::network, preferences = get(), log = get())
    }
    single { ExitChecker(link = get(), settings = get(), log = get(), exitRates = get()) }
    single {
        val daemon: FlorestaDaemon = get()
        val server: MempoolCheck = get()
        val link: RadioLink = get()
        ExitRunner(
            link = link,
            relay = ExitRelay(
                decoder = get(),
                rpc = get(),
                runningNode = daemon::runningNode,
                web = server,
                feeRates = { server.lastRates },
                stamps = StampGate(ownId = { link.ownRadio.value?.id }, log = get()),
                watches = get(),
                nowMs = SystemClock::elapsedRealtime,
            ),
            log = get(),
            sends = get(),
        )
    }
}

// Whether this phone keeps a wallet for the network picked in Settings, read again each time the
// kept list changes.
private fun keptWalletFlow(preferences: PreferencesDataSource): kotlinx.coroutines.flow.Flow<Boolean> {
    val wallets = com.github.jvsena42.mandacaru.data.wallet.SavedWallets(preferences)
    return wallets.version.map {
        val network = com.github.jvsena42.mandacaru.data.wallet.bdkNetworkNamed(
            runCatching { preferences.getString(com.github.jvsena42.mandacaru.data.PreferenceKeys.CURRENT_NETWORK, "BITCOIN") }
                .getOrDefault(""),
        )
        network?.let { wallets.list(it) }.orEmpty().isNotEmpty()
    }
}
