package com.github.jvsena42.mandacaru.data.offgrid.install

import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioBattery
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class RadioInstallerTest {
    private val techo = FoundRadio("Meshtastic fdd0", "AA:01", rssi = -50)
    private val good = RadioReading.Read("T-Echo", RadioBattery(80, 4.0f))

    private class Kept(var text: String? = null, var isFull: Boolean = false) {
        /** As a new start of the app reads it. */
        val begun get() = BegunInstall(read = { text }, write = { if (isFull) false else true.also { _ -> text = it } })
    }

    private class FakeBluetooth(val reading: suspend () -> RadioReading) : BluetoothWay {
        var result: suspend ((Int) -> Unit) -> InstallResult = { InstallResult.Installed }
        val installs = mutableListOf<String>()
        val waiting = mutableListOf<Boolean>()
        override fun radios(): Flow<FoundRadio> = flow {
            emit(FoundRadio("Meshtastic fdd0", "AA:01", rssi = -50))
            emit(FoundRadio("Meshtastic fdd0", "AA:01", rssi = -40))
            awaitCancellation()
        }

        override suspend fun read(radio: FoundRadio) = reading()
        val forgotten = mutableListOf<String>()
        override suspend fun forgetPairing(address: String) {
            forgotten += address
        }

        override suspend fun install(address: String, image: RadioImage, isWaiting: Boolean, onPercent: (Int) -> Unit): InstallResult {
            installs += address
            waiting += isWaiting
            return result(onPercent)
        }
    }

    private class FakeCable(var radio: CableRadio? = CableRadio("/dev/1", 1, 2, "T-Echo v1.0")) : CableWay {
        var result: InstallResult = InstallResult.Installed
        var installs = 0
        override suspend fun find(onProblem: (String) -> Unit) = radio
        var whileInstalling = {}
        override suspend fun install(radio: CableRadio, image: RadioImage, onPercent: (Int) -> Unit) = result.also {
            installs++
            whileInstalling()
        }
    }

    private val kept = Kept()
    private val bluetooth = FakeBluetooth { good }
    private val cable = FakeCable()
    private var letGo = 0
    private var running = 0
    private var isRestarting = false
    private var letGoFails = false

    private fun TestScope.installer(
        way: BluetoothWay = bluetooth,
        begun: BegunInstall = kept.begun,
        image: () -> RadioImage = { imageOf(2_000) },
    ) = RadioInstaller(
        bluetooth = way,
        cable = cable,
        begun = begun,
        log = RadioLog(),
        image = image,
        letGoOfRadio = {
            if (letGoFails) error("stuck")
            letGo++
        },
        installBegins = {
            if (isRestarting) {
                null
            } else {
                running++
                { running-- }
            }
        },
        scope = backgroundScope,
    )

    private fun TestScope.ready(installer: RadioInstaller) {
        installer.open()
        installer.lookByBluetooth()
        runCurrent()
        installer.pick(techo)
        runCurrent()
        assertEquals(InstallState.Ready(InstallWay.BLUETOOTH, "Meshtastic fdd0", "80% (4.00 V)"), installer.state.value)
    }

    @Test
    fun `the whole way over Bluetooth`() = runTest {
        val installer = installer()
        installer.lookByBluetooth()
        runCurrent()
        assertEquals(InstallState.Picking(listOf(techo.copy(rssi = -40))), installer.state.value)
        advanceTimeBy(21_000)
        assertEquals(false, (installer.state.value as InstallState.Picking).isScanning)
        ready(installer)
        assertEquals("nothing happens before the yes", emptyList<String>(), bluetooth.installs)
        assertEquals(0, letGo)
        val end = CompletableDeferred<InstallResult>()
        bluetooth.result = { onPercent ->
            onPercent(40)
            end.await()
        }
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Installing(InstallWay.BLUETOOTH, 40), installer.state.value)
        assertEquals("AA:01||Meshtastic fdd0", kept.text)
        assertEquals(1, running)
        assertEquals(1, letGo)
        end.complete(InstallResult.Installed)
        runCurrent()
        assertEquals("AA:01", (installer.state.value as InstallState.Done).radio?.address)
        assertEquals(null, kept.text)
        assertEquals(0, running)
    }

    @Test
    fun `nothing the user taps ends an install or starts a second one`() = runTest {
        val installer = installer()
        ready(installer)
        bluetooth.result = { awaitCancellation() }
        installer.confirm()
        installer.confirm()
        runCurrent()
        listOf<() -> Unit>(
            installer::open, installer::lookByBluetooth, installer::lookOnCable, installer::leave, installer::retry,
            { installer.pick(techo) }, { installer.bluetoothRefused("") },
        ).forEach { tap ->
            tap()
            runCurrent()
            assertEquals(InstallState.Installing(InstallWay.BLUETOOTH), installer.state.value)
        }
        assertEquals(listOf("AA:01"), bluetooth.installs)
        assertEquals(0, cable.installs)
        assertEquals("AA:01||Meshtastic fdd0", kept.text)
    }

    @Test
    fun `a radio that can't take it is refused before anything is changed`() = runTest {
        val refused = listOf(
            RadioReading.Read("T ECHO PLUS", RadioBattery(80, 4f)),
            RadioReading.Read("Heltec V3", null),
            RadioReading.Read(null, null),
            RadioReading.Read("T-Echo", RadioBattery(29, 3.5f)),
            RadioReading.NotRead("No connection"),
        )
        for (reading in refused) {
            val installer = installer(FakeBluetooth { reading })
            installer.pick(techo)
            runCurrent()
            assertTrue("$reading", (installer.state.value as InstallState.Choosing).note.isNotEmpty())
            installer.confirm()
            runCurrent()
            assertTrue("$reading", installer.state.value is InstallState.Choosing)
        }
        assertEquals(null, RadioInstaller.refusalOf(RadioReading.Read("T-Echo", RadioBattery(101, 4.2f))))
        assertEquals(null, RadioInstaller.refusalOf(RadioReading.Read("T-Echo", null)))
        assertEquals(0, letGo)
    }

    @Test
    fun `an answer that comes after the user left is not shown`() = runTest {
        val answer = CompletableDeferred<RadioReading>()
        val installer = installer(FakeBluetooth { runCatching { answer.await() }.getOrDefault(good) })
        installer.pick(techo)
        runCurrent()
        installer.leave()
        runCurrent()
        assertEquals(InstallState.Off, installer.state.value)
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Off, installer.state.value)
    }

    @Test
    fun `a damaged file or a phone that can't save starts nothing`() = runTest {
        val damaged = installer(image = { RadioImage(ByteArray(8), ByteArray(14)) })
        ready(damaged)
        damaged.confirm()
        runCurrent()
        assertEquals(Harm.NONE, (damaged.state.value as InstallState.Failed).harm)

        kept.isFull = true
        val full = installer()
        ready(full)
        full.confirm()
        runCurrent()
        assertEquals(RadioInstaller.NOT_KEPT, (full.state.value as InstallState.Failed).reason)
        assertEquals(emptyList<String>(), bluetooth.installs)
        assertEquals(0, running)
    }

    @Test
    fun `a radio left half done can be tried again, also after the app started anew`() = runTest {
        val installer = installer()
        ready(installer)
        bluetooth.result = { InstallResult.Failed("lost", Harm.ERASED) }
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Failed(InstallWay.BLUETOOTH, "lost", Harm.ERASED, canRetry = true), installer.state.value)
        installer.retry()
        runCurrent()
        assertEquals("without asking a radio that has no firmware what it is", 2, bluetooth.installs.size)
        installer.leave()
        assertEquals("still known", InstallState.CutOff("Meshtastic fdd0"), installer.state.value)

        val next = installer()
        assertEquals(InstallState.CutOff("Meshtastic fdd0"), next.state.value)
        bluetooth.result = { InstallResult.Installed }
        next.retry()
        runCurrent()
        assertTrue(next.state.value is InstallState.Done)
        assertEquals(listOf("AA:01", "AA:01", "AA:01"), bluetooth.installs)
        assertEquals(null, kept.text)
    }

    @Test
    fun `a second try that reaches nothing does not say that nothing was changed`() = runTest {
        val installer = installer()
        ready(installer)
        bluetooth.result = { InstallResult.Failed("lost", Harm.ERASED) }
        installer.confirm()
        runCurrent()
        bluetooth.result = { InstallResult.Failed("no connection", Harm.NONE) }
        val expected = InstallState.Failed(InstallWay.BLUETOOTH, "no connection", Harm.ERASED, canRetry = true)
        installer.retry()
        runCurrent()
        assertEquals(expected, installer.state.value)
        assertEquals("AA:01||Meshtastic fdd0", kept.text)
        val next = installer()
        next.retry()
        runCurrent()
        assertEquals("also after the app started anew", expected, next.state.value)
        assertEquals("AA:01||Meshtastic fdd0", kept.text)
        assertEquals(listOf(false, true, true), bluetooth.waiting)

        // The same radio, on the cable in its bootloader.
        cable.radio = CableRadio("/dev/1", 0x239A, 0x0029, "T-Echo v1.0")
        cable.result = InstallResult.Failed("not allowed", Harm.NONE)
        next.lookOnCable()
        runCurrent()
        next.confirm()
        runCurrent()
        assertEquals(InstallState.Failed(InstallWay.CABLE, "not allowed", Harm.ERASED, canRetry = true), next.state.value)
        assertEquals("AA:01||Meshtastic fdd0", kept.text)
    }

    @Test
    fun `a first try that changed nothing leaves nothing behind`() = runTest {
        val installer = installer()
        ready(installer)
        bluetooth.result = { InstallResult.Failed("no connection", Harm.NONE) }
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Failed(InstallWay.BLUETOOTH, "no connection", Harm.NONE, canRetry = false), installer.state.value)
        assertEquals(null, kept.text)
        cable.result = InstallResult.Failed("not allowed", Harm.NONE)
        installer.lookOnCable()
        runCurrent()
        installer.confirm()
        runCurrent()
        assertEquals(Harm.NONE, (installer.state.value as InstallState.Failed).harm)
        assertEquals(null, kept.text)
        assertEquals(1, cable.installs)
    }

    @Test
    fun `an install over the cable that was cut off is known at the next start, and goes on with the cable`() = runTest {
        val installer = installer()
        cable.result = InstallResult.Failed("pulled out", Harm.ERASED)
        installer.lookOnCable()
        runCurrent()
        installer.confirm()
        runCurrent()
        val next = installer()
        assertEquals(InstallState.CutOff("T-Echo v1.0"), next.state.value)
        cable.radio = CableRadio("/dev/1", 0x239A, 0x0029, "T-Echo v1.0")
        cable.result = InstallResult.Installed
        next.retry()
        runCurrent()
        assertEquals(InstallState.Ready(InstallWay.CABLE, "T-Echo v1.0", null, halfDone = "T-Echo v1.0"), next.state.value)
        next.confirm()
        runCurrent()
        assertEquals(InstallState.Done(null), next.state.value)
        assertEquals(null, kept.text)
        assertEquals(emptyList<String>(), bluetooth.installs)
    }

    @Test
    fun `an install cut off is let go only when the user says so`() = runTest {
        kept.text = "AA:01||Meshtastic fdd0"
        val installer = installer()
        installer.lookOnCable()
        runCurrent()
        installer.leave()
        assertEquals(InstallState.CutOff("Meshtastic fdd0"), installer.state.value)
        installer.leave()
        assertEquals(InstallState.Off, installer.state.value)
        assertEquals(null, kept.text)
    }

    @Test
    fun `the cable finishes what Bluetooth left`() = runTest {
        kept.text = "AA:01||Meshtastic fdd0"
        cable.radio = CableRadio("/dev/1", 0x239A, 0x0029, "T-Echo v1.0")
        val installer = installer()
        installer.lookOnCable()
        runCurrent()
        assertEquals(InstallState.Ready(InstallWay.CABLE, "T-Echo v1.0", null, halfDone = "Meshtastic fdd0"), installer.state.value)
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Done(null), installer.state.value)
        assertEquals(null, kept.text)
        assertEquals(emptyList<String>(), bluetooth.installs)
    }

    @Test
    fun `a radio left half done is not forgotten for another one`() = runTest {
        val installer = installer()
        ready(installer)
        bluetooth.result = { InstallResult.Failed("lost", Harm.ERASED) }
        installer.confirm()
        runCurrent()
        // The other radio, which runs its firmware, over the cable and then over Bluetooth.
        installer.lookOnCable()
        runCurrent()
        assertEquals(InstallState.Choosing(RadioInstaller.notFinished("Meshtastic fdd0")), installer.state.value)
        installer.confirm()
        runCurrent()
        assertEquals(0, cable.installs)
        installer.lookByBluetooth()
        runCurrent()
        assertEquals(InstallState.CutOff("Meshtastic fdd0"), installer.state.value)
        assertEquals("AA:01||Meshtastic fdd0", kept.text)

        installer.leave()
        installer.lookByBluetooth()
        runCurrent()
        assertTrue("forgotten when the user says so", installer.state.value is InstallState.Picking)
        installer.lookOnCable()
        runCurrent()
        assertTrue(installer.state.value is InstallState.Ready)
    }

    @Test
    fun `over the cable another radio is never taken for the one left half done`() = runTest {
        val left = CableRadio("/dev/1", 0x239A, 0x0029, "T-Echo v1.0", chip = "A1")
        val installer = installer()
        cable.radio = left
        cable.result = InstallResult.Failed("pulled out", Harm.ERASED)
        installer.lookOnCable()
        runCurrent()
        installer.confirm()
        runCurrent()
        assertEquals("|A1|T-Echo v1.0", kept.text)
        // In its bootloader too, but its chip is another.
        cable.radio = left.copy(chip = "B2")
        for (now in listOf(installer, installer())) {
            now.lookOnCable()
            runCurrent()
            assertEquals(InstallState.Choosing(RadioInstaller.notFinished("T-Echo v1.0")), now.state.value)
            now.confirm()
            runCurrent()
        }
        assertEquals(1, cable.installs)
        assertEquals("|A1|T-Echo v1.0", kept.text)
        // The same one goes on, also when it runs firmware after all.
        for (product in listOf(0x0029, 0x8029)) {
            cable.radio = left.copy(product = product)
            installer.lookOnCable()
            runCurrent()
            assertEquals(InstallState.Ready(InstallWay.CABLE, "T-Echo v1.0", null), installer.state.value)
        }
    }

    @Test
    fun `when only the user can tell which radio it is, the screen asks`() = runTest {
        kept.text = "AA:01||Meshtastic fdd0"
        cable.radio = CableRadio("/dev/1", 0x239A, 0x0029, "T-Echo v1.0", chip = "A1")
        val installer = installer()
        installer.lookOnCable()
        runCurrent()
        assertEquals(InstallState.Ready(InstallWay.CABLE, "T-Echo v1.0", null, halfDone = "Meshtastic fdd0"), installer.state.value)
        assertEquals(0, cable.installs)
        cable.result = InstallResult.Failed("not allowed", Harm.NONE)
        installer.confirm()
        runCurrent()
        assertEquals("still known with its address", BegunInstall.Radio("AA:01", "Meshtastic fdd0", "A1"), kept.begun.radio())
        cable.result = InstallResult.Installed
        installer.lookOnCable()
        runCurrent()
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Done(null), installer.state.value)
        assertEquals("its own pairing, made with the old firmware", listOf("AA:01"), bluetooth.forgotten)
    }

    @Test
    fun `no pairing goes after a cable when nobody knows whose it is`() = runTest {
        val installer = installer()
        installer.lookOnCable()
        runCurrent()
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Done(null), installer.state.value)
        installer.connecting()
        assertEquals(emptyList<String>(), bluetooth.forgotten)
        assertEquals(InstallState.Off, installer.state.value)
    }

    @Test
    fun `a phone that couldn't save refuses the next try too, though Android shows what it did not write`() = runTest {
        var disk: String? = null
        var shown: String? = null
        var isFull = true
        val begun = BegunInstall(read = { shown }, write = {
            shown = it
            if (!isFull) disk = it
            !isFull
        })
        val installer = installer(begun = begun)
        repeat(2) {
            installer.lookOnCable()
            runCurrent()
            installer.confirm()
            runCurrent()
            assertEquals(RadioInstaller.NOT_KEPT, (installer.state.value as InstallState.Failed).reason)
            assertEquals("nothing is left for the next setting to write along", null, shown)
        }
        assertEquals(0, cable.installs)
        isFull = false
        cable.result = InstallResult.Failed("pulled out", Harm.ERASED)
        installer.lookOnCable()
        runCurrent()
        installer.confirm()
        runCurrent()
        assertEquals(1, cable.installs)
        assertEquals("||T-Echo v1.0", disk)
    }

    @Test
    fun `a phone that couldn't save that the radio is done says so, and asks until it could`() = runTest {
        val installer = installer()
        installer.lookOnCable()
        runCurrent()
        // The storage fills up while the install runs.
        cable.whileInstalling = { kept.isFull = true }
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Done(null, RadioInstaller.NOT_FORGOTTEN), installer.state.value)
        assertEquals("||T-Echo v1.0", kept.text)
        repeat(2) {
            installer.leave()
            assertEquals(InstallState.CutOff("T-Echo v1.0", RadioInstaller.NOT_FORGOTTEN), installer.state.value)
        }
        // It is done, so another one can be looked for.
        installer.lookByBluetooth()
        runCurrent()
        assertTrue(installer.state.value is InstallState.Picking)
        assertEquals("a new start asks again", InstallState.CutOff("T-Echo v1.0"), installer().state.value)

        kept.isFull = false
        installer.leave()
        assertEquals(InstallState.Off, installer.state.value)
        assertEquals(null, kept.text)
    }

    @Test
    fun `a try that changed nothing says when the radio could not be forgotten`() = runTest {
        val installer = installer()
        installer.lookOnCable()
        runCurrent()
        cable.result = InstallResult.Failed("No space left.", Harm.NONE)
        cable.whileInstalling = { kept.isFull = true }
        installer.confirm()
        runCurrent()
        val told = installer.state.value as InstallState.Failed
        assertEquals("No space left.", told.reason)
        assertEquals(Harm.NONE, told.harm)
        assertEquals(RadioInstaller.NOT_FORGOTTEN, told.note)

        kept.isFull = false
        installer.leave()
        assertEquals(InstallState.Off, installer.state.value)
        assertEquals(null, kept.text)
    }

    @Test
    fun `a radio shown and cancelled is never installed on by going on with another`() = runTest {
        for (isCable in listOf(true, false)) {
            kept.isFull = false
            val installer = installer()
            installer.lookOnCable()
            runCurrent()
            cable.whileInstalling = { kept.isFull = true }
            installer.confirm()
            runCurrent()
            installer.leave()
            val before = cable.installs + bluetooth.installs.size
            if (isCable) installer.lookOnCable() else installer.pick(techo)
            runCurrent()
            assertTrue(installer.state.value is InstallState.Ready)
            installer.leave()
            kept.isFull = false
            assertTrue(installer.state.value is InstallState.CutOff)
            installer.retry()
            runCurrent()
            assertEquals("the two ways are shown", InstallState.Choosing(), installer.state.value)
            installer.confirm()
            runCurrent()
            assertEquals(before, cable.installs + bluetooth.installs.size)
            installer.leave()
            assertEquals(null, kept.text)
        }
    }

    @Test
    fun `an app that is about to restart starts no install`() = runTest {
        isRestarting = true
        val installer = installer()
        ready(installer)
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Choosing(RadioInstaller.RESTARTING), installer.state.value)
        assertEquals(emptyList<String>(), bluetooth.installs)
        assertEquals(0, running)
        assertEquals(null, kept.text)
    }

    @Test
    fun `a radio in use that can't be let go is not called erased`() = runTest {
        letGoFails = true
        val installer = installer()
        ready(installer)
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Failed(InstallWay.BLUETOOTH, "stuck", Harm.NONE, canRetry = false), installer.state.value)
        assertEquals(emptyList<String>(), bluetooth.installs)
    }

    @Test
    fun `a cable that failed is looked at anew before another try`() = runTest {
        val installer = installer()
        cable.result = InstallResult.Failed("stopped", Harm.ERASED)
        installer.lookOnCable()
        runCurrent()
        installer.confirm()
        runCurrent()
        cable.radio = null
        installer.retry()
        runCurrent()
        assertEquals(InstallState.Choosing(RadioInstaller.NOTHING_ON_CABLE), installer.state.value)
        assertEquals(1, cable.installs)
    }

    @Test
    fun `an error nobody foresaw counts as the worst`() = runTest {
        val installer = installer()
        ready(installer)
        bluetooth.result = { throw IOException("odd") }
        installer.confirm()
        runCurrent()
        assertEquals(InstallState.Failed(InstallWay.BLUETOOTH, "odd", Harm.ERASED, canRetry = true), installer.state.value)
        assertEquals("AA:01||Meshtastic fdd0", kept.text)
        assertEquals(0, running)
    }
}
