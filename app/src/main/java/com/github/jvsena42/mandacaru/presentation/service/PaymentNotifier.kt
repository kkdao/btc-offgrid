package com.github.jvsena42.mandacaru.presentation.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.ToldPayment
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.Destinations
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainActivity
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.groupSats
import com.github.jvsena42.mandacaru.presentation.utils.NotificationUtils

/** Tells the user that a payment to an address they gave out is in the blocks this phone checked. */
object PaymentNotifier {

    private const val CHANNEL_ID = "payments_received_channel"

    /** One id for all of them: each notification is told apart by its tag, the address and the txid. */
    private const val NOTIFICATION_ID = 3000
    private const val MILLIS = 1000L

    fun createChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.watch_channel), NotificationManager.IMPORTANCE_HIGH)
            .apply {
                description = context.getString(R.string.watch_channel_description)
                enableVibration(true)
            }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    /** Whether a payment would buzz: notifications are allowed, and this kind was not turned off alone. */
    fun isOn(context: Context): Boolean {
        val channel = context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL_ID)
        return NotificationUtils.areNotificationsEnabled(context) && channel?.importance != NotificationManager.IMPORTANCE_NONE
    }

    @SuppressLint("MissingPermission") // Checked by isOn just before.
    fun notify(context: Context, payment: ToldPayment) {
        if (!isOn(context)) return
        // With its date: one from before must not pass for the one that is waited for now.
        val date = DateUtils.formatDateTime(
            context,
            payment.blockSeconds * MILLIS,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
        )
        // And with its address and network: the wallet in use now may be another one.
        val text = context.getString(R.string.watch_notification_note, payment.address, date)
        val sats = groupSats(payment.sats)
        val title = if (payment.network == OffgridNetwork.BITCOIN) {
            context.getString(R.string.watch_notification_title, sats)
        } else {
            context.getString(R.string.watch_notification_title_test, sats, payment.network.name.lowercase())
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            // Told again after a restart, one still shown does not buzz twice.
            .setOnlyAlertOnce(true)
            .setContentIntent(openWallet(context))
            .build()
        NotificationManagerCompat.from(context).notify("${payment.scriptHash}:${payment.txid}", NOTIFICATION_ID, notification)
    }

    /** Opens the app on the Wallet tab, where the payments of the wallet in use are listed. */
    fun openWallet(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        NOTIFICATION_ID,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(Destinations.EXTRA_OPEN_TAB, Destinations.TRANSACTION.name),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
