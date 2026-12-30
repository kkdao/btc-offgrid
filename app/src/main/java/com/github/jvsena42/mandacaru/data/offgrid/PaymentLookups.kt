package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.FoundPayment
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentProof
import com.github.jvsena42.mandacaru.domain.offgrid.StrippedTx
import com.github.jvsena42.mandacaru.domain.offgrid.scriptHashOf
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Reads what an Esplora server such as mempool.space says about the payments to an address. */
@OptIn(ExperimentalStdlibApi::class)
object PaymentLookups {

    /** Where a transaction is: its block's [height], its [position] there and the hashes to the root. */
    class Place(val height: Int, val position: Int, val path: List<ByteArray>)

    /** One page of a server's list: its [payments], and the ids of all it holds, spends too. [bytes] is how long it was. */
    class Page(val payments: List<FoundPayment>, val txids: List<String>, val bytes: Int) {
        /** The fewest a server lists at a time, waiting ones counted: some list 25 and more, some 10. */
        val isLast: Boolean get() = txids.size < FEWEST_ON_A_PAGE
    }

    private const val FEWEST_ON_A_PAGE = 10
    private val HASH_HEX = Regex("[0-9a-f]{64}")

    /**
     * The payments in the answer to `/scripthash/:hash/txs`, or null when any of it can't be read.
     * What a payment is worth is what it pays to that script; one that pays it nothing only spends from it.
     */
    fun parse(body: String, scriptHash: ByteArray): Page? = runCatching {
        val all = JsonParser.parseString(body) as JsonArray
        val payments = all.map { it as JsonObject }.mapNotNull { tx ->
            val txid = tx.get("txid").asString
            require(HASH_HEX.matches(txid))
            val sats = (tx.get("vout") as JsonArray).map { it as JsonObject }
                .filter { scriptHashOf(it.get("scriptpubkey").asString.hexToByteArray()).contentEquals(scriptHash) }
                .sumOf { it.get("value").asLong }
            val height = if (isInBlock(tx)) (tx.get("status") as JsonObject).get("block_height").asInt else 0
            require(height in 0..OffgridMessage.Confirmation.MAX_HEIGHT)
            FoundPayment(txid, sats, height = height).takeIf { sats > 0 }
        }
        Page(payments, all.map { (it as JsonObject).get("txid").asString }, body.length)
    }.getOrNull()

    private fun isInBlock(tx: JsonObject): Boolean = (tx.get("status") as JsonObject).get("confirmed").asBoolean

    /** The answer to `/tx/:txid/merkle-proof`. */
    fun parsePlace(body: String): Place? = runCatching {
        val json = JsonParser.parseString(body) as JsonObject
        val path = (json.get("merkle") as JsonArray).map { it.asString.hexToByteArray().reversedArray() }
        val height = json.get("block_height").asInt
        require(height in 1..OffgridMessage.Confirmation.MAX_HEIGHT)
        Place(height, json.get("pos").asInt, path)
    }.getOrNull()

    /** A transaction's hex as bytes, without its witness. */
    fun strip(rawHex: String): ByteArray? = runCatching { StrippedTx.strip(rawHex.hexToByteArray()) }.getOrNull()

    /** The proof made of a [stripped] transaction, its [place] and the [headers] in hex, first its own block's. */
    fun proof(stripped: ByteArray, place: Place, headers: List<String>): ByteArray? = runCatching {
        PaymentProof.encode(PaymentProof.Parts(stripped, place.position, place.path, headers.map { it.hexToByteArray() }))
    }.getOrNull()
}
