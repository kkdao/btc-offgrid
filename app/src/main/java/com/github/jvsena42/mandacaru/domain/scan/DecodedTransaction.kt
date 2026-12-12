package com.github.jvsena42.mandacaru.domain.scan

enum class PayloadType { PSBT, TRANSACTION }

enum class ScanTransport { SINGLE, UR, BBQR }

data class DecodedTransaction(
    val rawHex: String,
    val txid: String,
    val inputCount: Int,
    val outputCount: Int,
    val totalOutSats: Long,
    val feeSats: Long?,
    val feeRateSatVb: Double?,
    val vsize: Long,
    val weight: Long,
    val payloadType: PayloadType,
    val transport: ScanTransport,
    /** Every output in order, for the person to compare with their signer before sending. */
    val outputs: List<DecodedOutput> = emptyList(),
    /** Built on this phone and checked against that build: its fee and signatures too. */
    val isBuiltHere: Boolean = false,
    /** The coins it spends, as "txid:output". */
    val coins: List<String> = emptyList(),
)

/** One output: [address] is empty until [withAddresses] names it for a network. */
data class DecodedOutput(
    val scriptHex: String,
    val sats: Long,
    val address: String = "",
    /** Back to the wallet that built it. Known only for a transaction built on this phone. */
    val isOwn: Boolean = false,
)
