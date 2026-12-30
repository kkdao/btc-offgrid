package com.github.jvsena42.mandacaru.presentation.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.data.network.NetworkPolicyManager
import com.github.jvsena42.mandacaru.data.offgrid.MempoolCheck
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.floresta.FlorestaDaemon
import com.github.jvsena42.mandacaru.domain.floresta.SyncPhase
import com.github.jvsena42.mandacaru.domain.floresta.SyncSnapshot
import com.github.jvsena42.mandacaru.domain.floresta.UtreexoBridgeAutoConnect
import com.github.jvsena42.mandacaru.domain.floresta.RescanCompletionTracker
import com.github.jvsena42.mandacaru.domain.floresta.RescanOutcome
import com.github.jvsena42.mandacaru.domain.floresta.WalletRescanGate
import com.github.jvsena42.mandacaru.domain.floresta.WalletSearch
import com.github.jvsena42.mandacaru.domain.floresta.isWalletSearchOwed
import com.github.jvsena42.mandacaru.domain.floresta.computeFilterSyncDecimal
import com.github.jvsena42.mandacaru.domain.floresta.computeHeaderSyncProgress
import com.github.jvsena42.mandacaru.domain.floresta.computeRescanProgressDecimal
import com.github.jvsena42.mandacaru.domain.floresta.isLikelyStalled
import com.github.jvsena42.mandacaru.domain.floresta.phase
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.PeerInfoResult
import com.github.jvsena42.mandacaru.domain.offgrid.ExitRunner
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentWatcher
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.Result as BlockchainInfo
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainActivity
import com.github.jvsena42.mandacaru.presentation.utils.RestartRequests
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.android.inject

class FlorestaService : Service() {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val florestaDaemon: FlorestaDaemon by inject()
    private val florestaRpc: FlorestaRpc by inject()
    private val utreexoBridgeAutoConnect: UtreexoBridgeAutoConnect by inject()
    private val preferencesDataSource: PreferencesDataSource by inject()
    private val networkPolicyManager: NetworkPolicyManager by inject()
    private val offgridSettings: OffgridSettings by inject()
    private val exitRunner: ExitRunner by inject()
    private val paymentWatcher: PaymentWatcher by inject()
    private val radioLog: RadioLog by inject()
    private val exitSends: ExitSends by inject()
    private val mempoolCheck: MempoolCheck by inject()
    private val isStopping = AtomicBoolean(false)
    private val exitProcessOnDestroy = AtomicBoolean(false)
    private var notificationPollingJob: Job? = null
    private var wifiStateJob: Job? = null
    private var exitJob: Job? = null
    @Volatile private var waitingForWifi = false
    private var startupSeedDone = false
    private val walletRescanGate = WalletRescanGate()
    private val rescanCompletion = RescanCompletionTracker()
    private val rescanInFlight = AtomicBoolean(false)
    private val walletSearch: WalletSearch by inject()
    private val restarts: RestartRequests by inject()
    /** The year the node that was last asked to search was started with. */
    @Volatile private var searchedFrom: Int? = null

    companion object {
        private const val TAG = "FlorestaService"
        private const val FEE_RATES_REFRESH_MS = 5 * 60 * 1000L
        private const val FEE_RATES_RETRY_MS = 30 * 1000L
        private const val FLORESTA_NOTIFICATION_ID = 1000
        private const val CHANNEL_ID = "floresta_service_channel"
        private const val CHANNEL_NAME = "btc-offgrid service"

        const val ACTION_STOP_SERVICE = "com.github.jvsena42.mandacaru.ACTION_STOP_SERVICE"
        private const val EXIT_GRACE_MS = 500L
        private const val EXIT_STOP_WAIT_MS = 2_000L
        const val ACTION_EXIT_APP = "com.github.jvsena42.mandacaru.ACTION_EXIT_APP"
        private const val STOP_TIMEOUT_MS = 10_000L
        private const val NOTIFICATION_POLL_INTERVAL_MS = 10_000L
        private const val COLOR_PRIMARY = "#FF815600"
        private const val COLOR_SYNCED = "#006D37"
        private const val FULL_SYNC_THRESHOLD = 1.0f
        private const val PERCENTAGE_MULTIPLIER = 100
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startInForeground(createNotification())
        ExitSentNotifier.createChannel(this)
        // Subscribed here and now, before onStartCommand can start the exit: sends are not replayed.
        ioScope.launch(start = CoroutineStart.UNDISPATCHED) {
            exitSends.new.collect { ExitSentNotifier.notify(this@FlorestaService, it) }
        }
    }

    /**
     * The manifest names two service types. Android 14 and newer refuse the connected device
     * type until a Bluetooth permission is granted, and refusing would stop the node from
     * starting at all, so that type is asked for only once the permission is there.
     */
    private fun startInForeground(notification: Notification) {
        val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        val withRadio = dataSync or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val started = runCatching {
            startForeground(FLORESTA_NOTIFICATION_ID, notification, if (hasBluetoothPermission()) withRadio else dataSync)
        }
        if (started.isFailure) {
            Log.w(TAG, "Foreground start with the radio type failed", started.exceptionOrNull())
            startForeground(FLORESTA_NOTIFICATION_ID, notification, dataSync)
        }
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * While "This phone is an exit" is on, transactions that arrive by radio are checked and
     * handed to the node, and the answer goes back by radio.
     */
    private fun observeExitMode() {
        // One listener for the life of the service: a second start command must not restart
        // it, or a message in hand is dropped and two listeners could use the relay at once.
        // None is started once the service is stopping: the node is about to go away.
        if (isStopping.get() || exitJob?.isActive == true) return
        exitJob = ioScope.launch {
            offgridSettings.exitMode.collectLatest { isExit ->
                if (!isExit) return@collectLatest
                radioLog.add("Exit: on, waiting for transactions")
                // The Bluetooth permission is usually granted after the service started.
                startInForeground(createNotification())
                try {
                    coroutineScope {
                        val fees = launch { refreshFeeRates() }
                        val watching = launch { watchForReceivers() }
                        try {
                            exitRunner.run()
                        } finally {
                            fees.cancel()
                            watching.cancel()
                        }
                    }
                } finally {
                    radioLog.add("Exit: off")
                }
            }
        }
    }

    /** Looks up the addresses receivers asked about, while it is an exit. Nothing here may stop the exit it runs beside. */
    private suspend fun watchForReceivers() {
        while (true) {
            runSuspendCatching { paymentWatcher.run() }
            delay(FEE_RATES_RETRY_MS)
        }
    }

    /**
     * Keeps the exit's fee rates fresh for the network its node runs, while it is an exit. Until
     * it has some (the node still starting, the server or Tor not reachable yet) it tries again
     * soon, so a sender checking the exit right after it starts gets rates.
     */
    private suspend fun refreshFeeRates() {
        while (true) {
            // Fee rates are optional: nothing here may stop the exit it runs beside.
            runSuspendCatching {
                val network = florestaDaemon.runningNode()?.let { OffgridNetwork.fromName(it.network) }
                mempoolCheck.refreshRates(network)
            }
            delay(if (mempoolCheck.lastRates == null) FEE_RATES_RETRY_MS else FEE_RATES_REFRESH_MS)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows when btc-offgrid is running"
            setShowBadge(false)
        }

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        // Intent to open the app when notification is clicked
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Intent to stop the service and exit app
        val stopIntent = Intent(this, FlorestaService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("btc-offgrid")
            .setContentText("Starting node...")
            .setSubText("Initializing")
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setAutoCancel(false)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setColor(COLOR_PRIMARY.toColorInt())
            .setColorized(true)
            .setContentIntent(openAppPendingIntent)
            .addAction(
                R.drawable.ic_x,
                "Stop",
                stopPendingIntent
            )
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand: action=${intent?.action}")

        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                Log.d(TAG, "Stop service action received")
                stopServiceAndExitApp()
                return START_NOT_STICKY
            }
            else -> {
                runCatching {
                    ioScope.launch {
                        Log.d(TAG, "Starting Floresta daemon")
                        florestaDaemon.start()
                    }
                    startNotificationPolling()
                    observeWifiState()
                    observeExitMode()
                }.onFailure { e ->
                    Log.e(TAG, "onStartCommand error: ", e)
                }
            }
        }

        return START_STICKY
    }

    private fun observeWifiState() {
        wifiStateJob?.cancel()
        wifiStateJob = ioScope.launch {
            networkPolicyManager.isWaitingForWifi.collect { waiting ->
                waitingForWifi = waiting
                if (waiting) {
                    val notificationManager =
                        getSystemService(NotificationManager::class.java)
                    notificationManager?.notify(
                        FLORESTA_NOTIFICATION_ID,
                        createWaitingForWifiNotification()
                    )
                }
            }
        }
    }

    private fun startNotificationPolling() {
        notificationPollingJob?.cancel()
        notificationPollingJob = ioScope.launch {
            while (true) {
                delay(NOTIFICATION_POLL_INTERVAL_MS)
                runSuspendCatching {
                    florestaRpc.getBlockchainInfo().collect { result ->
                        result.onSuccess { data -> onBlockchainInfo(data.result) }
                    }
                }.onFailure { e ->
                    Log.d(TAG, "Notification poll failed: ${e.message}")
                }
            }
        }
    }

    private suspend fun onBlockchainInfo(info: BlockchainInfo) {
        val peers = florestaRpc.getPeerInfo().firstOrNull()?.getOrNull()?.result.orEmpty()
        val stalled = isLikelyStalled(
            progress = info.progress,
            ibd = info.ibd,
            ourHeight = info.height,
            peers = peers,
        )
        val filterSyncDecimal = computeFilterSyncDecimal(
            filters = info.filters,
            height = info.height,
        )
        val snapshot = SyncSnapshot(
            ibd = info.ibd,
            progress = info.progress,
            filterSyncDecimal = filterSyncDecimal,
            stalled = stalled,
            rescanInProgress = info.rescanInProgress,
            rescanPending = preferencesDataSource.isWalletSearchOwed(),
        )

        updateSyncNotification(
            snapshot = snapshot,
            height = info.height,
            peers = peers,
            rescanProgressDecimal = computeRescanProgressDecimal(
                processed = info.rescanBlocksProcessed,
                total = info.rescanBlocksTotal,
            ),
        )

        if (!startupSeedDone) {
            startupSeedDone = true
            ioScope.launch { utreexoBridgeAutoConnect.seedOnStartup() }
        } else {
            ioScope.launch { utreexoBridgeAutoConnect.ensureUtreexoPeers() }
        }

        settleTriggeredRescan(info)
        maybeTriggerWalletRescan(
            snapshot = snapshot,
            // Compact filters must be downloaded all the way to the tip before
            // a rescan can find every relevant block. A null decimal means
            // cfilters are disabled or started from genesis — nothing to wait on.
            filtersComplete = filterSyncDecimal == null ||
                    filterSyncDecimal >= FULL_SYNC_THRESHOLD,
        )
    }

    /**
     * `loaddescriptor` rescans on its own, up to the tip, but changing the
     * wallet birthday does not: the node only applies it to later rescans.
     * Trigger one rescan once the chain is fully validated AND filter headers
     * have reached the tip (with a grace window), then clear the
     * [PreferenceKeys.WALLET_NEEDS_RESCAN] flag so it only fires once. A rescan
     * downloads every filter in its range, so it must not fire needlessly.
     *
     * Skips while a rescan is already running so we never stack duplicates.
     * The UI reports "not synced" for as long as the flag is set. A rescan that is
     * refused is asked for again ever later, unless the node has no wallet to search for.
     *
     * Only by a node started with the year the search was asked from: after a new year is
     * saved this node still searches from the one before, until the app has restarted.
     */
    private fun maybeTriggerWalletRescan(snapshot: SyncSnapshot, filtersComplete: Boolean) {
        val chainFullySynced = !snapshot.ibd &&
                snapshot.progress >= FULL_SYNC_THRESHOLD &&
                !snapshot.stalled
        // Called unconditionally so the gate keeps tracking how long we have
        // been at the tip, even while no rescan is owed.
        val shouldTrigger = walletRescanGate.shouldTrigger(
            chainFullySynced = chainFullySynced,
            filtersComplete = filtersComplete,
            rescanInProgress = snapshot.rescanInProgress,
        )
        if (!shouldTrigger || !snapshot.rescanPending) return
        if (!rescanInFlight.compareAndSet(false, true)) return

        ioScope.launch {
            val from = florestaDaemon.runningNode()?.walletYear
            try {
                if (!walletSearch.isFor(from)) return@launch
                Log.i(TAG, "Triggering rescanblockchain after wallet-birthday change")
                val result = florestaRpc.rescan().firstOrNull()
                if (result?.isSuccess == true) {
                    searchedFrom = from
                    walletRescanGate.onTriggered()
                    rescanCompletion.onTriggered()
                    Log.i(TAG, "Wallet rescan triggered; flag stays set until it completes")
                } else {
                    Log.w(TAG, "rescan failed: ${result?.exceptionOrNull()?.message}")
                    walletRescanGate.onFailed()
                    walletSearch.refused(from, result?.exceptionOrNull())
                }
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w(TAG, "Wallet rescan trigger failed: ${e.message}")
                walletRescanGate.onFailed()
            } finally {
                rescanInFlight.set(false)
            }
        }
    }

    /**
     * Clears [PreferenceKeys.WALLET_NEEDS_RESCAN] only once the rescan we triggered
     * is reported over without an error, and only when none was asked for since from
     * another year. One lost to a node restart is triggered again by the gate; one
     * that failed too, ever later.
     */
    private suspend fun settleTriggeredRescan(info: BlockchainInfo) {
        when (val outcome = rescanCompletion.onPoll(info.rescanInProgress, info.rescanError)) {
            null -> Unit
            RescanOutcome.Completed -> {
                // Throws when it can't be saved, which ends this poll before it starts another rescan.
                rescanCompletion.noteCompleted { walletSearch.ended(searchedFrom) }
                walletRescanGate.onCompleted()
                Log.i(TAG, "Wallet rescan completed")
            }
            is RescanOutcome.Failed -> {
                Log.w(TAG, "Wallet rescan failed on the node: ${outcome.reason}")
                walletRescanGate.onScanFailed()
            }
        }
    }

    private fun updateSyncNotification(
        snapshot: SyncSnapshot,
        height: Int,
        peers: List<PeerInfoResult>,
        rescanProgressDecimal: Float?,
    ) {
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return

        if (waitingForWifi) {
            notificationManager.notify(
                FLORESTA_NOTIFICATION_ID,
                createWaitingForWifiNotification()
            )
            return
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FlorestaService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val phase = snapshot.phase()
        val content = syncNotificationContent(
            phase = phase,
            snapshot = snapshot,
            headerSyncDecimal = if (phase == SyncPhase.HEADERS) {
                computeHeaderSyncProgress(height, peers)
            } else {
                null
            },
            rescanProgressDecimal = rescanProgressDecimal,
            height = height,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("btc-offgrid")
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setAutoCancel(false)
            .setOngoing(true)
            .setContentIntent(openAppPendingIntent)
            .addAction(R.drawable.ic_x, "Stop", stopPendingIntent)
            .applySyncState(content)

        notificationManager.notify(FLORESTA_NOTIFICATION_ID, builder.build())
    }

    private fun NotificationCompat.Builder.applySyncState(
        content: SyncNotificationContent,
    ): NotificationCompat.Builder {
        setContentText(content.contentText)
            .setSubText(content.subText)
            .setColor(if (content.synced) COLOR_SYNCED.toColorInt() else COLOR_PRIMARY.toColorInt())
            .setColorized(true)
        when {
            content.indeterminate -> setProgress(0, 0, true)
            content.progressPercent != null ->
                setProgress(PERCENTAGE_MULTIPLIER, content.progressPercent, false)
        }
        return this
    }

    private fun stopServiceAndExitApp() {
        if (!isStopping.compareAndSet(false, true)) {
            Log.d(TAG, "stopServiceAndExitApp: already stopping, ignoring")
            return
        }
        Log.d(TAG, "stopServiceAndExitApp called")
        restarts.stopping()
        // Android would start it again, and with it the app the user just ended.
        PaymentWatchService.stop(this)
        notificationPollingJob?.cancel()
        wifiStateJob?.cancel()
        exitJob?.cancel()

        // Update notification to show shutdown in progress
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.notify(FLORESTA_NOTIFICATION_ID, createStoppingNotification())

        ioScope.launch {
            // No timeout: the process ends right after, so giving up on the stop (for
            // example while a start is still loading the chain) would kill the node mid-write.
            // The exit is done with the node before the node goes away.
            withTimeoutOrNull(EXIT_STOP_WAIT_MS) { exitJob?.join() }
            Log.d(TAG, "Stopping Floresta daemon before exit")
            restarts.stopNodeOnceSaved {
                runSuspendCatching { florestaDaemon.stopForExit() }
                    .onFailure { e -> Log.e(TAG, "Error stopping Floresta daemon", e) }
            }

            // Send broadcast to close activities
            sendBroadcast(Intent(ACTION_EXIT_APP).setPackage(packageName))

            // Stop foreground service and remove notification; onDestroy ends the process.
            exitProcessOnDestroy.set(true)
            // Once more: the app may have been opened while the node stopped, which starts it again.
            PaymentWatchService.stop(this@FlorestaService)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun stopDaemonWithTimeout() {
        Log.d(TAG, "Stopping Floresta daemon")
        runSuspendCatching {
            withTimeoutOrNull(STOP_TIMEOUT_MS) {
                florestaDaemon.stop()
            }
        }.onSuccess { result ->
            if (result == null) {
                Log.w(TAG, "Floresta daemon stop timed out after ${STOP_TIMEOUT_MS}ms")
            } else {
                Log.d(TAG, "Floresta daemon stopped successfully")
            }
        }.onFailure { e ->
            Log.e(TAG, "Error stopping daemon: ", e)
        }
    }

    private fun createWaitingForWifiNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, FlorestaService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("btc-offgrid")
            .setContentText(getString(R.string.waiting_for_wifi))
            .setSubText(getString(R.string.waiting_for_wifi_subtitle))
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setAutoCancel(false)
            .setOngoing(true)
            .setColor(COLOR_PRIMARY.toColorInt())
            .setColorized(true)
            .setContentIntent(openAppPendingIntent)
            .addAction(R.drawable.ic_x, "Stop", stopPendingIntent)
            .build()
    }

    private fun createStoppingNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("btc-offgrid")
            .setContentText("Stopping node...")
            .setSubText("Shutting down")
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setAutoCancel(false)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setColor(COLOR_PRIMARY.toColorInt())
            .setColorized(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "onDestroy called")
        notificationPollingJob?.cancel()
        wifiStateJob?.cancel()
        exitJob?.cancel()
        if (isStopping.compareAndSet(false, true)) {
            // Only stop daemon here if stopServiceAndExitApp wasn't called
            runBlocking(Dispatchers.IO) {
                // The exit is done with the node before the node goes away.
                withTimeoutOrNull(EXIT_STOP_WAIT_MS) { exitJob?.join() }
                stopDaemonWithTimeout()
            }
        }
        ioScope.cancel()
        if (exitProcessOnDestroy.get()) {
            // The node's runtime, listeners and global logger live as long as the process and
            // can't be torn down from Kotlin, so a relaunch into this process could not start a
            // second node. "Stop" therefore ends the process once the activities have closed.
            // Posted on the main looper: ioScope is cancelled above.
            Handler(Looper.getMainLooper()).postDelayed(
                { Process.killProcess(Process.myPid()) },
                EXIT_GRACE_MS,
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
