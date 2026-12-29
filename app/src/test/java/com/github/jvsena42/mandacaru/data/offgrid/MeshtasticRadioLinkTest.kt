package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.DEFAULT_PAIRING_CODE
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNameResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.REGION_UNSET
import com.github.jvsena42.mandacaru.domain.offgrid.RadioRegions
import com.github.jvsena42.mandacaru.domain.offgrid.RadioBattery
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.meshtastic.proto.Config.BluetoothConfig
import org.meshtastic.proto.Config.LoRaConfig
import org.meshtastic.proto.Config.LoRaConfig.RegionCode
import org.meshtastic.proto.Data
import org.meshtastic.proto.DeviceMetrics
import org.meshtastic.proto.HardwareModel
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.Routing
import org.meshtastic.sdk.AdminResult
import org.meshtastic.sdk.MeshEvent
import org.meshtastic.sdk.MessageId
import org.meshtastic.sdk.NodeId
import org.meshtastic.sdk.SendFailure
import kotlin.time.Duration.Companion.seconds

/** Which radio packets are handed to the app. The Bluetooth side needs a real radio to test. */
@OptIn(ExperimentalCoroutinesApi::class)
class MeshtasticRadioLinkTest {

    private val exitId = mesh(0x0BADF00DL)
    private val own = 0xA1B2C3D4.toInt()
    private val other = 0x0BADF00D
    private val payload = byteArrayOf(1, 2, 3)

    @Test
    fun `a direct text message is handed on as text only, and private ones never as text`() {
        assertEquals(null, MeshtasticRadioLink.toRadioMessage(packet(port = PortNum.TEXT_MESSAGE_APP), own))
        assertTrue(MeshtasticRadioLink.toTextMessage(packet(port = PortNum.TEXT_MESSAGE_APP), own)!!.encrypted)
        assertEquals(null, MeshtasticRadioLink.toTextMessage(packet(), own))
        assertEquals(null, MeshtasticRadioLink.toTextMessage(packet(port = PortNum.TEXT_MESSAGE_APP, to = other), own))
    }

    @Test
    fun `nothing goes to a radio with no key, another key than before, or a saved key that can't be read`() = runTest {
        val key = ByteArray(32) { 7 }.toByteString()
        val asked = mutableListOf<Pair<RadioId, String>>()
        suspend fun refusal(answer: KeyCheck, with: okio.ByteString? = key) =
            MeshtasticRadioLink.keyRefusal(exitId, with) { id, hex -> asked += id to hex; answer }

        assertNull(refusal(KeyCheck.OK))
        assertEquals(listOf(exitId to "07".repeat(32)), asked)
        assertEquals(SendFailureReason.KEY_UNKNOWN, refusal(KeyCheck.OK, with = null)!!.reason)
        assertEquals(SendFailureReason.KEY_UNKNOWN, refusal(KeyCheck.OK, with = ByteArray(31).toByteString())!!.reason)
        listOf(KeyCheck.CHANGED to SendFailureReason.KEY_CHANGED, KeyCheck.UNREADABLE to SendFailureReason.KEY_UNREADABLE).forEach { (found, why) ->
            val refused = refusal(found)!!
            assertEquals(why, refused.reason)
            assertFalse("nothing left the phone", refused.mayHaveLeft)
        }
    }

    @Test
    fun `a message names the key the radio decrypted it with, and one by another key than the kept one isn't the exit's`() {
        val key = ByteArray(32) { 7 }.toByteString()
        val message = MeshtasticRadioLink.toRadioMessage(packet(key = key), own)!!
        assertEquals("07".repeat(32), message.key)

        val asked = mutableListOf<Pair<RadioId, String>>()
        assertFalse(MeshtasticRadioLink.isFromKnownKey(message) { id, hex -> asked += id to hex; true })
        assertEquals(listOf(exitId to "07".repeat(32)), asked)
        assertTrue(MeshtasticRadioLink.isFromKnownKey(message) { _, _ -> false })
        // A radio that doesn't say which key it was: nothing to compare.
        val unsaid = MeshtasticRadioLink.toRadioMessage(packet(), own)!!
        assertTrue(MeshtasticRadioLink.isFromKnownKey(unsaid) { _, _ -> true })
    }

    private fun packet(
        from: Int = other,
        to: Int = own,
        port: PortNum = PortNum.PRIVATE_APP,
        pki: Boolean = true,
        key: okio.ByteString = okio.ByteString.EMPTY,
    ) = MeshPacket.Builder().also { builder ->
        builder.from = from
        builder.to = to
        builder.pki_encrypted = pki
        builder.public_key = key
        builder.decoded = Data.Builder().also {
            it.portnum = port
            it.payload = payload.toByteString()
        }.build()
    }.build()

    private fun bluetooth(mode: BluetoothConfig.PairingMode, pin: Int, enabled: Boolean = true) =
        BluetoothConfig.Builder().enabled(enabled).mode(mode).fixed_pin(pin).build()

    @Test
    fun `a radio with no pairing code or the default one is easy to pair with`() {
        assertEquals(Pairing.NO_CODE, MeshtasticRadioLink.pairingOf(bluetooth(BluetoothConfig.PairingMode.NO_PIN, 0)))
        assertEquals(
            Pairing.DEFAULT_CODE,
            MeshtasticRadioLink.pairingOf(bluetooth(BluetoothConfig.PairingMode.FIXED_PIN, DEFAULT_PAIRING_CODE)),
        )
        assertTrue(Pairing.NO_CODE.isEasy)
        assertTrue(Pairing.DEFAULT_CODE.isEasy)
    }

    @Test
    fun `a radio with its own or a random pairing code is not easy to pair with`() {
        assertEquals(Pairing.OWN_CODE, MeshtasticRadioLink.pairingOf(bluetooth(BluetoothConfig.PairingMode.FIXED_PIN, 482_913)))
        assertEquals(
            Pairing.RANDOM_CODE,
            MeshtasticRadioLink.pairingOf(bluetooth(BluetoothConfig.PairingMode.RANDOM_PIN, DEFAULT_PAIRING_CODE)),
        )
        assertFalse(Pairing.OWN_CODE.isEasy)
        assertFalse(Pairing.RANDOM_CODE.isEasy)
    }

    @Test
    fun `a radio that has not reported its Bluetooth setting is neither easy nor safe`() {
        assertEquals(Pairing.NOT_REPORTED, MeshtasticRadioLink.pairingOf(null))
        assertFalse(Pairing.NOT_REPORTED.isEasy)
    }

    @Test
    fun `the new setting keeps Bluetooth on with exactly the code given`() {
        val before = bluetooth(BluetoothConfig.PairingMode.NO_PIN, DEFAULT_PAIRING_CODE, enabled = false)

        val after = MeshtasticRadioLink.withOwnCode(before, 482_913)

        assertTrue(after.enabled)
        assertEquals(BluetoothConfig.PairingMode.FIXED_PIN, after.mode)
        assertEquals(482_913, after.fixed_pin)
    }

    @Test
    fun `a write the library never built was not sent`() {
        assertEquals(RadioSettingResult.NOT_SENT, MeshtasticRadioLink.settingResultOf(false, null))
        assertEquals(RadioSettingResult.NOT_SENT, MeshtasticRadioLink.settingResultOf(false, AdminResult.Success(Unit)))
    }

    @Test
    fun `a built write is sent on success and unconfirmed otherwise`() {
        assertEquals(RadioSettingResult.SENT, MeshtasticRadioLink.settingResultOf(true, AdminResult.Success(Unit)))
        assertEquals(RadioSettingResult.NOT_CONFIRMED, MeshtasticRadioLink.settingResultOf(true, AdminResult.Timeout))
        assertEquals(RadioSettingResult.NOT_CONFIRMED, MeshtasticRadioLink.settingResultOf(true, null))
    }

    @Test
    fun `a pairing code is not sent with no radio connected`() = runTest {
        val link = MeshtasticRadioLink(RadioLog(), backgroundScope)

        assertEquals(RadioSettingResult.NOT_SENT, link.setPairingCode(mesh(0xA1B2C3D4L), 482_913))
    }

    @Test
    fun `the radio's battery reading is handed on as it was sent`() {
        val metrics = DeviceMetrics.Builder().battery_level(62).voltage(3.8f).build()

        assertEquals(RadioBattery(62, 3.8f), MeshtasticRadioLink.batteryOf(metrics))
    }

    @Test
    fun `a radio's model is named, and one that says none is not`() {
        assertEquals("T-Echo", MeshtasticRadioLink.modelOf(HardwareModel.T_ECHO))
        assertEquals("Heltec V3", MeshtasticRadioLink.modelOf(HardwareModel.HELTEC_V3))
        assertEquals("STATION G2", MeshtasticRadioLink.modelOf(HardwareModel.STATION_G2))
        for (none in listOf(null, HardwareModel.UNSET, HardwareModel.PRIVATE_HW)) assertNull(MeshtasticRadioLink.modelOf(none))
    }

    @Test
    fun `a last heard time from a radio with no clock set is not shown as a date`() {
        assertEquals(1_800_000_000L, MeshtasticRadioLink.lastHeardOf(1_800_000_000))
        assertEquals(1_704_067_200L, MeshtasticRadioLink.lastHeardOf(1_704_067_200))
        assertNull(MeshtasticRadioLink.lastHeardOf(1_704_067_199))
        assertNull(MeshtasticRadioLink.lastHeardOf(0))
        assertNull(MeshtasticRadioLink.lastHeardOf(3_600))
        // A time past 2038 arrives as a negative 32 bit number.
        assertEquals(2_500_000_000L, MeshtasticRadioLink.lastHeardOf(2_500_000_000L.toInt()))
    }

    @Test
    fun `no battery reading, or a voltage of zero, shows nothing`() {
        assertNull(MeshtasticRadioLink.batteryOf(null))
        assertNull(MeshtasticRadioLink.batteryOf(DeviceMetrics.Builder().build()))
        assertNull(MeshtasticRadioLink.batteryOf(DeviceMetrics.Builder().voltage(0f).build()))
        assertEquals(RadioBattery(101, null), MeshtasticRadioLink.batteryOf(DeviceMetrics.Builder().battery_level(101).voltage(0f).build()))
    }

    @Test
    fun `a region not read yet is told apart from one that is not set`() {
        val unset = LoRaConfig.Builder().region(RegionCode.UNSET).build()
        val japan = LoRaConfig.Builder().region(RegionCode.JP).build()

        assertNull(MeshtasticRadioLink.regionOf(null))
        assertEquals(REGION_UNSET, MeshtasticRadioLink.regionOf(unset))
        assertEquals("JP", MeshtasticRadioLink.regionOf(japan))
        assertEquals("not read yet", MeshtasticRadioLink.regionText(null))
        assertEquals("not set", MeshtasticRadioLink.regionText(REGION_UNSET))
        assertEquals("JP", MeshtasticRadioLink.regionText("JP"))
    }

    @Test
    fun `the new region keeps every other radio setting`() {
        val before = LoRaConfig.Builder()
            .use_preset(true)
            .modem_preset(LoRaConfig.ModemPreset.LONG_FAST)
            .hop_limit(3)
            .tx_enabled(true)
            .tx_power(13)
            .region(RegionCode.UNSET)
            .build()

        val after = MeshtasticRadioLink.withRegion(before, RegionCode.JP)

        assertEquals(RegionCode.JP, after.region)
        assertTrue(after.use_preset && after.tx_enabled)
        assertEquals(LoRaConfig.ModemPreset.LONG_FAST, after.modem_preset)
        assertEquals(3, after.hop_limit)
        assertEquals(13, after.tx_power)
    }

    @Test
    fun `a new name replaces the long name and leaves the rest of the owner as the radio gave it`() {
        val before = org.meshtastic.proto.User.Builder()
            .id("!a1b2c3d4")
            .long_name("Meshtastic 3ae1")
            .short_name("3ae1")
            .macaddr(okio.ByteString.of(1, 2, 3, 4, 5, 6))
            .hw_model(org.meshtastic.proto.HardwareModel.T_ECHO)
            .is_licensed(true)
            .role(org.meshtastic.proto.Config.DeviceConfig.Role.ROUTER)
            .public_key(okio.ByteString.of(*ByteArray(32) { it.toByte() }))
            .is_unmessagable(false)
            .build()

        val after = MeshtasticRadioLink.withLongName(before, "Meshtastic 3ae1 btc exit")

        assertEquals("Meshtastic 3ae1 btc exit", after.long_name)
        // Every other field, also one the radio left unset, goes back as it came.
        assertEquals(before, MeshtasticRadioLink.withLongName(after, "Meshtastic 3ae1"))
        assertEquals(before.newBuilder().long_name("").build(), after.newBuilder().long_name("").build())
        val unset = org.meshtastic.proto.User.Builder().long_name("Hill").build()
        assertEquals(null, MeshtasticRadioLink.withLongName(unset, "Hill btc exit").is_unmessagable)
    }

    /** Runs the steps of a rename against a radio that answers [owner], and notes what was written and noted. */
    private class Rename(
        val owner: org.meshtastic.proto.User?,
        val isStillConnected: Boolean = true,
        val confirms: Boolean = true,
        val isStillWanted: Boolean = true,
    ) {
        val written = mutableListOf<org.meshtastic.proto.User>()
        val noted = mutableListOf<OwnName>()

        /** Both kinds in the order they happened. */
        val events = mutableListOf<String>()

        /** One entry each time the caller was asked: whether the radio had answered by then, and the events before it. */
        val asks = mutableListOf<Pair<Boolean, List<String>>>()
        private var hasAnswered = false
        suspend fun run(from: String, to: String) = RenameSteps(
            read = { hasAnswered = true; owner },
            isStillConnected = { isStillConnected },
            isStillWanted = { asks.add(hasAnswered to events.toList()); isStillWanted },
            write = { written.add(it); events.add("write"); confirms },
            onName = { noted.add(it); events.add("name $it") },
        ).rename(from, to)
    }

    private fun ownerNamed(name: String) = org.meshtastic.proto.User.Builder().id("!a1b2c3d4").long_name(name).short_name("3ae1").build()

    @Test
    fun `a radio that gives no owner record is not written to`() = runTest {
        val rename = Rename(owner = null)

        assertEquals(RadioNameResult.NotSent, rename.run("Hilltop", "Hilltop btc exit"))
        assertTrue(rename.written.isEmpty())
        assertTrue(rename.noted.isEmpty())
    }

    @Test
    fun `a radio whose name is not the one shown is not written to, and its name is noted`() = runTest {
        val rename = Rename(ownerNamed("Valley\nroad"))

        assertEquals(RadioNameResult.Differs("Valley road"), rename.run("Hilltop", "Hilltop btc exit"))
        assertTrue(rename.written.isEmpty())
        assertEquals(listOf(OwnName("Valley road", isAnswered = true)), rename.noted)
        // The caller is asked last: another name is noted whether or not the write is still wanted.
        assertTrue(rename.asks.isEmpty())
    }

    @Test
    fun `another radio connected during the read is not written to`() = runTest {
        val rename = Rename(ownerNamed("Hilltop"), isStillConnected = false)

        assertEquals(RadioNameResult.NotSent, rename.run("Hilltop", "Hilltop btc exit"))
        assertTrue(rename.written.isEmpty())

        // Nor is the name it gave kept for the tab, when it is another one than shown.
        val other = Rename(ownerNamed("Valley"), isStillConnected = false)
        assertEquals(RadioNameResult.NotSent, other.run("Hilltop", "Hilltop btc exit"))
        assertTrue(other.events.isEmpty())
        // The caller is not asked about a radio that is not the connected one any more.
        assertTrue(rename.asks.isEmpty() && other.asks.isEmpty())
    }

    @Test
    fun `a write the caller no longer wants once the radio gave its name is not sent`() = runTest {
        val rename = Rename(ownerNamed("Hilltop"), isStillWanted = false)

        assertEquals(RadioNameResult.Dropped, rename.run("Hilltop", "Hilltop btc exit"))
        // Nothing left the phone, and the name read at the connection still stands.
        assertTrue(rename.events.isEmpty())
        // Asked once, and only after the radio had given its name: a no that came during the read counts.
        assertEquals(listOf(true to emptyList<String>()), rename.asks)
    }

    @Test
    fun `the record goes back with the new name only, and the name counts as unknown from before the write`() = runTest {
        val confirmed = Rename(ownerNamed("Hilltop"))
        assertEquals(RadioNameResult.Sent, confirmed.run("Hilltop", "Hilltop btc exit"))
        assertEquals(listOf(ownerNamed("Hilltop btc exit")), confirmed.written)
        assertEquals(listOf("name ${OwnName.UNKNOWN}", "write"), confirmed.events)
        // The caller was asked once, after the radio's answer and before anything was noted or written.
        assertEquals(listOf(true to emptyList<String>()), confirmed.asks)

        val unconfirmed = Rename(ownerNamed("Hilltop"), confirms = false)
        assertEquals(RadioNameResult.NotConfirmed, unconfirmed.run("Hilltop", "Hilltop btc exit"))
        assertEquals(1, unconfirmed.written.size)
        assertEquals(listOf(OwnName.UNKNOWN), unconfirmed.noted)
    }

    @Test
    fun `only regions the firmware has a band for can be picked`() = runTest {
        val regions = MeshtasticRadioLink(RadioLog(), backgroundScope).regions

        assertTrue(regions.containsAll(listOf("JP", "EU_868", "US", "PH_915", "TH")))
        assertEquals(RadioRegions.BANDS.keys, regions.toSet())
        listOf("UNSET", "UA_868", "EU_874", "EU_917").forEach { assertFalse(it, regions.contains(it)) }
    }

    @Test
    fun `a region is not sent with no radio connected`() = runTest {
        val link = MeshtasticRadioLink(RadioLog(), backgroundScope)

        assertEquals(RadioSettingResult.NOT_SENT, link.setRegion(mesh(0xA1B2C3D4L), "JP"))
    }

    @Test
    fun `a private port message for this radio is handed on`() {
        val message = MeshtasticRadioLink.toRadioMessage(packet(), own)

        assertNotNull(message)
        assertEquals(mesh(0x0BADF00DL), message!!.from)
        assertArrayEquals(payload, message.bytes)
        assertTrue(message.encrypted)
    }

    @Test
    fun `a sender id above the signed range stays positive`() {
        val message = MeshtasticRadioLink.toRadioMessage(packet(from = 0xFEEDFACE.toInt()), own)

        assertEquals(mesh(0xFEEDFACEL), message!!.from)
    }

    @Test
    fun `a message that was not encrypted to this radio is marked`() {
        assertFalse(MeshtasticRadioLink.toRadioMessage(packet(pki = false), own)!!.encrypted)
    }

    @Test
    fun `a text message or any other port is ignored`() {
        assertNull(MeshtasticRadioLink.toRadioMessage(packet(port = PortNum.TEXT_MESSAGE_APP), own))
        assertNull(MeshtasticRadioLink.toRadioMessage(packet(port = PortNum.ADMIN_APP), own))
    }

    @Test
    fun `a message for another radio or for everyone is ignored`() {
        assertNull(MeshtasticRadioLink.toRadioMessage(packet(to = 0x12345678), own))
        assertNull(MeshtasticRadioLink.toRadioMessage(packet(to = 0xFFFFFFFF.toInt()), own))
    }

    @Test
    fun `nothing is handed on before this radio's own id is known`() {
        assertNull(MeshtasticRadioLink.toRadioMessage(packet(), null))
    }

    @Test
    fun `this radio's own packets are ignored`() {
        assertNull(MeshtasticRadioLink.toRadioMessage(packet(from = own), own))
    }

    // --- what a failed send says about the message ---

    @Test
    fun `a radio lost while a message waits for its acknowledgement may have sent it`() {
        val failure = MeshtasticRadioLink.failureOf(SendFailure.Disconnected)

        assertEquals(SendFailureReason.NOT_CONNECTED, failure.reason)
        assertTrue(failure.mayHaveLeft)
    }

    @Test
    fun `a message with no acknowledgement may have left the phone`() {
        val kinds = listOf(
            SendFailure.AckTimeout,
            SendFailure.MaxRetransmit,
            SendFailure.Timeout,
            SendFailure.NoRoute,
            // A relay radio on the way can report these too.
            SendFailure.RateLimited,
            SendFailure.DutyCycleLimit,
        )
        for (failure in kinds) {
            assertTrue("$failure", MeshtasticRadioLink.failureOf(failure).mayHaveLeft)
        }
    }

    @Test
    fun `a message the radio never transmitted did not leave the phone`() {
        val kinds = listOf(
            SendFailure.HandshakeFailed,
            SendFailure.QueueFull,
            SendFailure.Cancelled,
            SendFailure.IdCollision,
            SendFailure.QueueRejected(Routing.Error.PKI_SEND_FAIL_PUBLIC_KEY.value),
        )
        for (failure in kinds) assertFalse("$failure", MeshtasticRadioLink.failureOf(failure).mayHaveLeft)
    }

    @Test
    fun `a key error reported over the mesh may come after the message left`() {
        val errors = listOf(
            Routing.Error.PKI_UNKNOWN_PUBKEY,
            Routing.Error.PKI_FAILED,
            Routing.Error.PKI_SEND_FAIL_PUBLIC_KEY,
        )
        for (error in errors) {
            val failure = MeshtasticRadioLink.failureOf(SendFailure.Other(error))

            assertEquals("$error", SendFailureReason.KEY_UNKNOWN, failure.reason)
            assertTrue("$error", failure.mayHaveLeft)
        }
    }

    // --- which acknowledgement counts as delivered ---

    @Test
    fun `an acknowledgement whose proof the radio found wrong is not delivery`() {
        val invalid = report(ackProof = MeshPacket.AckProofStatus.ACK_PROOF_INVALID)

        assertFalse(MeshtasticRadioLink.isDeliveryProof(invalid, messageId, target))
    }

    @Test
    fun `an acknowledgement with a valid proof, or one the radio could not check, is delivery`() {
        for (proof in MeshPacket.AckProofStatus.entries - MeshPacket.AckProofStatus.ACK_PROOF_INVALID) {
            assertTrue("$proof", MeshtasticRadioLink.isDeliveryProof(report(ackProof = proof), messageId, target))
        }
    }

    private val messageId = MessageId(4242)
    private val target = NodeId(other)

    private fun report(
        id: MessageId = messageId,
        from: Int = other,
        error: Routing.Error = Routing.Error.NONE,
        fromLocalRadio: Boolean = false,
        ackProof: MeshPacket.AckProofStatus = MeshPacket.AckProofStatus.ACK_PROOF_ABSENT,
    ) = MeshEvent.RoutingReport(
        requestId = id,
        from = NodeId(from),
        error = error,
        fromLocalRadio = fromLocalRadio,
        relayNode = null,
        ackProof = ackProof,
    )

    @Test
    fun `the other radio's own acknowledgement of this message is delivery`() {
        assertTrue(MeshtasticRadioLink.isDeliveryProof(report(), messageId, target))
    }

    @Test
    fun `this radio overhearing a relay is not delivery`() {
        val implicit = report(from = own, fromLocalRadio = true)

        assertTrue("the library calls this one implicit", implicit.isImplicitAckFor(target))
        assertFalse(MeshtasticRadioLink.isDeliveryProof(implicit, messageId, target))
    }

    @Test
    fun `an acknowledgement from a third radio is not delivery`() {
        val third = report(from = 0x12345678)

        assertFalse("the library does not call this one implicit", third.isImplicitAckFor(target))
        assertFalse(MeshtasticRadioLink.isDeliveryProof(third, messageId, target))
    }

    @Test
    fun `an acknowledgement of another message is not delivery`() {
        assertFalse(MeshtasticRadioLink.isDeliveryProof(report(id = MessageId(4243)), messageId, target))
    }

    @Test
    fun `a refusal from the other radio is not delivery`() {
        assertFalse(MeshtasticRadioLink.isDeliveryProof(report(error = Routing.Error.NO_CHANNEL), messageId, target))
    }

    @Test
    fun `a packet with no readable content is ignored`() {
        val empty = MeshPacket.Builder().also {
            it.from = other
            it.to = own
        }.build()

        assertNull(MeshtasticRadioLink.toRadioMessage(empty, own))
    }

    // --- waiting for that acknowledgement ---

    @Test
    fun `the wanted acknowledgement is found behind any number of others`() = runTest {
        val events = flow<MeshEvent> {
            repeat(1_000) { emit(report(id = MessageId(it + 1))) }
            emit(report(from = own, fromLocalRadio = true))
            emit(report())
            awaitCancellation()
        }

        val found = withTimeout(1.seconds) { MeshtasticRadioLink.awaitDeliveryProof(events, messageId, target) }

        assertEquals(messageId, found.requestId)
        assertEquals(target, found.from)
        assertFalse(found.fromLocalRadio)
    }

    @Test
    fun `acknowledgements of other messages and from other radios are waited past`() = runTest {
        val events = flow<MeshEvent> {
            emit(report(id = MessageId(1)))
            emit(report(from = own, fromLocalRadio = true))
            emit(report(from = 0x7777))
            awaitCancellation()
        }

        val found = withTimeoutOrNull(60.seconds) { MeshtasticRadioLink.awaitDeliveryProof(events, messageId, target) }

        assertNull(found)
    }

    @Test
    fun `without the other radio's acknowledgement a send is not delivered, whatever the library says`() = runTest {
        val result = MeshtasticRadioLink.verdict(libraryFailure = null, proof = CompletableDeferred(), wait = 60.seconds, lateWait = 10.seconds)

        assertEquals(SendFailureReason.NO_ACK, (result as SendResult.Failed).reason)
        assertTrue(result.mayHaveLeft)
        assertEquals(60_000L, currentTime)
    }

    @Test
    fun `an acknowledgement that comes inside the wait makes the send delivered`() = runTest {
        val proof = CompletableDeferred<Unit>()
        launch {
            delay(59.seconds)
            proof.complete(Unit)
        }

        assertEquals(SendResult.Delivered, MeshtasticRadioLink.verdict(null, proof, 60.seconds, 10.seconds))
    }

    @Test
    fun `an acknowledgement already in wins over a failure from the library`() = runTest {
        val failure = MeshtasticRadioLink.failureOf(SendFailure.Disconnected)

        assertEquals(SendResult.Delivered, MeshtasticRadioLink.verdict(failure, CompletableDeferred(Unit), 60.seconds, 10.seconds))
    }

    @Test
    fun `a failure for a message that never left stands at once`() = runTest {
        val failure = MeshtasticRadioLink.failureOf(SendFailure.QueueFull)

        assertEquals(failure, MeshtasticRadioLink.verdict(failure, CompletableDeferred(), 60.seconds, 10.seconds))
        assertEquals(0L, currentTime)
    }

    @Test
    fun `an acknowledgement that comes shortly after the library gave up still counts`() = runTest {
        val failure = MeshtasticRadioLink.failureOf(SendFailure.MaxRetransmit)
        val proof = CompletableDeferred<Unit>()
        launch {
            delay(9.seconds)
            proof.complete(Unit)
        }

        assertEquals(SendResult.Delivered, MeshtasticRadioLink.verdict(failure, proof, 60.seconds, 10.seconds))
    }

    @Test
    fun `a failure for a message that may have left stands after the short wait`() = runTest {
        val failure = MeshtasticRadioLink.failureOf(SendFailure.Disconnected)

        assertEquals(failure, MeshtasticRadioLink.verdict(failure, CompletableDeferred(), 60.seconds, 10.seconds))
        assertEquals(10_000L, currentTime)
    }
}
