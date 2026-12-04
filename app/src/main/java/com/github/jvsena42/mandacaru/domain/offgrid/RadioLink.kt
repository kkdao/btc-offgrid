package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * A radio that carries small private messages between two phones. The rest of the app talks
 * to this interface only, never to a radio library.
 *
 * Radio ids are the radio's 32 bit number held in a [Long].
 */
interface RadioLink {
    val state: StateFlow<RadioState>

    /** The connected radio, null while there is none. */
    val ownRadio: StateFlow<OwnRadio?>

    /** The other radios the connected radio has heard. */
    val nodes: StateFlow<List<RadioNode>>

    /** Messages addressed to this radio on the btc-offgrid port. Everything in them is untrusted. */
    val incoming: Flow<RadioMessage>

    /** Radios in Bluetooth reach, for as long as the flow is collected. */
    fun scan(): Flow<FoundRadio>

    /** Returns once connected or failed; [state] says which. */
    suspend fun connect(radio: FoundRadio)

    suspend fun disconnect()

    /** Sends one message to one radio and waits for that radio's acknowledgement. */
    suspend fun send(to: Long, bytes: ByteArray): SendResult
}

sealed interface RadioState {
    data object Disconnected : RadioState
    data object Connecting : RadioState
    data object Connected : RadioState
    data class Failed(val reason: String) : RadioState
}

data class FoundRadio(val name: String?, val address: String, val rssi: Int?)

data class OwnRadio(val id: Long, val name: String, val region: String?)

/** [hasKey] is false until this radio has learned the other radio's public key. */
data class RadioNode(val id: Long, val name: String, val hasKey: Boolean)

/** [encrypted] is true when the radio says the message was encrypted to this radio's own key. */
class RadioMessage(val from: Long, val bytes: ByteArray, val encrypted: Boolean)

sealed interface SendResult {
    data object Delivered : SendResult

    /**
     * [mayHaveLeft] is false only when the message surely never went out on the radio. One that
     * may have left may also have arrived, with only its acknowledgement missing.
     */
    data class Failed(
        val reason: SendFailureReason,
        val detail: String = "",
        val mayHaveLeft: Boolean = reason.isAfterSending,
    ) : SendResult
}

/** [isAfterSending] says whether the failure usually shows only once the message is on its way. */
enum class SendFailureReason(val isAfterSending: Boolean) {
    NOT_CONNECTED(false),

    /** The other radio's public key is not known yet, so nothing private can be sent to it. */
    KEY_UNKNOWN(false),
    NO_ACK(true),
    NO_ROUTE(true),
    TOO_LARGE(false),
    OTHER(true),
}

/** A radio id the way Meshtastic shows it, for example !a1b2c3d4. */
fun radioIdText(id: Long): String = "!" + String.format(Locale.ROOT, "%08x", id)
