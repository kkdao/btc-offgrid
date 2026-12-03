package com.github.jvsena42.mandacaru.data.offgrid

import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.meshtastic.proto.Data
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum

/** Which radio packets are handed to the app. The Bluetooth side needs a real radio to test. */
class MeshtasticRadioLinkTest {

    private val own = 0xA1B2C3D4.toInt()
    private val other = 0x0BADF00D
    private val payload = byteArrayOf(1, 2, 3)

    private fun packet(
        from: Int = other,
        to: Int = own,
        port: PortNum = PortNum.PRIVATE_APP,
        pki: Boolean = true,
    ) = MeshPacket.Builder().also { builder ->
        builder.from = from
        builder.to = to
        builder.pki_encrypted = pki
        builder.decoded = Data.Builder().also {
            it.portnum = port
            it.payload = payload.toByteString()
        }.build()
    }.build()

    @Test
    fun `a private port message for this radio is handed on`() {
        val message = MeshtasticRadioLink.toRadioMessage(packet(), own)

        assertNotNull(message)
        assertEquals(0x0BADF00DL, message!!.from)
        assertArrayEquals(payload, message.bytes)
        assertTrue(message.encrypted)
    }

    @Test
    fun `a sender id above the signed range stays positive`() {
        val message = MeshtasticRadioLink.toRadioMessage(packet(from = 0xFEEDFACE.toInt()), own)

        assertEquals(0xFEEDFACEL, message!!.from)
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

    @Test
    fun `a packet with no readable content is ignored`() {
        val empty = MeshPacket.Builder().also {
            it.from = other
            it.to = own
        }.build()

        assertNull(MeshtasticRadioLink.toRadioMessage(empty, own))
    }
}
