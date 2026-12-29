package com.github.jvsena42.mandacaru.data.offgrid.install

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** [UsbPort] for a radio that is a plain USB serial device, as every nRF52 radio is. */
class AndroidUsb(private val context: Context) : UsbPort {
    private val manager: UsbManager? get() = context.getSystemService(UsbManager::class.java)

    override fun radios(): List<CableRadio> = manager?.deviceList?.values.orEmpty().map {
        CableRadio(it.deviceName, it.vendorId, it.productId, it.productName.orEmpty().trim())
    }

    private fun device(radio: CableRadio): UsbDevice =
        manager?.deviceList?.get(radio.path)?.takeIf { it.vendorId == radio.vendor && it.productId == radio.product }
            ?: throw IOException("the radio is not on the cable any more")

    override suspend fun mayUse(radio: CableRadio): Boolean {
        val usb = manager ?: return false
        val device = device(radio)
        if (usb.hasPermission(device)) return true
        val answered = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                answered.complete(Unit)
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ANSWER), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val answer = PendingIntent.getBroadcast(context, 0, Intent(ANSWER).setPackage(context.packageName), flags)
            usb.requestPermission(device, answer)
            withTimeoutOrNull(ASK_TIME) { answered.await() }
        } finally {
            context.unregisterReceiver(receiver)
        }
        return usb.hasPermission(device)
    }

    override fun chip(radio: CableRadio): String = try {
        device(radio).serialNumber.orEmpty().filter(Char::isLetterOrDigit).uppercase(Locale.ROOT)
    } catch (_: SecurityException) {
        ""
    } catch (_: IOException) {
        ""
    }

    override suspend fun restartIntoBootloader(radio: CableRadio) = open(radio) { line ->
        line.set(RESTART_BAUD, isOpen = true)
        delay(LINE_SETTLES)
        // The radio restarts when the line at this speed is let go, so an error here can be just that.
        line.set(RESTART_BAUD, isOpen = false, mayFail = true)
    }

    override suspend fun <T> withLine(radio: CableRadio, work: suspend (SerialLine) -> T): T = open(radio) { line ->
        line.set(BAUD, isOpen = true)
        delay(LINE_SETTLES)
        work(line)
    }

    private suspend fun <T> open(radio: CableRadio, work: suspend (UsbLine) -> T): T = withContext(Dispatchers.IO) {
        val device = device(radio)
        val connection = manager?.openDevice(device) ?: throw IOException("Android did not open the cable")
        val taken = mutableListOf<UsbInterface>()
        try {
            val parts = (0 until device.interfaceCount).map(device::getInterface)
            val control = parts.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM } ?: throw IOException("it has no serial line")
            val data = parts.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA } ?: throw IOException("it has no serial line")
            listOf(control, data).forEach {
                if (!connection.claimInterface(it, true)) throw IOException("another app uses the cable")
                taken += it
            }
            work(UsbLine(connection, control.id, data.end(UsbConstants.USB_DIR_IN), data.end(UsbConstants.USB_DIR_OUT)))
        } finally {
            taken.forEach(connection::releaseInterface)
            connection.close()
        }
    }

    private fun UsbInterface.end(direction: Int): UsbEndpoint = (0 until endpointCount).map(::getEndpoint)
        .firstOrNull { it.direction == direction && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK } ?: throw IOException("it has no serial line")

    private class UsbLine(
        private val connection: UsbDeviceConnection,
        private val control: Int,
        private val from: UsbEndpoint,
        private val to: UsbEndpoint,
    ) : SerialLine {

        /** Sets the speed, with 8 bits and no parity, and says whether someone listens. */
        fun set(baud: Int, isOpen: Boolean, mayFail: Boolean = false) {
            val speed = SerialInstall.words(baud) + byteArrayOf(0, 0, DATA_BITS)
            val isSet = ask(SET_SPEED, 0, speed) && ask(SET_LINE, if (isOpen) LISTENING else 0, ByteArray(0))
            if (!isSet && !mayFail) throw IOException("the radio did not take the settings of the line")
        }

        private fun ask(request: Int, value: Int, bytes: ByteArray): Boolean =
            connection.controlTransfer(TO_INTERFACE, request, value, control, bytes, bytes.size, WAIT_MS) >= 0

        override suspend fun write(bytes: ByteArray) {
            var from = 0
            while (from < bytes.size) {
                val sent = connection.bulkTransfer(to, bytes, from, bytes.size - from, WAIT_MS)
                if (sent <= 0) throw IOException("the radio took nothing more")
                from += sent
            }
        }

        override suspend fun read(timeout: Duration): ByteArray {
            val room = ByteArray(from.maxPacketSize)
            // Android gives the same answer for nothing came and for a cable pulled out; a write tells the second.
            val got = connection.bulkTransfer(from, room, room.size, timeout.inWholeMilliseconds.coerceIn(1, READ_MS).toInt())
            return if (got > 0) room.copyOf(got) else ByteArray(0).also { delay(1.milliseconds) }
        }
    }

    private companion object {
        const val ANSWER = "com.github.kkdao.btcoffgrid.USB_ANSWER"
        const val RESTART_BAUD = 1200
        const val BAUD = 115_200
        const val DATA_BITS: Byte = 8
        const val TO_INTERFACE = 0x21
        const val SET_SPEED = 0x20
        const val SET_LINE = 0x22
        const val LISTENING = 0x03
        const val WAIT_MS = 5_000
        const val READ_MS = 200L
        val LINE_SETTLES = 150.milliseconds
        val ASK_TIME = 2.minutes
    }
}
