package com.github.jvsena42.mandacaru.domain.scan

import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.UREncoder
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.UROutputDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DescriptorQrScannerTest {

    private val scanner = DefaultDescriptorQrScanner()

    @Test
    fun `single-frame raw descriptor completes`() {
        val descriptor = "wpkh([abcd1234/84h/0h/0h]$XPUB/<0;1>/*)"

        val state = scanner.ingest(descriptor)

        assertTrue(state is DescriptorScanState.Complete)
        assertEquals(descriptor, (state as DescriptorScanState.Complete).descriptor)
    }

    @Test
    fun `a signer's public key QR completes as its single-key wallet`() {
        val state = scanner.ingest("[73c5da0a/84h/1h/0h]${WalletFixtures.XPUB_84}")

        assertEquals(
            DescriptorScanState.Complete("wpkh([73c5da0a/84h/1h/0h]${WalletFixtures.XPUB_84}/<0;1>/*)"),
            state,
        )
    }

    @Test
    fun `a signer's public key QR whose path isn't the key's says why`() {
        val state = scanner.ingest("[73c5da0a/84h/1h/5h]${WalletFixtures.XPUB_84}")

        assertTrue((state as DescriptorScanState.Error).reason.contains("doesn't match the key"))
    }

    @Test
    fun `single-frame bare extended key completes`() {
        val state = scanner.ingest(XPUB)

        assertTrue(state is DescriptorScanState.Complete)
        assertEquals(XPUB, (state as DescriptorScanState.Complete).descriptor)
    }

    @Test
    fun `single-frame JSON export completes with the descriptor`() {
        val state = scanner.ingest("""{"descriptor":"wpkh($XPUB/<0;1>/*)"}""")

        assertTrue(state is DescriptorScanState.Complete)
        assertEquals("wpkh($XPUB/<0;1>/*)", (state as DescriptorScanState.Complete).descriptor)
    }

    @Test
    fun `blank input is idle`() {
        assertTrue(scanner.ingest("   ") is DescriptorScanState.Idle)
    }

    @Test
    fun `garbage frame returns an error`() {
        assertTrue(scanner.ingest("definitely not a descriptor") is DescriptorScanState.Error)
    }

    @Test
    fun `bluewallet coordination file over ur bytes assembles a multisig descriptor`() {
        val ur = UR.fromBytes(BLUEWALLET_FILE.toByteArray())

        val descriptor = drainToComplete(UREncoder.encode(ur))

        assertTrue(descriptor.startsWith("wsh(sortedmulti(2,"))
    }

    @Test
    fun `bluewallet coordination file over bbqr assembles a multisig descriptor`() {
        val hex = BLUEWALLET_FILE.toByteArray().joinToString("") { "%02X".format(it) }
        // B$ + encoding H (hex) + file type U (unicode) + total 01 + index 00 + payload
        val part = "B\$HU0100$hex"

        val state = scanner.ingest(part)

        assertTrue(state is DescriptorScanState.Complete)
        assertTrue((state as DescriptorScanState.Complete).descriptor.startsWith("wsh(sortedmulti(2,"))
    }

    @Test
    fun `ur output-descriptor completes with its source`() {
        val source = "wpkh([abcd1234/84h/0h/0h]$XPUB/<0;1>/*)"
        val ur = UROutputDescriptor(source).toUR()

        val descriptor = drainToComplete(UREncoder.encode(ur))

        assertEquals(source, descriptor)
    }

    @Test
    fun `legacy crypto-output ur returns a graceful error`() {
        val key = ByteArray(33) { 0x02 }
        val chainCode = ByteArray(32) { 0x01 }
        val cryptoOutput = CryptoOutput(
            listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH),
            CryptoHDKey(key, chainCode),
        )

        val state = scanner.ingest(UREncoder.encode(cryptoOutput.toUR()))

        assertTrue(state is DescriptorScanState.Error)
    }

    // Sparrow's descriptor QR for a single key wallet: a crypto-output with the account key, its
    // fingerprint, path and network, as SettingsController.getUROutputDescriptor makes it.
    private fun sparrowOutput(
        tpub: String = WalletFixtures.XPUB_84,
        scripts: List<ScriptExpression> = listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH),
        private: Boolean = false,
    ): CryptoOutput {
        val raw = base58(tpub)
        val origin = CryptoKeypath(
            listOf(IndexPathComponent(84, true), IndexPathComponent(1, true), IndexPathComponent(0, true)),
            byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a),
        )
        val key = CryptoHDKey(
            false, raw.copyOfRange(45, 78), raw.copyOfRange(13, 45),
            CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET), origin, null,
            raw.copyOfRange(5, 9),
        )
        val hd = if (private) {
            CryptoHDKey(true, ByteArray(33) { 1 }, raw.copyOfRange(13, 45), null, origin, null, raw.copyOfRange(5, 9))
        } else {
            key
        }
        return CryptoOutput(scripts, hd)
    }

    // Base58Check payload (no checksum) of an extended key.
    private fun base58(text: String): ByteArray {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var n = java.math.BigInteger.ZERO
        text.forEach { n = n * java.math.BigInteger.valueOf(58) + java.math.BigInteger.valueOf(alphabet.indexOf(it).toLong()) }
        val bytes = n.toByteArray().let { if (it.size > 82) it.copyOfRange(it.size - 82, it.size) else it }
        return bytes.copyOfRange(0, 78)
    }

    @Test
    fun `sparrow's crypto-output descriptor QR completes with the wallet's descriptor`() {
        val state = scanner.ingest(UREncoder.encode(sparrowOutput().toUR()))

        assertEquals(
            DescriptorScanState.Complete("wpkh([73c5da0a/84h/1h/0h]${WalletFixtures.XPUB_84}/<0;1>/*)"),
            state,
        )
    }

    @Test
    fun `a nested segwit crypto-output keeps both script wrappers`() {
        val scripts = listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH)

        val state = scanner.ingest(UREncoder.encode(sparrowOutput(scripts = scripts).toUR()))

        assertEquals(
            DescriptorScanState.Complete("sh(wpkh([73c5da0a/84h/1h/0h]${WalletFixtures.XPUB_84}/<0;1>/*))"),
            state,
        )
    }

    @Test
    fun `a crypto-output with a private key is refused`() {
        val state = scanner.ingest(UREncoder.encode(sparrowOutput(private = true).toUR()))

        assertTrue(state is DescriptorScanState.Error)
    }

    // A crypto-output of the test account key with each field as given.
    private fun accountOutput(
        key: ByteArray = base58(WalletFixtures.XPUB_84).copyOfRange(45, 78),
        coin: CryptoCoinInfo? = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
        origin: CryptoKeypath = CryptoKeypath(
            listOf(IndexPathComponent(84, true), IndexPathComponent(1, true), IndexPathComponent(0, true)),
            byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a),
        ),
        children: CryptoKeypath? = null,
        parent: ByteArray? = base58(WalletFixtures.XPUB_84).copyOfRange(5, 9),
    ): String {
        val raw = base58(WalletFixtures.XPUB_84)
        val hd = CryptoHDKey(false, key, raw.copyOfRange(13, 45), coin, origin, children, parent)
        val state = scanner.ingest(UREncoder.encode(CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), hd).toUR()))
        return (state as? DescriptorScanState.Complete)?.descriptor ?: "refused"
    }

    @Test
    fun `a key one step below the master with no parent fingerprint takes the master's`() {
        val origin = CryptoKeypath(listOf(IndexPathComponent(84, true)), byteArrayOf(0x73, 0xc5.toByte(), 0xda.toByte(), 0x0a))

        val descriptor = accountOutput(origin = origin, parent = null)

        val xpub = Regex("\\](tpub\\w+)/").find(descriptor)!!.groupValues[1]
        val raw = base58(xpub)
        assertEquals(1, raw[4].toInt())
        assertEquals("73c5da0a", raw.copyOfRange(5, 9).joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `a one-step origin deeper down takes its source fingerprint as the parent's`() {
        val origin = CryptoKeypath(listOf(IndexPathComponent(0, true)), byteArrayOf(0x11, 0x22, 0x33, 0x44), 3)

        val descriptor = accountOutput(origin = origin, parent = null)

        val raw = base58(Regex("\\](tpub\\w+)/").find(descriptor)!!.groupValues[1])
        assertEquals(3, raw[4].toInt())
        assertEquals("11223344", raw.copyOfRange(5, 9).joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `a key that isn't a compressed public key is refused`() {
        val privateLooking = ByteArray(33).also { it[1] = 1 }
        val real = base58(WalletFixtures.XPUB_84).copyOfRange(45, 78)
        // The right prefix with an x that has no point on the curve (x = 5), and one past the field.
        val offCurve = ByteArray(33).also { it[0] = 2; it[32] = 5 }
        val tooBig = ByteArray(33) { 0xff.toByte() }.also { it[0] = 2 }

        assertEquals("refused", accountOutput(key = privateLooking))
        assertEquals("refused", accountOutput(key = offCurve))
        assertEquals("refused", accountOutput(key = tooBig))
        // The same key with the other prefix is still a point: the check is on x, not on the bytes.
        assertTrue(accountOutput(key = real.copyOf().also { it[0] = (5 - it[0]).toByte() }) != "refused")
    }

    @Test
    fun `a key for another coin or network is refused`() {
        assertEquals("refused", accountOutput(coin = CryptoCoinInfo(CryptoCoinInfo.Type.ETHEREUM, CryptoCoinInfo.Network.MAINNET)))
        // A network number this app doesn't know, which hummingbird reads as none.
        assertEquals("refused", accountOutput(coin = CryptoCoinInfo(0, 7)))
        assertEquals("refused", accountOutput(coin = CryptoCoinInfo(9, 0)))
    }

    @Test
    fun `an empty children path counts as none`() {
        val descriptor = accountOutput(children = CryptoKeypath(emptyList(), null))

        assertEquals("wpkh([73c5da0a/84h/1h/0h]${WalletFixtures.XPUB_84}/<0;1>/*)", descriptor)
    }

    @Test
    fun `reset clears partial ur state`() {
        val ur = UR.fromBytes(ByteArray(180) { it.toByte() })
        val encoder = UREncoder(ur, FRAGMENT_LEN, MIN_FRAGMENT_LEN, 0L)
        scanner.ingest(encoder.nextPart())

        scanner.reset()

        val state = scanner.ingest("wpkh($XPUB/<0;1>/*)")
        assertTrue(state is DescriptorScanState.Complete)
    }

    private fun drainToComplete(singlePart: String): String {
        var state: DescriptorScanState = scanner.ingest(singlePart)
        assertTrue("expected completion, got $state", state is DescriptorScanState.Complete)
        return (state as DescriptorScanState.Complete).descriptor
    }

    private companion object {
        const val FRAGMENT_LEN = 30
        const val MIN_FRAGMENT_LEN = 10
        const val XPUB = "xpub6BosfCnifzxcFwrSzQiqu2DBVTshkCXacvNsWGYJVVhhawA7d4R5WSWGFNbi8Aw6ZRc1brxMyWMzG3DSSSSoekkudhUd9yLb6qx39T9nMdj"
        const val ZPUB1 = "Zpub72NVPmrzYKbwP7Q4bnm59GjzZCCrqoCAmR4yzKbcdHHsKKMUtn8UqggU6VUMgRTqcAubyQ9bn3Tb9n4LB4RnPiEnCqysjCSZY2MCWUMfNsx"
        const val ZPUB2 = "Zpub72NVPmrzYKbwP7Q4bnm59GjzZCCrqoCAmR4yzKbcdHHsKKMUtn8UqggU6VUMgRTqcAubyQ9bn3Tb9n4LB4RnPiEnCqysjCSZY2MCWPY9XYe"

        val BLUEWALLET_FILE = """
            # BlueWallet Multisig setup file
            Name: Test Vault
            Policy: 2 of 2
            Derivation: m/48'/0'/0'/2'
            Format: P2WSH

            ABCD1234: $ZPUB1
            DEAD5678: $ZPUB2
        """.trimIndent()
    }
}
