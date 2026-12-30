package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** How far a payment to a watched address is, as this phone knows it. */
enum class PaymentStage {
    /** The exit says it is on its way. Nothing is checked, and it can still be taken back. */
    SEEN,

    /** It was on its way, and the server of the exit in use does not list it. It can still arrive. */
    GONE,

    /** The exit says it is in a block, but its transaction is too large to prove by radio. */
    TOO_LARGE,

    /** This phone checked the proof: it is in a block, with as many after it as its amount needs. */
    PROVED,
}

/** [blockSeconds] is the time of its block, 0 until it is proved. */
data class WatchedPayment(val txid: String, val sats: Long, val stage: PaymentStage, val blockSeconds: Long = 0)

/** An address of the wallet with the file key [wallet], watched since [sinceMs]. [scriptHash] is in hex. */
data class WatchedAddress(
    val wallet: String,
    val network: OffgridNetwork,
    val address: String,
    val scriptHash: String,
    val sinceMs: Long,
    val payments: List<WatchedPayment> = emptyList(),
) {
    /** Paid, as this phone checked itself. */
    val isPaid: Boolean get() = payments.any { it.stage == PaymentStage.PROVED }

    fun isSame(other: WatchedAddress) = network == other.network && scriptHash == other.scriptHash
}

/**
 * A payment this phone proved. Kept apart from the addresses watched now, which come and go: it is
 * told once, and its address is not given out again. [isTold] is false until the user was told:
 * a phone that dies before tells it at its next start.
 */
data class ToldPayment(
    val wallet: String,
    val network: OffgridNetwork,
    val address: String,
    val scriptHash: String,
    val txid: String,
    val sats: Long = 0,
    val blockSeconds: Long = 0,
    val isTold: Boolean = false,
) {
    /** Whatever wallet it is kept for: two wallets of one key have the same addresses. */
    fun isSame(other: ToldPayment) = network == other.network && scriptHash == other.scriptHash && txid == other.txid
}

/** Where the asking stands. */
enum class WatchContact {
    /** Not asked yet, or being asked now. */
    ASKING,
    NO_RADIO,
    NO_EXIT,

    /** The exit said it watches. */
    WATCHING,

    /** The exit did not answer: out of reach, off, or from before it knew the question. */
    NO_ANSWER,

    /** The exit has no bitcoin server for this network. */
    NO_SERVER,

    /** The exit's server lists too many payments, or gives no proof that holds. */
    UNABLE,

    /** Another exit is picked than the one the user said yes for. It hears no address before a new yes. */
    NEW_EXIT,

    /** The address is of another network than the one in use, so nobody is asked about it. */
    OTHER_NETWORK,

    /** The exit gets no answer from its server now, or used up its hour's data, and goes on trying. */
    SERVER_AWAY,

    /** Nothing was sent: this phone does not hold the key of the exit's radio, or it changed. */
    NO_KEY,

    /** This phone does not wait for the address. */
    NOT_WATCHED,
    ;

    /** Whether it says how the exit answered about one address, and not that nobody is asked at all. */
    val isAnswer: Boolean get() = isOfExit || this == NO_ANSWER || this == NO_KEY

    /** Whether the exit said it. */
    val isOfExit: Boolean get() = this == WATCHING || this == NO_SERVER || this == UNABLE || this == SERVER_AWAY
}

/**
 * [isWanted] is null until the user was asked. A yes counts for one [exit], in the form it is saved
 * in; null for the first one picked after it. [network] is the one that was asked about last.
 * [answers] holds what came of asking about each address, by its hash; [contact] is the worst of it.
 * For the screen only: with [isFull] one more unpaid address would push out the oldest, and with
 * [isUnsaved] this phone could not keep all of it, so it is forgotten once the app ends.
 */
data class PaymentWatchState(
    val isWanted: Boolean? = null,
    val addresses: List<WatchedAddress> = emptyList(),
    val contact: WatchContact = WatchContact.ASKING,
    val told: List<ToldPayment> = emptyList(),
    val exit: String? = null,
    val network: OffgridNetwork? = null,
    val isFull: Boolean = false,
    val answers: Map<String, WatchContact> = emptyMap(),
    val isUnsaved: Boolean = false,
) {
    /** Where the asking stands for [address]. */
    fun contactFor(address: WatchedAddress?): WatchContact = when {
        // The yes was just given, and the address comes right after it.
        address == null -> if (contact == WatchContact.ASKING) contact else WatchContact.NOT_WATCHED
        network != null && address.network != network -> WatchContact.OTHER_NETWORK
        contact.isAnswer || contact == WatchContact.ASKING -> answers[address.scriptHash] ?: contact
        else -> contact
    }

    /** The payments told that no address of the list shows any more, the newest first. */
    val earlier: List<WatchedPayment>
        get() = told.filter { t -> addresses.none { a -> a.scriptHash == t.scriptHash && a.payments.any { it.txid == t.txid } } }
            .map { WatchedPayment(it.txid, it.sats, PaymentStage.PROVED, it.blockSeconds) }.sortedByDescending { it.blockSeconds }

    /** With what the exit said of the addresses whose hash is in [hashes]. */
    fun answered(hashes: Collection<String>, heard: WatchContact): PaymentWatchState {
        val listed = addresses.map { it.scriptHash }
        val now = answers.filterKeys { it in listed } + hashes.associateWith { heard }
        return copy(answers = now, contact = if (contact.isAnswer) worst(now.values) else contact)
    }

    /** Whether there is anything to wait for. */
    val isBusy: Boolean get() = isWanted == true && addresses.isNotEmpty()

    /** This, picked while [kept] could not be read, and what of [kept] it says nothing about. At most [most] addresses. */
    fun over(kept: PaymentWatchState, most: Int): PaymentWatchState {
        val again = addresses.map { new -> kept.addresses.firstOrNull { it.isSame(new) }?.copy(sinceMs = new.sinceMs) ?: new }
        val older = kept.addresses.filter { old -> addresses.none { it.isSame(old) } }
        val all = if (isWanted == false) emptyList() else older + again
        // Too many: those that are paid go first, then the oldest.
        val leave = all.sortedWith(compareBy({ !it.isPaid }, { it.sinceMs })).take(maxOf(all.size - most, 0))
        return copy(
            isWanted = isWanted ?: kept.isWanted,
            addresses = all - leave.toSet(),
            told = kept.told + told.filter { new -> kept.told.none { it.isSame(new) } },
            exit = if (isWanted == null) kept.exit else exit,
        )
    }

    /** What is kept across restarts. */
    fun stored(): String = JsonObject().apply {
        isWanted?.let { addProperty(WANTED, it) }
        exit?.let { addProperty(EXIT, it) }
        add(ADDRESSES, JsonArray().apply { addresses.forEach { add(json(it)) } })
        add(TOLD, JsonArray().apply { told.forEach { add(json(it)) } })
    }.toString()

    companion object {
        /** What to say of several addresses at once. */
        fun worst(answers: Collection<WatchContact>): WatchContact = listOf(
            WatchContact.NO_RADIO, WatchContact.NO_KEY, WatchContact.NO_ANSWER,
            WatchContact.NO_SERVER, WatchContact.SERVER_AWAY, WatchContact.UNABLE,
        ).firstOrNull { it in answers } ?: WatchContact.WATCHING

        private const val WANTED = "wanted"
        private const val ADDRESSES = "addresses"
        private const val TOLD = "told"
        private const val EXIT = "exit"

        private fun json(told: ToldPayment) = JsonObject().apply {
            addProperty("wallet", told.wallet)
            addProperty("network", told.network.name)
            addProperty("address", told.address)
            addProperty("hash", told.scriptHash)
            addProperty("txid", told.txid)
            addProperty("sats", told.sats)
            addProperty("time", told.blockSeconds)
            addProperty("isTold", told.isTold)
        }

        private fun told(json: JsonObject) = ToldPayment(
            json.get("wallet").asString, checkNotNull(OffgridNetwork.fromName(json.get("network").asString)),
            json.get("address").asString, json.get("hash").asString,
            json.get("txid").asString.also { require(HASH_HEX.matches(it)) },
            json.get("sats").asLong, json.get("time").asLong, json.get("isTold").asBoolean,
        )

        private fun json(address: WatchedAddress) = JsonObject().apply {
            addProperty("wallet", address.wallet)
            addProperty("network", address.network.name)
            addProperty("address", address.address)
            addProperty("hash", address.scriptHash)
            addProperty("since", address.sinceMs)
            add("payments", JsonArray().apply { address.payments.forEach { add(json(it)) } })
        }

        private fun json(payment: WatchedPayment) = JsonObject().apply {
            addProperty("txid", payment.txid)
            addProperty("sats", payment.sats)
            addProperty("stage", payment.stage.name)
            addProperty("time", payment.blockSeconds)
        }

        /** Reads what [stored] wrote. An entry that can't be read is left out. */
        fun read(text: String): PaymentWatchState = runCatching {
            val json = JsonParser.parseString(text) as JsonObject
            PaymentWatchState(
                isWanted = json.get(WANTED)?.asBoolean,
                exit = json.get(EXIT)?.asString,
                addresses = (json.get(ADDRESSES) as? JsonArray).orEmpty().mapNotNull { runCatching { address(it as JsonObject) }.getOrNull() },
                told = (json.get(TOLD) as? JsonArray).orEmpty().mapNotNull { runCatching { told(it as JsonObject) }.getOrNull() },
            )
        }.getOrDefault(PaymentWatchState())

        private fun JsonArray?.orEmpty(): Iterable<com.google.gson.JsonElement> = this ?: emptyList()

        private fun address(json: JsonObject) = WatchedAddress(
            wallet = json.get("wallet").asString,
            network = checkNotNull(OffgridNetwork.fromName(json.get("network").asString)),
            address = json.get("address").asString,
            scriptHash = json.get("hash").asString.also { require(HASH_HEX.matches(it)) },
            sinceMs = json.get("since").asLong,
            payments = (json.get("payments") as JsonArray).map { payment(it as JsonObject) },
        )

        private fun payment(json: JsonObject) = WatchedPayment(
            txid = json.get("txid").asString.also { require(HASH_HEX.matches(it)) },
            sats = json.get("sats").asLong,
            stage = PaymentStage.valueOf(json.get("stage").asString),
            blockSeconds = json.get("time").asLong,
        )

        private val HASH_HEX = Regex("[0-9a-f]{64}")
    }
}
