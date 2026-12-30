package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** How far a payment to a watched address is, as this phone knows it. */
enum class PaymentStage {
    /** The exit says it is on its way. Nothing is checked, and it can still be taken back. */
    SEEN,

    /** The exit said it was on its way, and then that it is not there any more. */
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
}

/**
 * A payment that was told. Kept apart from the addresses watched now, which come and go: it is
 * never told twice, and its [address] is not given out again.
 */
data class ToldPayment(val wallet: String, val address: String, val scriptHash: String, val txid: String)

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
}

/** [isWanted] is null until the user was asked. */
data class PaymentWatchState(
    val isWanted: Boolean? = null,
    val addresses: List<WatchedAddress> = emptyList(),
    val contact: WatchContact = WatchContact.ASKING,
    val told: List<ToldPayment> = emptyList(),
) {
    /** Whether there is anything to wait for. */
    val isBusy: Boolean get() = isWanted == true && addresses.isNotEmpty()

    /** This, picked while [kept] could not be read, and what of [kept] it says nothing about. At most [most] addresses, the newest. */
    fun over(kept: PaymentWatchState, most: Int): PaymentWatchState {
        val wanted = isWanted ?: kept.isWanted
        val older = kept.addresses.filter { old -> addresses.none { it.network == old.network && it.scriptHash == old.scriptHash } }
        return copy(
            isWanted = wanted,
            addresses = if (isWanted == false) emptyList() else (older + addresses).takeLast(most),
            told = (kept.told + told).distinct(),
        )
    }

    /** What is kept across restarts. */
    fun stored(): String = JsonObject().apply {
        isWanted?.let { addProperty(WANTED, it) }
        add(ADDRESSES, JsonArray().apply { addresses.forEach { add(json(it)) } })
        add(TOLD, JsonArray().apply { told.forEach { add(json(it)) } })
    }.toString()

    companion object {
        private const val WANTED = "wanted"
        private const val ADDRESSES = "addresses"
        private const val TOLD = "told"

        private fun json(told: ToldPayment) = JsonObject().apply {
            addProperty("wallet", told.wallet)
            addProperty("address", told.address)
            addProperty("hash", told.scriptHash)
            addProperty("txid", told.txid)
        }

        private fun told(json: JsonObject) = ToldPayment(
            json.get("wallet").asString, json.get("address").asString, json.get("hash").asString,
            json.get("txid").asString.also { require(HASH_HEX.matches(it)) },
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
