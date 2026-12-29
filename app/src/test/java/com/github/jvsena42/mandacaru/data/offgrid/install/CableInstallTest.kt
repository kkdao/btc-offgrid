package com.github.jvsena42.mandacaru.data.offgrid.install

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CableInstallTest {
    private val meshtastic = CableRadio("/dev/1", CableInstall.VENDOR, 0x4405, "TTGO_eink")
    private val bootloader = CableRadio("/dev/2", CableInstall.VENDOR, CableInstall.BOOTLOADER, "T-Echo v1.0")
    private val rnode = CableRadio("/dev/3", CableInstall.VENDOR, CableInstall.RNODE, "nRF52840 DK")

    private inner class FakePort(vararg radios: CableRadio) : UsbPort {
        var now = radios.toList()
        var allowed: (CableRadio) -> Boolean = { true }
        var afterRestart: CableRadio? = bootloader
        var afterInstall: CableRadio? = rnode
        var restarts = 0
        val radio = FakeBootloader()

        /** The number of the chip, by where Android has the radio. */
        val chips = mutableMapOf(meshtastic.path to "A1", bootloader.path to "A1")

        override fun radios() = now
        override fun chip(radio: CableRadio) = chips[radio.path].orEmpty()
        override suspend fun mayUse(radio: CableRadio) = allowed(radio)
        override suspend fun restartIntoBootloader(radio: CableRadio) {
            restarts++
            afterRestart?.let { now = listOf(it) }
        }

        override suspend fun <T> withLine(radio: CableRadio, work: suspend (SerialLine) -> T): T =
            work(this.radio).also { afterInstall?.let { next -> now = listOf(next) } }
    }

    private suspend fun FakePort.install(on: CableRadio = now.first().let { it.copy(chip = chip(it)) }) = CableInstall(this).install(on, image, {})

    private val image = imageOf(2_000)

    @Test
    fun `a radio with Meshtastic restarts, gets the firmware and starts it`() = runTest {
        val port = FakePort(meshtastic)
        assertEquals(meshtastic.copy(chip = "A1"), CableInstall(port).find { error(it) })
        assertEquals(InstallResult.Installed, port.install())
        assertEquals(1, port.restarts)
        assertArrayEquals(image.firmware, port.radio.firmware.toByteArray())
    }

    @Test
    fun `either number a bootloader has on the cable is known`() = runTest {
        for (number in listOf(CableInstall.BOOTLOADER, CableInstall.BOOTLOADER_SERIAL)) {
            val told = FakePort(meshtastic).apply { afterRestart = bootloader.copy(product = number) }
            assertEquals("$number", InstallResult.Installed, told.install())
            val pressedTwice = FakePort(bootloader.copy(product = number))
            assertEquals("$number", InstallResult.Installed, pressedTwice.install())
            assertEquals(0, pressedTwice.restarts)
            val stayed = FakePort(meshtastic).apply { afterInstall = bootloader.copy(product = number) }
            assertEquals("$number", Harm.ERASED, (stayed.install() as InstallResult.Failed).harm)
        }
    }

    @Test
    fun `another radio that comes up on the cable gets nothing`() = runTest {
        val port = FakePort(meshtastic).apply { chips[bootloader.path] = "B2" }
        val shown = CableInstall(port).find { error(it) }!!
        assertEquals("A1", shown.chip)
        assertEquals(Harm.RESTARTED, (port.install(shown) as InstallResult.Failed).harm)
        assertEquals(1, port.restarts)
        assertEquals(0, port.radio.packets)

        // Put in the place of the one shown, before the yes.
        val swapped = FakePort(bootloader).apply { chips[bootloader.path] = "B2" }
        assertEquals(Harm.NONE, (swapped.install(bootloader.copy(chip = "A1")) as InstallResult.Failed).harm)
        assertEquals(0, swapped.radio.packets)

        // One whose number Android can't read, before the restart or after it, can be another.
        for (unread in listOf(meshtastic, bootloader)) {
            val unsure = FakePort(meshtastic).apply { chips -= unread.path }
            assertEquals(InstallResult.Failed(CableInstall.NOT_SURE, Harm.RESTARTED), unsure.install())
            assertEquals(0, unsure.radio.packets)
            // Shown to the user as it is now, it gets the firmware after a yes.
            assertEquals(InstallResult.Installed, unsure.install())
        }
    }

    @Test
    fun `only RNode on the same radio counts as installed`() = runTest {
        val others = listOf(meshtastic.copy(path = "/dev/4"), rnode.copy(product = 0x8029), rnode.copy(path = "/dev/5"))
        for (other in others) {
            val port = FakePort(bootloader).apply {
                afterInstall = other
                chips["/dev/5"] = "B2"
            }
            assertEquals("$other", InstallResult.Failed("The radio did not start RNode.", Harm.ERASED), port.install())
        }
        val told = FakePort(bootloader).apply { chips[rnode.path] = "A1" }
        assertEquals(InstallResult.Installed, told.install())
    }

    @Test
    fun `the number RNode has on the cable is the one in the file the app carries`() {
        val firmware = File("src/main/assets/${RadioImage.FIRMWARE_FILE}").readBytes().toList()
        // How a USB device describes itself: 18 bytes, version 2.0, and its maker and product from the ninth on.
        val at = firmware.windowed(4).indexOf(listOf<Byte>(18, 1, 0, 2))
        val numbers = firmware.subList(at + 8, at + 12).map { it.toInt() and 0xFF }
        assertEquals(CableInstall.VENDOR, numbers[0] or (numbers[1] shl 8))
        assertEquals(CableInstall.RNODE, numbers[2] or (numbers[3] shl 8))
    }

    @Test
    fun `a radio left in its bootloader gets it without a restart`() = runTest {
        val port = FakePort(bootloader)
        assertEquals(InstallResult.Installed, port.install())
        assertEquals(0, port.restarts)
    }

    @Test
    fun `another board is never erased`() = runTest {
        for (name in listOf("WisBlock RAK4631", "T-Echo Plus", "LilyGo T-Echo Lite", "")) {
            val port = FakePort(meshtastic).apply { afterRestart = bootloader.copy(name = name) }
            val result = port.install() as InstallResult.Failed
            assertEquals(Harm.RESTARTED, result.harm)
            assertEquals(name, 0, port.radio.packets)
            var problem = ""
            assertEquals(null, CableInstall(FakePort(bootloader.copy(name = name))).find { problem = it })
            assertTrue(problem, "T-Echo only" in problem)
        }
    }

    @Test
    fun `the names T-Echo bootloaders give are known`() {
        for (name in listOf("T-Echo v1.0", "LilyGo T-Echo", "TEcho", "LILYGO T-ECHO")) {
            assertTrue(name, with(CableInstall) { bootloader.copy(name = name).isTEcho })
        }
    }

    @Test
    fun `nothing, two radios, or no permission is told and not used`() = runTest {
        for (port in listOf(
            FakePort(),
            FakePort(meshtastic, rnode),
            FakePort(meshtastic).apply { allowed = { false } },
            FakePort(meshtastic.copy(vendor = 1)),
        )) {
            assertEquals(null, CableInstall(port).find {})
        }
    }

    @Test
    fun `another radio than the one shown is not touched`() = runTest {
        val port = FakePort(rnode)
        assertEquals(Harm.NONE, (port.install(on = meshtastic) as InstallResult.Failed).harm)
        assertEquals(0, port.restarts)
    }

    @Test
    fun `each way it can stop says what is left on the radio`() = runTest {
        val noRestart = FakePort(meshtastic).apply { afterRestart = null }
        assertEquals(Harm.RESTARTED, (noRestart.install() as InstallResult.Failed).harm)

        val refused = FakePort(meshtastic).apply { allowed = { it != bootloader } }
        assertEquals(Harm.RESTARTED, (refused.install() as InstallResult.Failed).harm)
        assertEquals(0, refused.radio.packets)

        val silent = FakePort(bootloader).apply { radio.silentFrom = 4 }
        assertEquals(Harm.ERASED, (silent.install() as InstallResult.Failed).harm)

        val notStarted = FakePort(meshtastic).apply { afterInstall = null }
        assertEquals(Harm.ERASED, (notStarted.install() as InstallResult.Failed).harm)
        assertTrue(notStarted.radio.isStopped)
    }
}
