package com.github.jvsena42.mandacaru.data.offgrid.install

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The phone's USB port. */
interface UsbPort {
    fun radios(): List<CableRadio>

    /** Whether the app may use [radio]. Android asks the user, each time the radio restarted anew. */
    suspend fun mayUse(radio: CableRadio): Boolean

    /** The number of the chip in [radio], empty when it gives none or the app may not use it. */
    fun chip(radio: CableRadio): String

    /** Opens the line to [radio] and sets it to 1200 baud once, which tells it to restart into its bootloader. */
    suspend fun restartIntoBootloader(radio: CableRadio)

    suspend fun <T> withLine(radio: CableRadio, work: suspend (SerialLine) -> T): T
}

/**
 * [CableWay] for a T-Echo. A radio with firmware on it only says which maker its chip has, so it
 * is told to restart into its bootloader first. That one names the board, and nothing is erased
 * unless it is a T-Echo.
 */
class CableInstall(private val port: UsbPort) : CableWay {

    override suspend fun find(onProblem: (String) -> Unit): CableRadio? {
        val radios = port.radios().filter { it.vendor == VENDOR }
        val radio = radios.singleOrNull()
        when {
            radios.isEmpty() -> return null
            radio == null -> onProblem("More than one radio is on the cable. Leave only the one to install on.")
            radio.isInBootloader && !radio.isTEcho -> onProblem(otherBoard(radio))
            !port.mayUse(radio) -> onProblem("Android needs your OK to use the cable. Tap with a USB cable again and allow it.")
            else -> return radio.copy(chip = port.chip(radio))
        }
        return null
    }

    override suspend fun install(radio: CableRadio, image: RadioImage, onPercent: (Int) -> Unit): InstallResult {
        if (port.radios().filter { it.vendor == VENDOR } != listOf(radio.copy(chip = "")) || port.chip(radio) != radio.chip) {
            return InstallResult.Failed("The radio on the cable is not the one from before.", Harm.NONE)
        }
        var harm = Harm.NONE
        val problem = runSuspendCatching {
            val bootloader = if (radio.isInBootloader) {
                radio
            } else {
                harm = Harm.RESTARTED
                port.restartIntoBootloader(radio)
                awaitRadio(RESTART_TIME) { it.isInBootloader } ?: return@runSuspendCatching "The radio did not restart to take new firmware."
            }
            if (!bootloader.isTEcho) return@runSuspendCatching otherBoard(bootloader)
            if (!port.mayUse(bootloader)) return@runSuspendCatching "Android needs your OK to use the cable a second time."
            // The user said yes to the one before the restart, so this one has to be the same for sure.
            if (!radio.isInBootloader) {
                val chip = port.chip(bootloader)
                if (chip.isEmpty() || radio.chip.isEmpty()) return@runSuspendCatching NOT_SURE
                if (chip != radio.chip) return@runSuspendCatching "Another radio came up on the cable, and nothing was put on it."
            }
            port.withLine(bootloader) { line ->
                SerialInstall(line).send(image, onErasing = { harm = Harm.ERASED }, onPercent = onPercent)
            }
            // The radio starts the new firmware, or stays in its bootloader when it did not take it.
            if (awaitRadio(START_TIME) { it.product == RNODE && !port.isAnother(it, radio) } == null) "The radio did not start RNode." else null
        }.getOrElse { "The cable stopped: ${it.message.orEmpty()}." }
        return if (problem == null) InstallResult.Installed else InstallResult.Failed(problem, harm)
    }

    /** The only radio on the cable once it is [wanted], or null when it is not within [time]. */
    private suspend fun awaitRadio(time: Duration, wanted: (CableRadio) -> Boolean): CableRadio? = withTimeoutOrNull(time) {
        var found: CableRadio? = null
        while (found == null) {
            delay(LOOK_AGAIN)
            found = port.radios().filter { it.vendor == VENDOR }.singleOrNull()?.takeIf(wanted)
        }
        found
    }

    /** Whether the chips say so. Android gives the number only when the user allowed [radio] since it restarted. */
    private fun UsbPort.isAnother(radio: CableRadio, before: CableRadio): Boolean =
        chip(radio).let { it.isNotEmpty() && before.chip.isNotEmpty() && it != before.chip }

    private fun otherBoard(radio: CableRadio) =
        "The radio on the cable says it is a ${radio.name}. The app has RNode for the LilyGo T-Echo only."

    companion object {
        /** Adafruit's number, which the firmware and the bootloader of these radios use. */
        internal const val VENDOR = 0x239A

        /** The bootloader's, the same on many boards. Some, LilyGo's own too, have the second when they were told to restart. */
        internal const val BOOTLOADER = 0x0029
        internal const val BOOTLOADER_SERIAL = 0x002A

        /** What the RNode firmware in this app has on the cable. */
        internal const val RNODE = 0x80DA

        const val NOT_SURE = "The app can't tell if the radio on the cable is still the same one, so nothing was put on it. " +
            "Tap try again, and say if it is."

        internal val CableRadio.isInBootloader get() = vendor == VENDOR && (product == BOOTLOADER || product == BOOTLOADER_SERIAL)

        /** Bootloaders write it as "T-Echo v1.0" or "LilyGo T-Echo". Other boards have names with more after it, such as "T-Echo Plus". */
        internal val CableRadio.isTEcho: Boolean
            get() = NAME.containsMatchIn(name.lowercase(Locale.ROOT))

        private val NAME = Regex("""\bt-?echo( v\d[\d.]*)?$""")

        private val LOOK_AGAIN = 300.milliseconds
        private val RESTART_TIME = 20.seconds
        private val START_TIME = 40.seconds
    }
}
