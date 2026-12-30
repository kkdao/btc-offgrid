package com.github.jvsena42.mandacaru.presentation.service

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch
import com.github.jvsena42.mandacaru.data.offgrid.ToldPayment
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

/** Waiting for a payment on a real Android: the service, its alarm and the news. Only the radio is missing. */
@RunWith(AndroidJUnit4::class)
class PaymentWatchServiceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val watch: PaymentWatch = GlobalContext.get().get()

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText()
        }

    private fun isWaiting() = "isForeground=true" in shell("dumpsys activity services ${context.packageName}/$SERVICE")

    private fun isAlarmSet() = "PaymentWatchAlarm" in shell("dumpsys alarm").substringBefore("Top Alarms")

    private fun isStartedWithThePhone() = context.packageManager
        .getComponentEnabledSetting(ComponentName(context, PaymentWatchBoot::class.java)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    private fun eventually(what: String, check: () -> Boolean) = eventually({ what }, check)

    private fun eventually(what: () -> String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + WAIT_MS
        while (!check()) {
            assertTrue(what(), System.currentTimeMillis() < end)
            Thread.sleep(300)
        }
    }

    private fun waitForAPayment() = runBlocking {
        watch.setWanted(true)
        watch.watch("wallet", OffgridNetwork.SIGNET, "tb1qtest", ByteArray(22) { 1 })
    }

    @Before
    @After
    fun nothingToWaitFor() {
        shell("dumpsys deviceidle unforce")
        shell("dumpsys battery reset")
        // A phone left asleep has no screen for the tests after this one.
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        runBlocking { watch.setWanted(false) }
        PaymentWatchService.stop(context)
        eventually("the service ends") { !isWaiting() }
    }

    @Test
    fun theOpenAppStartsWaiting_goesOnClosedAndAsleep_andEndsWhenTurnedOff() {
        ActivityScenario.launch(MainActivity::class.java).use {
            assertFalse(isWaiting())
            waitForAPayment()
            eventually("the service runs") { isWaiting() }
        }
        eventually("the alarm is set") { isAlarmSet() }

        shell("input keyevent KEYCODE_SLEEP")
        shell("dumpsys battery unplug")
        // Some emulator images come with deep sleep switched off.
        shell("dumpsys deviceidle enable deep")
        var reply = ""
        eventually({ "the phone sleeps: $reply" }) {
            reply = shell("dumpsys deviceidle force-idle deep")
            shell("dumpsys deviceidle get deep").trim() == "IDLE"
        }
        Thread.sleep(5_000)
        assertTrue("it still waits while the phone sleeps", isWaiting())
        assertTrue(isAlarmSet())
        shell("dumpsys deviceidle unforce")
        shell("input keyevent KEYCODE_WAKEUP")

        runBlocking { watch.setWanted(false) }
        eventually("the service ends by itself") { !isWaiting() }
        eventually("the alarm is gone") { !isAlarmSet() }
    }

    @Test
    fun theAlarmGoesOnWaiting_andDoesNothingWhenThereIsNothingToWaitFor() {
        context.sendBroadcast(Intent(context, PaymentWatchAlarm::class.java))
        Thread.sleep(2_000)
        assertFalse(isAlarmSet())
        assertFalse(isStartedWithThePhone())

        waitForAPayment()
        context.sendBroadcast(Intent(context, PaymentWatchAlarm::class.java))
        eventually("the next alarm is set") { isAlarmSet() }
        assertTrue(isStartedWithThePhone())
    }

    @Test
    fun aPaymentIsToldLoudly_andEachOneForItself() {
        val manager = context.getSystemService(NotificationManager::class.java)
        // One transaction that pays two addresses is two payments.
        fun payment(network: OffgridNetwork, address: String, hash: String, sats: Long) =
            ToldPayment("wallet", network, address, hash.repeat(32), "ee".repeat(32), sats, 1_798_000_000)
        PaymentNotifier.notify(context, payment(OffgridNetwork.BITCOIN, "bc1first", "ab", 10_000))
        PaymentNotifier.notify(context, payment(OffgridNetwork.SIGNET, "tb1second", "cd", 2_000))
        fun told() = manager.activeNotifications.filter { it.tag?.length == 129 }
        eventually("both are shown") { told().size == 2 }
        val first = told().first { it.tag.startsWith("ab") }.notification
        assertTrue("10" in first.extras.getString(Notification.EXTRA_TITLE).orEmpty())
        assertTrue("bc1first" in first.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val second = told().first { it.tag.startsWith("cd") }.notification
        assertTrue("signet" in second.extras.getString(Notification.EXTRA_TITLE).orEmpty())
        val channel = manager.getNotificationChannel(first.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertTrue(channel.shouldVibrate())
        told().forEach { manager.cancel(it.tag, it.id) }
    }

    private companion object {
        const val SERVICE = "com.github.jvsena42.mandacaru.presentation.service.PaymentWatchService"
        const val WAIT_MS = 20_000L
    }
}
