package com.github.jvsena42.mandacaru.data.offgrid.install

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** What Nordic's library says while it installs, in the order it says it. */
sealed interface InstallEvent {
    /** It is connecting, or anything else that says it still works. */
    data object Busy : InstallEvent

    /** It is about to tell the radio to restart into its bootloader. */
    data object Restarting : InstallEvent

    /** The bootloader is there and is told the size soon, which erases the firmware. */
    data object Erasing : InstallEvent
    data class Sent(val percent: Int) : InstallEvent
    data object Completed : InstallEvent
    data object Aborted : InstallEvent
    data class Failed(val code: Int, val message: String) : InstallEvent
}

/** Nordic's library, which moves the firmware over Bluetooth. */
interface InstallLibrary {
    /** Starts on the radio at [address]. What it says comes in the returned channel. */
    fun start(address: String, image: RadioImage): ReceiveChannel<InstallEvent>

    /** The address at which the radio known as [address] waits for firmware now, null when it is not found. */
    suspend fun whereItWaits(address: String): String?
    fun abort()

    /** Stops listening. */
    fun close()

    /** Takes the phone's pairing with the radio at [address] away: RNode has its own. */
    suspend fun forgetPairing(address: String)
}

/** Reads a radio with [link], a Meshtastic link of its own, and installs with [library]. */
class BluetoothInstall(private val link: RadioLink, private val library: InstallLibrary) : BluetoothWay {

    override fun radios(): Flow<FoundRadio> = link.scan()

    override suspend fun read(radio: FoundRadio): RadioReading = try {
        link.connect(radio)
        when (val state = link.state.value) {
            is RadioState.Failed -> RadioReading.NotRead(state.reason)
            else -> withTimeoutOrNull(READ_TIME) { link.ownRadio.first { it.isRead() } }.let {
                val own = it ?: link.ownRadio.value
                RadioReading.Read(model = own?.model, battery = own?.battery)
            }
        }
    } finally {
        withContext(NonCancellable) { link.disconnect() }
    }

    private fun OwnRadio?.isRead() = this != null && model != null && battery != null

    override suspend fun forgetPairing(address: String) = library.forgetPairing(address)

    override suspend fun install(address: String, image: RadioImage, isWaiting: Boolean, onPercent: (Int) -> Unit): InstallResult {
        val result = try {
            val events = runSuspendCatching {
                // A bootloader that lost its power meanwhile is there under the next address.
                val now = if (isWaiting) library.whereItWaits(address) ?: address else address
                library.start(now, image)
            }
            // Until the library has started, nothing was sent to the radio.
            events.fold({ follow(it, onPercent) }, { InstallResult.Failed("The phone couldn't start it: ${it.message.orEmpty()}.", Harm.NONE) })
        } finally {
            library.close()
        }
        // The firmware is on the radio, whatever comes of this.
        if (result == InstallResult.Installed) runSuspendCatching { library.forgetPairing(address) }
        return result
    }

    private suspend fun follow(events: ReceiveChannel<InstallEvent>, onPercent: (Int) -> Unit): InstallResult {
        var harm = Harm.NONE
        var restarts = 0
        while (true) {
            val event = withTimeoutOrNull(SILENCE) { events.receive() }
            when (event) {
                InstallEvent.Busy -> Unit
                InstallEvent.Restarting -> {
                    // Only firmware that runs is told this, so it is still there.
                    harm = Harm.RESTARTED
                    // It came back with its old firmware each time: the library would go on for good.
                    if (++restarts > MAX_RESTARTS) return stopped(events, NOT_IN_BOOTLOADER, harm)
                }
                InstallEvent.Erasing -> harm = Harm.ERASED
                is InstallEvent.Sent -> {
                    harm = Harm.ERASED
                    onPercent(event.percent)
                }
                InstallEvent.Completed -> return InstallResult.Installed
                InstallEvent.Aborted -> return InstallResult.Failed("It was stopped.", harm)
                is InstallEvent.Failed -> return InstallResult.Failed("Bluetooth said: ${event.message} (${event.code}).", harm)
                null -> return stopped(events, "The radio stopped answering.", harm)
            }
        }
    }

    /** Stops the library, and waits a moment for it to let go of the radio. It can still finish in that moment. */
    private suspend fun stopped(events: ReceiveChannel<InstallEvent>, reason: String, harm: Harm): InstallResult {
        library.abort()
        var worst = harm
        val last = withTimeoutOrNull(STOP_TIME) {
            var event = events.receive()
            while (event !is InstallEvent.Completed && event !is InstallEvent.Aborted && event !is InstallEvent.Failed) {
                if (event is InstallEvent.Erasing || event is InstallEvent.Sent) worst = Harm.ERASED
                event = events.receive()
            }
            event
        }
        return if (last == InstallEvent.Completed) InstallResult.Installed else InstallResult.Failed(reason, worst)
    }

    companion object {
        /** The radio sends what it is right after it connects. */
        private val READ_TIME = 10.seconds

        /** Longer than any step of the library: a try to connect takes it 30 seconds. */
        private val SILENCE = 75.seconds

        /** The library sees that it was stopped only after the link ended, 5 s, and its search, 15 s and 2 s around it. */
        private val STOP_TIME = 25.seconds
        private const val MAX_RESTARTS = 2

        const val NOT_IN_BOOTLOADER = "The radio went back to its own firmware each time. Its bootloader can't do this by Bluetooth, so use a cable."
    }
}
