package com.github.jvsena42.mandacaru.data.offgrid.install

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import com.github.jvsena42.mandacaru.presentation.ui.screens.main.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import no.nordicsemi.android.dfu.DfuBaseService
import no.nordicsemi.android.dfu.DfuProgressListener
import no.nordicsemi.android.dfu.DfuProgressListenerAdapter
import no.nordicsemi.android.dfu.DfuServiceController
import no.nordicsemi.android.dfu.DfuServiceInitiator
import no.nordicsemi.android.dfu.DfuServiceListenerHelper
import no.nordicsemi.android.dfu.internal.scanner.BootloaderScannerFactory
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

/** Runs Nordic's library, with a notice of its own, so that the install goes on with the screen off. */
class InstallService : DfuBaseService() {
    override fun getNotificationTarget(): Class<out Activity> = MainActivity::class.java
}

/** [InstallLibrary] with Nordic's own code, for the bootloader that nRF52 radios such as the T-Echo have. */
class NordicInstall(private val context: Context) : InstallLibrary {
    private var listener: DfuProgressListener? = null
    private var controller: DfuServiceController? = null

    override fun start(address: String, image: RadioImage): ReceiveChannel<InstallEvent> {
        close()
        // The library reads files, and the app's own are packed in the APK.
        val folder = File(context.cacheDir, "rnode").apply { mkdirs() }
        val firmware = File(folder, "t-echo.bin").apply { writeBytes(image.firmware) }
        val init = File(folder, "t-echo.dat").apply { writeBytes(image.init) }
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        val telling = Telling(events)
        listener = telling
        DfuServiceListenerHelper.registerProgressListener(context, telling)
        DfuServiceInitiator.createDfuNotificationChannel(context)
        controller = DfuServiceInitiator(address)
            .setBinOrHex(DfuBaseService.TYPE_APPLICATION, firmware.path)
            .setInitFile(init.path)
            .setForeground(true)
            // The pairing with Meshtastic is of no use to RNode.
            .setKeepBond(false)
            // The bootloader can have the radio's address or the next one, so it is looked for.
            .setForceScanningForNewAddressInLegacyDfu(true)
            .setScanTimeout(SCAN_MS)
            .setNumberOfRetries(RETRIES)
            // The radio says after every few packets that it wrote them; older ones lose some otherwise.
            .setPacketsReceiptNotificationsEnabled(true)
            .setPacketsReceiptNotificationsValue(PACKETS_AT_ONCE)
            .start(context, InstallService::class.java)
        return events
    }

    override suspend fun whereItWaits(address: String): String? = runInterruptible(Dispatchers.IO) {
        BootloaderScannerFactory.getScanner(address, LEGACY_SERVICE)
            .searchUsing({ device, _, _, same, next -> device.address == same || device.address == next }, SCAN_MS)
    }

    override fun abort() {
        controller?.abort()
    }

    override fun close() {
        listener?.let { DfuServiceListenerHelper.unregisterProgressListener(context, it) }
        listener = null
        controller = null
    }

    @SuppressLint("MissingPermission")
    override suspend fun forgetPairing(address: String) {
        val device = context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address) ?: return
        repeat(FORGET_TRIES) {
            if (device.bondState == BluetoothDevice.BOND_NONE) return
            // Android has it, but shows it to its own settings only. Without it the user is told to do it there.
            runCatching { device.javaClass.getMethod("removeBond").invoke(device) }
            delay(FORGET_WAIT)
        }
    }

    internal class Telling(private val events: Channel<InstallEvent>) : DfuProgressListenerAdapter() {
        private var starts = 0

        override fun onDeviceConnecting(deviceAddress: String) {
            starts = 0
            tell(InstallEvent.Busy)
        }

        override fun onDeviceConnected(deviceAddress: String) = tell(InstallEvent.Busy)
        override fun onEnablingDfuMode(deviceAddress: String) = tell(InstallEvent.Restarting)

        /** Said a first time while the library looks what it is connected to, and again when the bootloader gets the firmware. */
        override fun onDfuProcessStarting(deviceAddress: String) = tell(if (++starts > 1) InstallEvent.Erasing else InstallEvent.Busy)
        override fun onFirmwareValidating(deviceAddress: String) = tell(InstallEvent.Busy)
        override fun onDeviceDisconnecting(deviceAddress: String?) = tell(InstallEvent.Busy)
        override fun onDfuCompleted(deviceAddress: String) = tell(InstallEvent.Completed)
        override fun onDfuAborted(deviceAddress: String) = tell(InstallEvent.Aborted)
        override fun onError(deviceAddress: String, error: Int, errorType: Int, message: String?) =
            tell(InstallEvent.Failed(error, message.orEmpty()))

        override fun onProgressChanged(
            deviceAddress: String,
            percent: Int,
            speed: Float,
            avgSpeed: Float,
            currentPart: Int,
            partsTotal: Int,
        ) = tell(InstallEvent.Sent(percent))

        private fun tell(event: InstallEvent) {
            events.trySend(event)
        }
    }

    private companion object {
        /** Nordic's update service, which a bootloader that waits says it has. */
        val LEGACY_SERVICE: UUID = UUID.fromString("00001530-1212-EFDE-1523-785FEABCD123")
        const val SCAN_MS = 15_000L
        const val RETRIES = 2
        const val PACKETS_AT_ONCE = 8
        const val FORGET_TRIES = 5
        val FORGET_WAIT = 500.milliseconds
    }
}
