package com.github.jvsena42.mandacaru.data.offgrid.install

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import java.io.IOException

class BluetoothInstallTest {

    private class FakeLibrary(private vararg val says: InstallEvent) : InstallLibrary {
        private val events = Channel<InstallEvent>(Channel.UNLIMITED)
        var afterAbort: InstallEvent? = InstallEvent.Aborted
        var isAborted = false
        var isClosed = false
        val forgotten = mutableListOf<String>()

        val started = mutableListOf<String>()
        var waitsAt: String? = null
        var failsToStart = false
        var failsToForget = false

        override fun start(address: String, image: RadioImage): ReceiveChannel<InstallEvent> {
            if (failsToStart) throw IOException("no space left")
            started += address
            says.forEach { events.trySend(it) }
            return events
        }

        override suspend fun whereItWaits(address: String) = waitsAt
        override fun abort() {
            isAborted = true
            afterAbort?.let { events.trySend(it) }
        }

        override fun close() {
            isClosed = true
        }

        override suspend fun forgetPairing(address: String) {
            if (failsToForget) error("not allowed")
            forgotten += address
        }
    }

    private suspend fun install(library: FakeLibrary, isWaiting: Boolean = false, onPercent: (Int) -> Unit = {}): InstallResult =
        BluetoothInstall(mock(RadioLink::class.java), library).install("AA", imageOf(), isWaiting, onPercent).also { assertTrue(library.isClosed) }

    private suspend fun harmOf(library: FakeLibrary) = (install(library) as InstallResult.Failed).harm

    @Test
    fun `an install that ends well takes the old pairing away`() = runTest {
        val library = FakeLibrary(
            InstallEvent.Busy, InstallEvent.Restarting, InstallEvent.Busy, InstallEvent.Erasing,
            InstallEvent.Sent(0), InstallEvent.Sent(50), InstallEvent.Sent(100), InstallEvent.Busy, InstallEvent.Completed,
        )
        val told = mutableListOf<Int>()
        assertEquals(InstallResult.Installed, install(library, onPercent = told::add))
        assertEquals(listOf(0, 50, 100), told)
        assertEquals(listOf("AA"), library.forgotten)
        assertEquals(false, library.isAborted)
    }

    @Test
    fun `a failure says what is left on the radio, and keeps the pairing for another try`() = runTest {
        val failed = InstallEvent.Failed(133, "GATT ERROR")
        assertEquals(Harm.NONE, harmOf(FakeLibrary(InstallEvent.Busy, failed)))
        assertEquals(Harm.RESTARTED, harmOf(FakeLibrary(InstallEvent.Restarting, failed)))
        assertEquals(Harm.ERASED, harmOf(FakeLibrary(InstallEvent.Restarting, InstallEvent.Erasing, failed)))
        val library = FakeLibrary(InstallEvent.Sent(3), InstallEvent.Busy, failed)
        assertEquals(Harm.ERASED, harmOf(library))
        assertEquals(emptyList<String>(), library.forgotten)
    }

    @Test
    fun `a radio left half done is looked for, as it can wait under the next address`() = runTest {
        val moved = FakeLibrary(InstallEvent.Completed).apply { waitsAt = "AB" }
        install(moved, isWaiting = true)
        assertEquals(listOf("AB"), moved.started)
        assertEquals("the phone's pairing is with the first one", listOf("AA"), moved.forgotten)
        val notFound = FakeLibrary(InstallEvent.Completed)
        install(notFound, isWaiting = true)
        assertEquals(listOf("AA"), notFound.started)
        val first = FakeLibrary(InstallEvent.Completed).apply { waitsAt = "AB" }
        install(first)
        assertEquals("one that runs its firmware is not looked for", listOf("AA"), first.started)
    }

    @Test
    fun `what the library says before it erases does not count as erased`() = runTest {
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        val telling = NordicInstall.Telling(events)
        telling.onDeviceConnecting("AA")
        telling.onDfuProcessStarting("AA")
        telling.onEnablingDfuMode("AA")
        telling.onDeviceConnecting("AA")
        telling.onDfuProcessStarting("AA")
        telling.onDfuProcessStarting("AA")
        val said = generateSequence { events.tryReceive().getOrNull() }.toList()
        val busy = InstallEvent.Busy
        assertEquals(listOf(busy, busy, InstallEvent.Restarting, busy, busy, InstallEvent.Erasing), said)
    }

    @Test
    fun `a radio that runs its own firmware again still has it`() = runTest {
        val failed = InstallEvent.Failed(133, "GATT ERROR")
        assertEquals(Harm.RESTARTED, harmOf(FakeLibrary(InstallEvent.Restarting, InstallEvent.Erasing, InstallEvent.Restarting, failed)))
    }

    @Test
    fun `a radio that goes silent is given up`() = runTest {
        val library = FakeLibrary(InstallEvent.Sent(3)).apply { afterAbort = null }
        assertEquals(Harm.ERASED, harmOf(library))
        assertTrue(library.isAborted)
    }

    @Test
    fun `one that finishes while it is being stopped counts as installed`() = runTest {
        val library = FakeLibrary(InstallEvent.Sent(100)).apply { afterAbort = InstallEvent.Completed }
        assertEquals(InstallResult.Installed, install(library))
        assertEquals(listOf("AA"), library.forgotten)
    }

    @Test
    fun `a radio that never stays in its bootloader is not restarted for good`() = runTest {
        val library = FakeLibrary(*Array(9) { InstallEvent.Restarting })
        val result = install(library) as InstallResult.Failed
        assertEquals(Harm.RESTARTED, result.harm)
        assertEquals(BluetoothInstall.NOT_IN_BOOTLOADER, result.reason)
        assertTrue(library.isAborted)
    }

    @Test
    fun `a library that never started changed nothing, and one that finished did it whatever comes after`() = runTest {
        val full = FakeLibrary().apply { failsToStart = true }
        assertEquals(Harm.NONE, (BluetoothInstall(mock(RadioLink::class.java), full).install("AA", imageOf(), false) {} as InstallResult.Failed).harm)
        assertTrue(full.isClosed)
        val paired = FakeLibrary(InstallEvent.Completed).apply { failsToForget = true }
        assertEquals(InstallResult.Installed, BluetoothInstall(mock(RadioLink::class.java), paired).install("AA", imageOf(), false) {})
    }
}
