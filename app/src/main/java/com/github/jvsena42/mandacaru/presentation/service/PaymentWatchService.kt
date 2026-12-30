package com.github.jvsena42.mandacaru.presentation.service

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.reconnectLastRadio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.android.inject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Keeps the app and its radio on while this phone waits for a payment: [PaymentWatch] itself runs
 * with the app. A phone that only sends and receives by radio runs no other service. Ends by
 * itself once there is nothing to wait for.
 */
class PaymentWatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val watch: PaymentWatch by inject()
    private var ending: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val isShown = runCatching { showNotification() }.onFailure { Log.e(TAG, "Not allowed to wait in the background", it) }.isSuccess
        if (!isShown) {
            stopSelf()
            return START_NOT_STICKY
        }
        PaymentWatchAlarm.set(this)
        if (ending == null) ending = scope.launch { endOnceDone() }
        return START_STICKY
    }

    private suspend fun endOnceDone() {
        // What can't be read now is not "nothing to wait for".
        while (!watch.load()) delay(READ_AGAIN_MS)
        watch.state.first { !it.isBusy }
        PaymentWatchAlarm.cancel(this)
        stopSelf()
    }

    private fun showNotification() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.watch_service_channel), NotificationManager.IMPORTANCE_LOW)
            .apply { description = getString(R.string.watch_service_channel_description) }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.watch_service_title))
            .setContentText(getString(R.string.watch_service_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setContentIntent(PaymentNotifier.openWallet(this))
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "PaymentWatchService"
        private const val CHANNEL_ID = "payment_watch_channel"
        private const val NOTIFICATION_ID = 3001
        private const val READ_AGAIN_MS = 60_000L

        /** Starts it when Android lets it: this kind needs the Bluetooth permission. */
        fun start(context: Context) {
            val isAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (!isAllowed) return
            runCatching { ContextCompat.startForegroundService(context, Intent(context, PaymentWatchService::class.java)) }
                .onFailure { Log.w(TAG, "Android did not start it", it) }
        }

        fun stop(context: Context) {
            PaymentWatchAlarm.cancel(context)
            context.stopService(Intent(context, PaymentWatchService::class.java))
        }
    }
}

/**
 * The app's own timers stop while the phone sleeps. This alarm goes off then too, and has the exit
 * asked again. It also starts the app when Android ended it.
 */
open class PaymentWatchAlarm : BroadcastReceiver(), KoinComponent {
    private val watch: PaymentWatch by inject()
    private val link: RadioLink by inject()
    private val settings: OffgridSettings by inject()

    override fun onReceive(context: Context, intent: Intent) {
        // The phone stays awake until this is finished.
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                watch.tidy()
                if (!watch.load() || watch.state.value.isBusy) {
                    set(context)
                    PaymentWatchService.start(context)
                    // With the radio off this takes long, and Android ends an app that takes a minute here.
                    withTimeoutOrNull(CONNECT_MS) { runSuspendCatching { reconnectLastRadio(link, settings.radioAddress()) } }
                    watch.wake()
                    delay(AWAKE_MS)
                } else {
                    // Nothing left, as after a week switched off: the phone's start no longer starts the app.
                    cancel(context)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val EVERY_MS = 30 * 60 * 1000L

        private const val CONNECT_MS = 20_000L

        /** Long enough to ask and hear the answer. */
        private const val AWAKE_MS = 25_000L

        private fun intent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, PaymentWatchAlarm::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        private fun setBoot(context: Context, state: Int) = context.packageManager.setComponentEnabledSetting(
            ComponentName(context, PaymentWatchBoot::class.java),
            state,
            PackageManager.DONT_KILL_APP,
        )

        fun set(context: Context) {
            setBoot(context, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
            context.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + EVERY_MS,
                intent(context),
            )
        }

        fun cancel(context: Context) {
            setBoot(context, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            context.getSystemService(AlarmManager::class.java)?.cancel(intent(context))
        }
    }
}

/** The same after the phone was switched off and on, which clears every alarm. */
class PaymentWatchBoot : PaymentWatchAlarm()
