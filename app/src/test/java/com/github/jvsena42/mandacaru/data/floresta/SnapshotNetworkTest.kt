package com.github.jvsena42.mandacaru.data.floresta

import com.florestad.Network
import org.junit.Assert.assertEquals
import org.junit.Test

class SnapshotNetworkTest {

    @Test
    fun `an imported snapshot is used on its own network only`() {
        val tags = mapOf(
            Network.BITCOIN to "bitcoin", Network.SIGNET to "signet", Network.TESTNET to "testnet",
            Network.TESTNET4 to "testnet4", Network.REGTEST to "regtest",
        )
        for ((of, tag) in tags) for (picked in tags.keys) {
            assertEquals(of == picked, isSnapshotOf(picked.name.lowercase(), """{"version":1,"network":"$tag","height":1}"""))
        }
        for (text in listOf("", "{}", "no json")) assertEquals(false, isSnapshotOf("bitcoin", text))
    }
}
