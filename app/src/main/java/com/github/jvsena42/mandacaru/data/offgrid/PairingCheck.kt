package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.NewCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import org.meshtastic.proto.Config.BluetoothConfig

/**
 * Whether a radio took the pairing code this app sent it, judged only by a read of the radio's
 * own settings that started after the code was written. A read from before the write, or one
 * that failed, leaves the code not verified. Codes are kept here only, never logged.
 */
class PairingCheck {

    private data class Attempt(val code: Int, val readsStartedBefore: Int)

    private data class Read(val number: Int, val radioId: Long?, val bluetooth: BluetoothConfig?)

    private val readsStarted = MutableStateFlow(0)
    private val attempts = MutableStateFlow<Map<Long, Attempt>>(emptyMap())
    private val lastRead = MutableStateFlow<Read?>(null)

    /** Emits whenever a verdict may have changed. */
    val changes: Flow<Unit> = combine(attempts, lastRead) { _, _ -> }

    /** Call as a read of the radio's settings starts; pass the number to [finishRead]. */
    fun startRead(): Int {
        readsStarted.update { it + 1 }
        return readsStarted.value
    }

    /** [bluetooth] is null when the read failed. An older read never replaces a newer one. */
    fun finishRead(number: Int, radioId: Long?, bluetooth: BluetoothConfig?) {
        lastRead.update { current -> if (current != null && current.number > number) current else Read(number, radioId, bluetooth) }
    }

    /** The connection the last read belongs to has ended. */
    fun clearRead() {
        lastRead.value = null
    }

    /** Call before the code leaves the phone, so no read already running can judge it. */
    fun recordAttempt(radioId: Long, code: Int) {
        val before = readsStarted.value
        attempts.update { it + (radioId to Attempt(code, before)) }
    }

    /** The radio's own Bluetooth settings from the last read on this connection, if that read was of [radioId]. */
    fun bluetoothOf(radioId: Long): BluetoothConfig? = lastRead.value?.takeIf { it.radioId == radioId }?.bluetooth

    fun newCodeOf(radioId: Long): NewCode {
        val attempt = attempts.value[radioId] ?: return NewCode.NONE
        val read = lastRead.value?.takeIf { it.radioId == radioId && it.number > attempt.readsStartedBefore }
            ?: return NewCode.NOT_READ
        return MeshtasticRadioLink.newCodeOf(read.bluetooth, attempt.code)
    }
}
