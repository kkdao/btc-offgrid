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
import com.github.jvsena42.mandacaru.data.offgrid.WatchedPayment
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.Destinations
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainActivity
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.groupSats
import com.github.jvsena42.mandacaru.presentation.utils.NotificationUtils

/** Tells the user that a payment to an address they gave out is final, checked by this phone. */
object PaymentNotifier {

    private const val CHANNEL_ID = "payments_received_channel"

    /** One id for all of them: each notification is told apart by its txid, used as its tag. */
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

    @SuppressLint("MissingPermission") // Checked by NotificationUtils just before.
    fun notify(context: Context, payment: WatchedPayment) {
        if (!NotificationUtils.areNotificationsEnabled(context)) return
        // With its date: one from before must not pass for the one that is waited for now.
        val date = DateUtils.formatDateTime(
            context,
            payment.blockSeconds * MILLIS,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
        )
        val text = context.getString(R.string.watch_received_note, date)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.watch_notification_title, groupSats(payment.sats)))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openWallet(context))
            .build()
        NotificationManagerCompat.from(context).notify(payment.txid, NOTIFICATION_ID, notification)
    }

    /** Opens the app on the Wallet tab, where the payments are listed. */
    fun openWallet(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        NOTIFICATION_ID,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(Destinations.EXTRA_OPEN_TAB, Destinations.TRANSACTION.name),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
