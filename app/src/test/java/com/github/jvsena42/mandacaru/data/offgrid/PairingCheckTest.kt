package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.DEFAULT_PAIRING_CODE
import com.github.jvsena42.mandacaru.domain.offgrid.NewCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.meshtastic.proto.Config.BluetoothConfig

/** A pairing code counts as taken only by a read of the radio started after the code was sent. */
class PairingCheckTest {

    private val check = PairingCheck()

    private fun fixed(code: Int) =
        BluetoothConfig.Builder().enabled(true).mode(BluetoothConfig.PairingMode.FIXED_PIN).fixed_pin(code).build()

    private fun read(radioId: Long = RADIO, bluetooth: BluetoothConfig? = fixed(CODE)) =
        check.finishRead(check.startRead(), radioId, bluetooth)

    @Test
    fun `nothing sent has no verdict`() {
        read()

        assertEquals(NewCode.NONE, check.newCodeOf(RADIO))
    }

    @Test
    fun `a read from before the code was sent does not judge it`() {
        read(bluetooth = fixed(DEFAULT_PAIRING_CODE))
        check.recordAttempt(RADIO, CODE)

        assertEquals(NewCode.NOT_READ, check.newCodeOf(RADIO))
    }

    @Test
    fun `a read started before the code was sent and ending after it does not judge it`() {
        val number = check.startRead()
        check.recordAttempt(RADIO, CODE)
        check.finishRead(number, RADIO, fixed(CODE))

        assertEquals(NewCode.NOT_READ, check.newCodeOf(RADIO))
    }

    @Test
    fun `a read started after the code was sent judges it exactly`() {
        check.recordAttempt(RADIO, CODE)
        read(bluetooth = fixed(CODE))
        assertEquals(NewCode.TAKEN, check.newCodeOf(RADIO))

        read(bluetooth = fixed(111_111))
        assertEquals(NewCode.NOT_TAKEN, check.newCodeOf(RADIO))
    }

    @Test
    fun `a failed read leaves the code not verified`() {
        check.recordAttempt(RADIO, CODE)
        read(bluetooth = null)

        assertEquals(NewCode.NOT_READ, check.newCodeOf(RADIO))
    }

    @Test
    fun `a newer code is judged afresh`() {
        check.recordAttempt(RADIO, 111_111)
        read(bluetooth = fixed(111_111))
        check.recordAttempt(RADIO, CODE)

        assertEquals(NewCode.NOT_READ, check.newCodeOf(RADIO))
    }

    @Test
    fun `an older read ending late never replaces a newer one`() {
        check.recordAttempt(RADIO, CODE)
        val older = check.startRead()
        read(bluetooth = fixed(CODE))
        check.finishRead(older, RADIO, fixed(DEFAULT_PAIRING_CODE))

        assertEquals(NewCode.TAKEN, check.newCodeOf(RADIO))
        assertEquals(CODE, check.bluetoothOf(RADIO)?.fixed_pin)
    }

    @Test
    fun `a read of another radio says nothing about this one`() {
        check.recordAttempt(RADIO, CODE)
        read(radioId = OTHER, bluetooth = fixed(CODE))

        assertEquals(NewCode.NOT_READ, check.newCodeOf(RADIO))
        assertNull(check.bluetoothOf(RADIO))
    }

    @Test
    fun `a closed connection keeps no read`() {
        check.recordAttempt(RADIO, CODE)
        read(bluetooth = fixed(CODE))
        check.clearRead()

        assertEquals(NewCode.NOT_READ, check.newCodeOf(RADIO))
        assertNull(check.bluetoothOf(RADIO))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `sending a code and finishing a read each announce a change`() = runTest(UnconfinedTestDispatcher()) {
        var seen = 0
        backgroundScope.launch { check.changes.collect { seen++ } }
        val start = seen

        check.recordAttempt(RADIO, CODE)
        assertEquals(start + 1, seen)
        read()
        assertEquals(start + 2, seen)
    }

    private companion object {
        const val RADIO = 0xA1B2C3D4L
        const val OTHER = 0x0BADF00DL
        const val CODE = 482_913
    }
}
