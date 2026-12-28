package com.github.jvsena42.mandacaru.presentation.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.Destinations
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainActivity
import com.github.jvsena42.mandacaru.presentation.utils.NotificationUtils

/** Tells the person holding an exit phone that its node took a transaction sent by radio. */
object ExitSentNotifier {

    private const val CHANNEL_ID = "exit_sends_channel"
    /** One id for all of them: each notification is told apart by its txid, used as its tag. */
    private const val NOTIFICATION_ID = 2000
    const val EXTRA_TXID = "txid"
    private const val TXID_SCHEME = "btcoffgrid-txid"

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.exit_sent_channel),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { description = context.getString(R.string.exit_sent_channel_description) }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    @SuppressLint("MissingPermission") // Checked by NotificationUtils just before.
    fun notify(context: Context, sent: ExitSends.Sent) {
        if (!NotificationUtils.areNotificationsEnabled(context)) return
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            // Opens on the Radio tab, where "sent by this exit" lists the transaction.
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(Destinations.EXTRA_OPEN_TAB, Destinations.RADIO.name),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Android tells pending intents apart by their data, not their extras: the txid in the
        // data gives each notification's Copy button its own, so one never copies another's.
        val copy = PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID,
            Intent(context, CopyTxidReceiver::class.java)
                .setData(Uri.fromParts(TXID_SCHEME, sent.txid, null))
                .putExtra(EXTRA_TXID, sent.txid),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = context.getString(R.string.exit_sent_text, radioIdText(sent.from), sent.txid)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.exit_sent_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.exit_sent_copy), copy)
            .build()
        NotificationManagerCompat.from(context).notify(sent.txid, NOTIFICATION_ID, notification)
    }
}

/** The notification's Copy button: puts the transaction id on the clipboard. */
class CopyTxidReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val txid = intent.getStringExtra(ExitSentNotifier.EXTRA_TXID) ?: return
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.exit_sent_clip_label), txid))
        // Android 13 and newer show their own note when something is copied.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, R.string.exit_sent_copied, Toast.LENGTH_SHORT).show()
        }
    }
}
