package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom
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

    /**
     * Asks the radio [radioId] to pair over Bluetooth with [code] from now on. Nothing is sent
     * unless that radio is the one connected.
     */
    suspend fun setPairingCode(radioId: Long, code: Int): PairingCodeResult
}

enum class PairingCodeResult {
    /**
     * Sent, and the library reported no failure. That is not proof: it also reports success
     * when the link drops right after the write. Only a later read of the radio's own settings
     * ([OwnRadio.newCode]) shows the code was taken.
     */
    SENT,

    /** Nothing was sent: that radio was not the one connected, or its settings could not be read. */
    NOT_SENT,

    /** The radio did not confirm: it may pair with the old setting or the new code. */
    NOT_CONFIRMED,
}

/** How a radio pairs over Bluetooth, as it last reported. */
enum class Pairing {
    NOT_REPORTED,
    NO_CODE,
    DEFAULT_CODE,
    OWN_CODE,
    RANDOM_CODE,
    ;

    /** Anyone near can pair with it while its phone is not connected. */
    val isEasy: Boolean get() = this == NO_CODE || this == DEFAULT_CODE
}

/** The code a Meshtastic radio with no screen pairs with until it is changed. */
const val DEFAULT_PAIRING_CODE = 123456

private const val PAIRING_CODE_MIN = 100_000
private const val PAIRING_CODE_SPAN = 900_000

/** A random six digit pairing code that is never [DEFAULT_PAIRING_CODE]. */
fun randomPairingCode(random: SecureRandom = SecureRandom()): Int =
    generateSequence { PAIRING_CODE_MIN + random.nextInt(PAIRING_CODE_SPAN) }.first { it != DEFAULT_PAIRING_CODE }

sealed interface RadioState {
    data object Disconnected : RadioState
    data object Connecting : RadioState
    data object Connected : RadioState
    data class Failed(val reason: String) : RadioState
}

data class FoundRadio(val name: String?, val address: String, val rssi: Int?)

/**
 * [pairing] and [newCode] come from the radio's own answer on this connection, never from what
 * the app wrote.
 */
data class OwnRadio(
    val id: Long,
    val name: String,
    val region: String?,
    val pairing: Pairing = Pairing.NOT_REPORTED,
    val newCode: NewCode = NewCode.NONE,
)

/** Whether the radio took the pairing code this app sent it. */
enum class NewCode {
    /** No code was sent to this radio. */
    NONE,

    /** A code was sent, and the radio's settings have not been read on this connection. */
    NOT_READ,

    /** The radio's own settings show exactly the code sent. */
    TAKEN,

    /** The radio's own settings show something else. */
    NOT_TAKEN,
}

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
