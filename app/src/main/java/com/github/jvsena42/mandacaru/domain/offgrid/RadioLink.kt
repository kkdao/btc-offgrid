package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom
import java.util.Locale

/**
 * A radio that carries small private messages between two phones. The rest of the app talks
 * to this interface only, never to a radio library.
 *
 * It has one kind of [RadioId], and knows no radio with an id of the other kind.
 */
interface RadioLink {
    val state: StateFlow<RadioState>

    /** The connected radio, null while there is none. */
    val ownRadio: StateFlow<OwnRadio?>

    /** The other radios the connected radio has heard. */
    val nodes: StateFlow<List<RadioNode>>

    /** Messages addressed to this radio on the btc-offgrid port. Everything in them is untrusted. */
    val incoming: Flow<RadioMessage>

    /**
     * What a sender hears from its exit: [incoming], without any message encrypted with another
     * key than the one kept for the radio it names as its own.
     */
    val incomingFromExit: Flow<RadioMessage> get() = incoming

    /**
     * What makes the stamps for the asks a sender sends over this link, see [Stamps]. Null for
     * a link whose asks carry none, which no exit that asks for stamps answers.
     */
    val stamper: Stamper? get() = null

    /**
     * Whether an exit on this link may be from before stamps, and so answer only a plain ask.
     * With false, none follows a stamped ask that stays unanswered.
     */
    val mayHaveOldExits: Boolean get() = true

    /**
     * How long an exit's fee rates can take to come once its status was heard. Longer on a link
     * where an exit sends them only when each answer before them is confirmed or given up.
     */
    val feeRatesWaitMs: Long get() = OffgridSender.FEE_RATES_WAIT_MS

    /** Direct text messages to this radio, as any Meshtastic app sends them. None by default. */
    val incomingText: Flow<RadioMessage> get() = emptyFlow()

    /** Sends [text] as a direct text message to [to], encrypted to its key. Not by default. */
    suspend fun sendText(to: RadioId, text: String): SendResult = SendResult.Failed(SendFailureReason.OTHER, "no text messages")

    /** Radios in Bluetooth reach, for as long as the flow is collected. */
    fun scan(): Flow<FoundRadio>

    /** Returns once connected or failed; [state] says which. */
    suspend fun connect(radio: FoundRadio)

    suspend fun disconnect()

    /**
     * Sends one message to an exit and waits for that radio's acknowledgement. Nothing goes to a
     * radio whose key is not the one kept for it.
     */
    suspend fun send(to: RadioId, bytes: ByteArray): SendResult

    /** Answers a radio that wrote to this phone as its exit, whatever its key: an exit answers whoever wrote. */
    suspend fun answer(to: RadioId, bytes: ByteArray): SendResult = send(to, bytes)

    /**
     * Asks the radio [radioId] to pair over Bluetooth with [code] from now on. Nothing is sent
     * unless that radio is the one connected. Not by default.
     */
    suspend fun setPairingCode(radioId: RadioId, code: Int): RadioSettingResult = RadioSettingResult.NOT_SENT

    /** The regions a radio can be set to, by name, for example JP or EU_868. None by default. */
    val regions: List<String> get() = emptyList()

    /**
     * Asks the radio [radioId] to use [region], one of [regions], from now on. Nothing is sent
     * unless that radio is the one connected. Not by default.
     */
    suspend fun setRegion(radioId: RadioId, region: String): RadioSettingResult = RadioSettingResult.NOT_SENT

    /**
     * Reads the name of the radio [radioId] from the radio itself and, only when it reads [from],
     * writes [to] in its place, with nothing else about the radio changed. A radio restarts after
     * its name changed. Nothing is sent unless that radio is the one connected. [isStillWanted]
     * is asked only once the radio, still the one connected, gave the name [from], with nothing
     * waited for between that and the write: a no then gives [RadioNameResult.Dropped]. When
     * the radio is gone, gives no name or gives another one, it is not asked. By default no
     * radio is renamed.
     */
    suspend fun rename(radioId: RadioId, from: String, to: String, isStillWanted: () -> Boolean): RadioNameResult =
        RadioNameResult.NotSent
}

/** How a write of one radio setting ended. */
enum class RadioSettingResult {
    /**
     * Sent, and the library reported no failure. That is not proof: it also reports success
     * when the link drops right after the write. Only the radio's own settings, read again on
     * its next connection, show what it uses.
     */
    SENT,

    /** Nothing was sent: that radio was not the one connected, or its settings could not be read. */
    NOT_SENT,

    /** The radio did not confirm: it may use the old setting or the new one. */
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

/** The [OwnRadio.region] of a radio with no region set; such a radio does not send. */
const val REGION_UNSET = "UNSET"

/**
 * [region] is null until the radio's settings have arrived. [pairing] and [nameRead] come from
 * the radio's own answers on this connection, never from what the app wrote. [name] is the
 * library's copy, which also takes in a write the radio never confirmed.
 */
data class OwnRadio(
    val id: RadioId,
    val name: String,
    val region: String?,
    val pairing: Pairing = Pairing.NOT_REPORTED,
    val battery: RadioBattery? = null,
    /**
     * The name the radio itself gave when asked on this connection, cleaned. Null when it gave
     * none, or after a write of the name, until the next connection reads it again.
     */
    val nameRead: String? = null,
    /**
     * The asking for [nameRead] on this connection is over. False while the answer is still out,
     * and after a write of the name: nothing is known about the name then, which is not the
     * same as a radio that was asked and gave none.
     */
    val isNameAnswered: Boolean = false,
    /** The kind of radio, for example "T-Echo". Null when it did not say one this app knows. */
    val model: String? = null,
    /** The version of the firmware on it, as it said it. */
    val firmware: String? = null,
    /** The one frequency it sends on, when the phone sets it. Null when only the band is known. */
    val frequencyHz: Int? = null,
)

/**
 * The radio's own battery reading. The radio works [percent] out from [volts] alone, so it
 * reads high right after charging. A [percent] above 100 is the radio's way of saying it is
 * charging or has no battery.
 */
data class RadioBattery(val percent: Int?, val volts: Float?) {
    val isOnPower: Boolean get() = percent != null && percent > FULL_PERCENT
    val isLow: Boolean get() = percent != null && percent <= LOW_PERCENT

    /** For example "62% (3.80 V)", "charging or no battery (4.21 V)" or "3.80 V". */
    fun text(): String {
        val level = when {
            percent == null -> null
            isOnPower -> "charging or no battery"
            else -> "$percent%"
        }
        val voltage = volts?.let { String.format(Locale.ROOT, "%.2f V", it) }
        return if (level != null && voltage != null) "$level ($voltage)" else level ?: voltage.orEmpty()
    }

    private companion object {
        const val FULL_PERCENT = 100
        const val LOW_PERCENT = 20
    }
}

/** What a radio's name ends in when its owner named it as an exit, for any sender to find. */
const val EXIT_NAME_TAG = " btc exit"

private val BIDI_CONTROLS = setOf('\u061C', '\u200E', '\u200F') + ('\u202A'..'\u202E') + ('\u2066'..'\u2069')

/** The two line breaks that are not control characters. */
private val LINE_BREAKS = setOf('\u2028', '\u2029')

/** Letters that draw as a blank: the Hangul fillers and the empty braille cell. */
private val BLANK_LETTERS = setOf(0x115F, 0x1160, 0x3164, 0xFFA0, 0x2800)

/**
 * Format characters, non spacing marks and enclosing marks, the variation selectors among them.
 * A name of these alone, with no character for a mark to sit on, counts as no name.
 */
private val BARE_MARKS = setOf(Character.FORMAT.toInt(), Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt())

/** A space of any kind, a format character or bare mark (also one above U+FFFF) or a blank letter. */
private fun isBlank(codePoint: Int): Boolean =
    Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) ||
        Character.getType(codePoint) in BARE_MARKS || codePoint in BLANK_LETTERS

/**
 * A name a radio gave for itself, safe to show on one line and to log: a control character or
 * line break becomes a space, and the characters that turn the reading direction are left out.
 * Null when the name is only spaces, format characters, non spacing or enclosing marks and the
 * blank letters listed above, so the caller shows the radio's id or address in its place.
 * A name of other characters that a font happens to draw as nothing is not caught.
 */
fun cleanRadioName(raw: String?): String? =
    raw?.filterNot { it in BIDI_CONTROLS }
        ?.map { if (it.isISOControl() || it in LINE_BREAKS) ' ' else it }
        ?.joinToString("")
        ?.trim()
        ?.takeIf { name -> name.codePoints().anyMatch { !isBlank(it) } }

/**
 * [hasKey] is false until this radio has learned the other radio's public key. [lastHeard] is
 * when this radio last heard it, in seconds since 1970, by this radio's clock; null when unknown.
 */
data class RadioNode(
    val id: RadioId,
    val name: String,
    val hasKey: Boolean,
    val lastHeard: Long? = null,
    /** The public key as hex, "" while [hasKey] is false. */
    val key: String = "",
) {

    /**
     * Whether the radio's name says it is an exit. A name is whatever its owner typed, so this is
     * the radio's claim and nothing more.
     */
    val isNamedExit: Boolean get() = ExitName.isTagged(name)

    /** When it was last heard, or null when unknown or too far ahead of [nowSeconds] to trust. */
    fun heardAt(nowSeconds: Long): Long? = lastHeard?.takeIf { nowSeconds - it >= -CLOCK_SLACK_SECONDS }

    /** For example "heard 5 min ago"; null when the time is unknown or ahead of [nowSeconds]. */
    fun heardText(nowSeconds: Long): String? {
        val ago = heardAt(nowSeconds)?.let { nowSeconds - it } ?: return null
        return when {
            ago < MINUTE -> "heard just now"
            ago < HOUR -> "heard ${ago / MINUTE} min ago"
            ago < DAY -> "heard ${ago / HOUR} h ago"
            else -> "heard ${ago / DAY} d ago"
        }
    }

    private companion object {
        const val MINUTE = 60L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR

        /** The radio's clock and the phone's may differ a little. */
        const val CLOCK_SLACK_SECONDS = 5 * MINUTE
    }
}

/**
 * The radios to list: newest first, without those last heard more than a day before [nowSeconds].
 * The radio [keepId] (the picked exit) always stays, and so does a radio whose time is unknown,
 * since a radio without a set clock reports no times at all. A time far ahead of the phone's
 * counts as unknown, so a wrong clock cannot put a radio at the top.
 */
fun List<RadioNode>.recentFirst(nowSeconds: Long, keepId: RadioId?): List<RadioNode> =
    filter { node ->
        val heard = node.heardAt(nowSeconds)
        node.id == keepId || heard == null || nowSeconds - heard <= RECENT_SECONDS
    }.sortedWith(compareByDescending<RadioNode, Long?>(nullsFirst()) { it.heardAt(nowSeconds) })

/** How long a radio stays in the lists after it was last heard: one day. */
const val RECENT_SECONDS = 24 * 60 * 60L

/**
 * [encrypted] is true when the radio says the message was encrypted to this radio's own key, and
 * [key] is then the sender's public key it used, as hex; "" when the radio doesn't say.
 */
class RadioMessage(val from: RadioId, val bytes: ByteArray, val encrypted: Boolean, val key: String = "")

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

    /** The exit radio's key is not the one it had before: nothing goes to it until the user says so. */
    KEY_CHANGED(false),

    /** This phone could not read or keep the key it holds for the exit, so nothing was sent. */
    KEY_UNREADABLE(false),
    NO_ACK(true),
    NO_ROUTE(true),
    TOO_LARGE(false),
    OTHER(true),
}

/** A radio id as shown and logged, for example !a1b2c3d4. */
fun radioIdText(id: RadioId): String = id.toString()
