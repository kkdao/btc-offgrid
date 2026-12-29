package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.offgrid.RNodeBluetooth.Companion.launchReading
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.IOException

class RNodeBluetoothTest {
    /** Kable's kinds for what Android turns down are an IllegalStateException, not an IOException. */
    @Test
    fun `whatever ends the reading, the app goes on`() = runTest {
        for (error in listOf(IllegalStateException("turned down"), IOException("lost"))) {
            val uncaught = mutableListOf<Throwable>()
            val scope = CoroutineScope(
                SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, e -> uncaught += e }
            )
            val isReading = CompletableDeferred<Boolean>()
            val got = mutableListOf<Int>()
            scope.launchReading(
                flow {
                    emit(byteArrayOf(1))
                    throw error
                },
                isReading,
            ) { got += it.size }.join()

            assertEquals(listOf(1), got)
            assertFalse(isReading.await())
            assertEquals(emptyList<Throwable>(), uncaught)
        }
    }
}
