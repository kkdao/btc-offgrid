package com.github.jvsena42.mandacaru.data.floresta

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.google.gson.Gson
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files

/** A broadcast to a named node goes to that node's port with its cookie, whatever settings say. */
class FlorestaRpcSendToNodeTest {

    private val dir: File = Files.createTempDirectory("rpc-test").toFile()
    private val servers = mutableListOf<HttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.stop(0) }
        dir.deleteRecursively()
    }

    /** A local server that records each request's Authorization header and answers with a txid. */
    private fun server(seen: MutableList<String?>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                seen.add(exchange.requestHeaders.getFirst("Authorization"))
                val body = """{"jsonrpc":"2.0","id":1,"result":"the-txid"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
            servers.add(this)
        }

    private fun cookie(name: String, text: String) = File(dir, name).apply { writeText(text) }

    @Test
    fun `a broadcast to a node uses its port and cookie, not the settings port`() = runBlocking {
        val atSettingsPort = mutableListOf<String?>()
        val atNode = mutableListOf<String?>()
        val settingsServer = server(atSettingsPort)
        val nodeServer = server(atNode)
        val preferences = MapPreferences().apply {
            strings[PreferenceKeys.CURRENT_RPC_PORT] = settingsServer.address.port.toString()
        }
        val otherCookie = cookie("other", "other:secret")
        val rpc = FlorestaRpcImpl(Gson(), preferences) { otherCookie }
        val node = RunningNode("BITCOIN", nodeServer.address.port.toString(), cookie("node", "__cookie__:abc"))

        val result = rpc.sendRawTransactionTo(node, "deadbeef").first()

        assertEquals("the-txid", result.getOrThrow().result)
        assertEquals(listOf(Credentials.basic("__cookie__", "abc")), atNode)
        assertTrue("nothing went to the settings port", atSettingsPort.isEmpty())
    }
}
