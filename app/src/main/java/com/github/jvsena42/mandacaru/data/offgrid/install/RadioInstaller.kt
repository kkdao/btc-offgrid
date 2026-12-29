package com.github.jvsena42.mandacaru.data.offgrid.install

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.install.CableInstall.Companion.isInBootloader
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** The radio an install was begun on, kept until it is over: an app that ends half way can go on with it. */
class BegunInstall(read: () -> String?, private val write: (String?) -> Boolean) {
    /** [address] is empty for a radio known from the cable only, [chip] for one whose chip was never read. */
    data class Radio(val address: String, val name: String, val chip: String = "")

    /** What is on disk. A write that failed can still be seen in Android's own copy, so that one is not asked. */
    @Volatile private var saved: String? = read()

    fun radio(): Radio? = saved?.split(SEPARATOR, limit = PARTS)?.takeIf { it.size == PARTS }
        ?.let { (address, chip, name) -> Radio(address, name, chip) }

    /** False when it could not be kept: the one before is then still the one known. */
    fun keep(radio: Radio?): Boolean {
        val text = radio?.let { listOf(it.address, it.chip, it.name).joinToString(SEPARATOR) }
        val isKept = write(text)
        // Android would write what failed along with the next setting, so its copy is put back.
        if (isKept) saved = text else write(saved)
        return isKept
    }

    private companion object {
        const val SEPARATOR = "|"
        const val PARTS = 3
    }
}

/**
 * Puts RNode on a radio, in place of Meshtastic, when the user asks for it.
 *
 * Everything that can refuse comes before the radio is changed: the firmware in the app is whole,
 * the radio said it is a T-Echo and has the battery for it, and which one it is was kept. From
 * the moment the user says yes the install runs to its end, whatever page is open.
 */
class RadioInstaller(
    private val bluetooth: BluetoothWay,
    private val cable: CableWay,
    private val begun: BegunInstall,
    private val log: RadioLog,
    private val image: () -> RadioImage,
    /** Lets go of the radio the app uses now, so that nothing else is on the air. */
    private val letGoOfRadio: suspend () -> Unit,
    /**
     * Told that an install begins; what it returns is called when it is over. A restart of the
     * app waits for it. Null when a restart has begun, and nothing may start any more.
     */
    private val installBegins: () -> (() -> Unit)? = { {} },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val _state = MutableStateFlow(begun.radio()?.let { InstallState.CutOff(it.name) } ?: InstallState.Off)
    val state: StateFlow<InstallState> = _state.asStateFlow()

    /** The radio to put it on, and what an install before this one [left] of its firmware. */
    private sealed interface Target {
        val left: Harm

        data class Bluetooth(val radio: BegunInstall.Radio, override val left: Harm = Harm.NONE) : Target

        /** [halfDone] is what was known of this radio from an install that was not finished on it. */
        data class Cable(val radio: CableRadio, override val left: Harm, val halfDone: BegunInstall.Radio?) : Target
    }

    /** What the last install left of the radio's firmware. Of one cut off nothing is known, so the worse is said. */
    private var left = if (begun.radio() == null) Harm.NONE else Harm.ERASED

    /** The radio that is kept is done with, and only taking it off the disk failed. */
    @Volatile private var isOnlyKept = false

    private fun halfDone(): BegunInstall.Radio? = begun.radio().takeUnless { isOnlyKept }

    /** Takes the radio off the disk. False when that failed: it is then done with for now, and asked about at the next start. */
    private fun forget(): Boolean {
        left = Harm.NONE
        isOnlyKept = !begun.keep(null)
        return !isOnlyKept
    }

    private val lock = Any()
    private var job: Job? = null
    private var target: Target? = null

    /** Counts what was asked for, so that what an earlier ask still says is not shown. */
    private var asks = 0

    /** Shows the two ways. */
    fun open() = run(InstallState.Choosing()) {}

    /** Bluetooth can't be used now, for the reason in [note]. */
    fun bluetoothRefused(note: String) = run(InstallState.Choosing(note)) {}

    /** Looks for radios that run Meshtastic. One left half done comes first: it is not among them, and only one is kept. */
    fun lookByBluetooth() {
        val halfDone = halfDone()
        if (halfDone == null) search() else run(InstallState.CutOff(halfDone.name)) {}
    }

    private fun search() = run(InstallState.Picking()) { ask ->
        val scan = runSuspendCatching {
            withTimeoutOrNull(SCAN_TIME) {
                bluetooth.radios().collect { radio -> say(ask) { (it as InstallState.Picking).with(radio) } }
            }
        }
        val failure = scan.exceptionOrNull()?.let { "The scan failed: ${it.message.orEmpty()}" }
        say(ask) {
            val found = it as InstallState.Picking
            found.copy(isScanning = false, note = failure ?: if (found.radios.isEmpty()) NONE_FOUND else "")
        }
    }

    /** A radio seen again keeps its row, so the list does not move under the user's finger. */
    private fun InstallState.Picking.with(radio: FoundRadio): InstallState.Picking {
        val row = radios.indexOfFirst { it.address == radio.address }
        return copy(radios = if (row < 0) radios + radio else radios.toMutableList().also { it[row] = radio })
    }

    /** Asks the radio what it is. Only one that says T-Echo itself goes on. */
    fun pick(radio: FoundRadio) = run(InstallState.Reading(radio.name ?: radio.address)) { ask ->
        val name = radio.name ?: radio.address
        val reading = runSuspendCatching { bluetooth.read(radio) }.getOrElse { RadioReading.NotRead(it.message.orEmpty()) }
        val refusal = refusalOf(reading)
        say(ask) {
            if (refusal != null) {
                InstallState.Choosing(refusal)
            } else {
                target = Target.Bluetooth(BegunInstall.Radio(radio.address, name))
                InstallState.Ready(InstallWay.BLUETOOTH, name, (reading as RadioReading.Read).battery?.text())
            }
        }
    }

    fun lookOnCable() = run(InstallState.Reading(null)) { ask ->
        var problem = NOTHING_ON_CABLE
        val radio = runSuspendCatching { cable.find { problem = it } }.getOrElse {
            problem = "The cable could not be read: ${it.message.orEmpty()}"
            null
        }
        val halfDone = halfDone()
        say(ask) {
            if (radio == null) {
                InstallState.Choosing(problem)
            } else if (halfDone != null && radio.isAnotherThan(halfDone)) {
                InstallState.Choosing(notFinished(halfDone.name))
            } else {
                target = Target.Cable(radio, if (radio.isInBootloader) left else Harm.NONE, halfDone)
                // Bluetooth does not tell which chip a radio has, so there the user has to say that it is the same one.
                val isUnsure = radio.chip.isEmpty() || halfDone?.chip.isNullOrEmpty()
                InstallState.Ready(InstallWay.CABLE, radio.name, battery = null, halfDone = halfDone?.name?.takeIf { isUnsure })
            }
        }
    }

    /** With both chips known they decide. Without, one that was erased would be in its bootloader. */
    private fun CableRadio.isAnotherThan(halfDone: BegunInstall.Radio): Boolean =
        if (chip.isEmpty() || halfDone.chip.isEmpty()) left == Harm.ERASED && !isInBootloader else chip != halfDone.chip

    /** The user's yes, for the radio shown. */
    fun confirm() = begin { it is InstallState.Ready }

    /** Tries again on the radio of the install that failed or was cut off. */
    fun retry() {
        val now = _state.value
        val radio = halfDone()
        if ((now as? InstallState.Failed)?.way == InstallWay.CABLE || radio?.address == ON_CABLE) return lookOnCable()
        // One that is done with is not gone on with.
        if (now is InstallState.CutOff && radio == null) return open()
        if (radio != null) target = Target.Bluetooth(radio, left)
        if (now is InstallState.CutOff || (now as? InstallState.Failed)?.canRetry == true) begin { it == now } else lookByBluetooth()
    }

    /**
     * Back to the start. A radio that was left half done stays known until the user, asked about
     * it, says it is fine again.
     */
    fun leave() {
        if (_state.value is InstallState.Installing) return
        if (isOnlyKept || _state.value is InstallState.CutOff) forget()
        run(begun.radio()?.let { InstallState.CutOff(it.name, if (isOnlyKept) NOT_FORGOTTEN else "") } ?: InstallState.Off) {}
    }

    /** The user connects to a radio, so how the install went was read. */
    fun connecting() {
        if (_state.value is InstallState.Done) leave()
    }

    /** Ends what runs and starts [work] in the state [first]. Nothing ends an install. */
    private fun run(first: InstallState, work: suspend (Int) -> Unit) {
        synchronized(lock) {
            if (_state.value is InstallState.Installing) return
            val before = job
            before?.cancel()
            // A radio that was shown and not said yes to is never installed on later.
            target = null
            val ask = ++asks
            _state.value = first
            job = scope.launch {
                // One at a time on the radio.
                before?.join()
                work(ask)
            }
        }
    }

    /** Shows what comes next, unless something else was asked for since [ask]. */
    private fun say(ask: Int, next: (InstallState) -> InstallState) {
        synchronized(lock) { if (ask == asks) _state.value = next(_state.value) }
    }

    private fun begin(isAllowed: (InstallState) -> Boolean) {
        synchronized(lock) {
            val chosen = target
            if (chosen == null || !isAllowed(_state.value)) return
            asks++
            val isOver = installBegins()
            if (isOver == null) {
                _state.value = InstallState.Choosing(RESTARTING)
                return
            }
            _state.value = InstallState.Installing(chosen.way)
            job = scope.launch {
                try {
                    _state.value = install(chosen)
                } finally {
                    isOver()
                }
            }
        }
    }

    private suspend fun install(chosen: Target): InstallState {
        val way = chosen.way
        val firmware = runSuspendCatching { image().also { it.check() } }.getOrElse {
            return InstallState.Failed(way, it.message.orEmpty(), chosen.left, canRetry = false)
        }
        // Without it a radio left half done could not be told from someone else's after a restart.
        val known = halfDone()
        val radio = when (chosen) {
            is Target.Bluetooth -> chosen.radio
            // One left half done over Bluetooth keeps its address.
            is Target.Cable -> (chosen.halfDone ?: BegunInstall.Radio(ON_CABLE, chosen.radio.name))
                .let { if (chosen.radio.chip.isEmpty()) it else it.copy(chip = chosen.radio.chip) }
        }
        if (!begun.keep(radio)) return InstallState.Failed(way, NOT_KEPT, chosen.left, canRetry = chosen.left != Harm.NONE)
        isOnlyKept = false
        log.add("Radio: installing RNode")
        val onPercent: (Int) -> Unit = { _state.value = InstallState.Installing(way, it) }
        // What an error nobody foresaw left is not known, so from the start of the install on the worse is said.
        var unforeseen = Harm.NONE
        val result = runSuspendCatching {
            letGoOfRadio()
            unforeseen = Harm.ERASED
            when (chosen) {
                is Target.Bluetooth -> bluetooth.install(chosen.radio.address, firmware, isWaiting = chosen.left != Harm.NONE, onPercent)
                is Target.Cable -> cable.install(chosen.radio, firmware, onPercent)
            }
        }
        val outcome = result.getOrElse { InstallResult.Failed(it.message.orEmpty(), unforeseen) }
        return when (outcome) {
            InstallResult.Installed -> {
                // Over a cable it is the radio left half done too: its chip or the user said so.
                val note = if (forget()) "" else NOT_FORGOTTEN
                // The pairing there was made with the firmware before. One whose address is not known is left to the user.
                if (chosen is Target.Cable && radio.address != ON_CABLE) runSuspendCatching { bluetooth.forgetPairing(radio.address) }
                log.add("Radio: RNode is installed")
                InstallState.Done((chosen as? Target.Bluetooth)?.radio?.let { FoundRadio(it.name, it.address, rssi = null) }, note)
            }
            is InstallResult.Failed -> failed(chosen, known, outcome)
        }
    }

    private fun failed(chosen: Target, known: BegunInstall.Radio?, outcome: InstallResult.Failed): InstallState {
        // A try that changed nothing leaves the radio as the one before it did.
        val harm = if (outcome.harm == Harm.NONE) chosen.left else outcome.harm
        var note = ""
        if (harm != Harm.NONE) {
            left = harm
        } else {
            // Over a cable the radio left half done stays known as it was.
            val before = known.takeIf { chosen.way == InstallWay.CABLE }
            if (before != null) begun.keep(before) else if (!forget()) note = NOT_FORGOTTEN
        }
        log.add("Radio: RNode was not installed. ${outcome.reason}")
        return InstallState.Failed(chosen.way, outcome.reason, harm, canRetry = harm != Harm.NONE, note)
    }

    private val Target.way: InstallWay
        get() = when (this) {
            is Target.Bluetooth -> InstallWay.BLUETOOTH
            is Target.Cable -> InstallWay.CABLE
        }

    companion object {
        /** What the app calls the one radio it has RNode for. */
        const val MODEL = "T-Echo"
        private const val MIN_PERCENT = 30

        /** Kept in place of an address for a radio on the cable, which has none there. */
        private const val ON_CABLE = ""
        private val SCAN_TIME = 20.seconds

        const val NONE_FOUND = "No Meshtastic radio found. Is it on, near, and not connected to another phone?"
        const val NOTHING_ON_CABLE =
            "No T-Echo on the cable. Use a cable that carries data. " +
                "A radio with no firmware shows up after you press its reset button twice quickly."
        const val NOT_KEPT = "This phone couldn't save which radio it is, so nothing was started. Is its storage full?"

        const val NOT_FORGOTTEN =
            "This phone couldn't save that it is done with this radio, so the app asks about it again. Is the phone's storage full? " +
                "Make some room. When the app asks, tap the radio works, forget this."
        const val RESTARTING = "The app is about to restart, so nothing was started. Try again after that."

        fun notFinished(name: String) =
            "RNode is not finished on $name, and the radio on the cable looks like another one. " +
                "Finish that one first, or tap cancel and forget it. " +
                "If it is the same one, press its reset button twice quickly and tap with a USB cable again."

        /** Why the radio read as [reading] can't take RNode, or null when it can. */
        fun refusalOf(reading: RadioReading): String? = when (reading) {
            is RadioReading.NotRead -> "The radio couldn't be read. ${reading.reason}".trim()
            is RadioReading.Read -> when {
                reading.model == null -> "The radio didn't say what it is, so nothing was changed. Try again."
                reading.model != MODEL -> "This radio is a ${reading.model}. The app has RNode for the LilyGo T-Echo only."
                reading.battery?.percent != null && reading.battery.percent < MIN_PERCENT ->
                    "The radio's battery is at ${reading.battery.percent}%. Charge it to $MIN_PERCENT% first."
                else -> null
            }
        }
    }
}
