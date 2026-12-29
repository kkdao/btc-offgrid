package com.github.jvsena42.mandacaru.data.offgrid.install

import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioBattery
import kotlinx.coroutines.flow.Flow

/** How the firmware gets to the radio. */
enum class InstallWay { BLUETOOTH, CABLE }

/** What an install that failed did to the radio. */
enum class Harm {
    /** Nothing was changed: the radio runs what it ran before. */
    NONE,

    /** It was told to restart into its bootloader. Its firmware is still there. */
    RESTARTED,

    /** Its firmware may be gone. It waits in its bootloader for a new one. */
    ERASED,
}

sealed interface InstallResult {
    data object Installed : InstallResult
    data class Failed(val reason: String, val harm: Harm) : InstallResult
}

/** A radio read before an install, or why it was not. */
sealed interface RadioReading {
    data class Read(val model: String?, val battery: RadioBattery?) : RadioReading
    data class NotRead(val reason: String) : RadioReading
}

/** Installs over Bluetooth. */
interface BluetoothWay {
    /** The radios in reach that run Meshtastic. */
    fun radios(): Flow<FoundRadio>

    /** Connects to [radio] and asks what it is. Not connected any more when this returns. */
    suspend fun read(radio: FoundRadio): RadioReading

    /** Takes the phone's pairing with the radio at [address] away: it was made with the firmware before. */
    suspend fun forgetPairing(address: String)

    /** Puts [image] on the radio at [address]. With [isWaiting] an install before left it half done, so it can wait in its bootloader. */
    suspend fun install(address: String, image: RadioImage, isWaiting: Boolean, onPercent: (Int) -> Unit): InstallResult
}

/** Installs over a USB cable. */
interface CableWay {
    /** The one radio on the cable, or null with [onProblem] told why there is none to use. */
    suspend fun find(onProblem: (String) -> Unit): CableRadio?

    /** Puts [image] on [radio], when it is still the one on the cable. */
    suspend fun install(radio: CableRadio, image: RadioImage, onPercent: (Int) -> Unit): InstallResult
}

/**
 * A device on the USB cable. [path] is where Android has it now: another one after it restarts.
 * [chip] is the number of its chip, the same with any firmware, and empty when it is not known.
 */
data class CableRadio(val path: String, val vendor: Int, val product: Int, val name: String, val chip: String = "")

sealed interface InstallState {
    /** Nothing asked for. */
    data object Off : InstallState

    /** Which way? [note] says why the last try of one ended. */
    data class Choosing(val note: String = "") : InstallState

    /** Radios to put it on, found by Bluetooth. */
    data class Picking(val radios: List<FoundRadio> = emptyList(), val isScanning: Boolean = true, val note: String = "") : InstallState

    /** Waiting for the radio [name], null for one on a cable, to say what it is. */
    data class Reading(val name: String?) : InstallState

    /**
     * The radio can take it. Nothing is changed until the user says so. [halfDone] is the one an
     * install was not finished on, when only the user can tell whether this is it.
     */
    data class Ready(val way: InstallWay, val name: String, val battery: String?, val halfDone: String? = null) : InstallState

    /** On its way. [percent] is null until the radio takes the first of it. */
    data class Installing(val way: InstallWay, val percent: Int? = null) : InstallState

    /** RNode is on the radio. [radio] is the one to connect to, null after a cable. [note] says what could not be saved. */
    data class Done(val radio: FoundRadio?, val note: String = "") : InstallState

    /** It did not work. [canRetry] when the same radio can be tried again as it is. [note] says what could not be saved. */
    data class Failed(val way: InstallWay, val reason: String, val harm: Harm, val canRetry: Boolean, val note: String = "") : InstallState

    /** An install on the radio [name] did not end well, or was cut off with the app. With a [note] it is over, and only that could not be saved. */
    data class CutOff(val name: String, val note: String = "") : InstallState
}
