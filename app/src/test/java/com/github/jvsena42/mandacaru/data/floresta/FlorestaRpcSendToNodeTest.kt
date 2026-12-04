package com.github.jvsena42.mandacaru.data.floresta

import com.github.jvsena42.mandacaru.data.NodeNotReadyException
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.google.gson.Gson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files

/** A broadcast to a named node goes to that node's port with its cookie, whatever settings say. */
class FlorestaRpcSendToNodeTest {

    private class Seen(val method: String, val authorization: String?, val body: String)

    private val dir: File = Files.createTempDirectory("rpc-test").toFile()
    private val servers = mutableListOf<HttpServer>()

    private val atSettingsPort = mutableListOf<Seen>()
    private val atNode = mutableListOf<Seen>()
    private val settingsServer = server(atSettingsPort)
    private val nodeServer = server(atNode)

    private val settingsCookie = cookie("settings", "settings:secret")
    private val preferences = MapPreferences().apply {
        strings[PreferenceKeys.CURRENT_RPC_PORT] = settingsServer.address.port.toString()
    }
    private val rpc = FlorestaRpcImpl(Gson(), preferences) { settingsCookie }
    private val node = RunningNode("BITCOIN", nodeServer.address.port.toString(), cookie("node", "__cookie__:abc"))

    @After
    fun tearDown() {
        servers.forEach { it.stop(0) }
        dir.deleteRecursively()
    }

    /** A local server that records each request and answers with a txid, or as [answer] says. */
    private fun server(
        seen: MutableList<Seen>,
        answer: (HttpExchange) -> Unit = { exchange -> reply(exchange, 200, """{"jsonrpc":"2.0","id":1,"result":"the-txid"}""") },
    ): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val body = exchange.requestBody.use { String(it.readBytes()) }
                seen.add(Seen(exchange.requestMethod, exchange.requestHeaders.getFirst("Authorization"), body))
                answer(exchange)
            }
            start()
            servers.add(this)
        }

    private fun reply(exchange: HttpExchange, code: Int, text: String) {
        val body = text.toByteArray()
        exchange.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong())
        exchange.responseBody.use { if (body.isNotEmpty()) it.write(body) }
    }

    private fun cookie(name: String, text: String) = File(dir, name).apply { writeText(text) }

    @Test
    fun `a broadcast to a node posts the transaction to its port with its cookie`() = runBlocking {
        val result = rpc.sendRawTransactionTo(node, "deadbeef").first()

        assertEquals("the-txid", result.getOrThrow().result)
        val request = atNode.single()
        assertEquals("POST", request.method)
        assertEquals(Credentials.basic("__cookie__", "abc"), request.authorization)
        val json = JSONObject(request.body)
        assertEquals("sendrawtransaction", json.getString("method"))
        assertEquals("deadbeef", json.getJSONArray("params").getString(0))
        assertTrue("nothing went to the settings port", atSettingsPort.isEmpty())
    }

    @Test
    fun `the phone's own broadcast still goes to the settings port with the usual cookie`() = runBlocking {
        val result = rpc.sendRawTransaction("deadbeef").first()

        assertEquals("the-txid", result.getOrThrow().result)
        assertEquals(Credentials.basic("settings", "secret"), atSettingsPort.single().authorization)
        assertTrue(atNode.isEmpty())
    }

    /** A cookie that is there when first looked at and gone after, as if the node restarted. */
    private class GoneAfterFirstLook(path: String) : File(path) {
        private var looks = 0
        override fun isFile(): Boolean = ++looks == 1 && super.isFile()
    }

    /** A cookie the node's folder lists but that cannot be opened. */
    private class Unopenable(path: String) : File(path) {
        override fun isFile(): Boolean = true
    }

    @Test
    fun `the cookie checked is the cookie sent`() = runBlocking {
        val once = GoneAfterFirstLook(cookie("once", "__cookie__:abc").path)

        val result = rpc.sendRawTransactionTo(node.copy(cookieFile = once), "deadbeef").first()

        assertEquals("the-txid", result.getOrThrow().result)
        assertEquals(Credentials.basic("__cookie__", "abc"), atNode.single().authorization)
    }

    @Test
    fun `nothing is posted to a node whose cookie is missing or unreadable`() = runBlocking {
        val cookies = listOf(
            File(dir, "missing"),
            cookie("broken", "no-colon"),
            cookie("no-password", "__cookie__:"),
            cookie("no-user", ":abc"),
            Unopenable(File(dir, "unopenable").path),
        )
        for (cookieFile in cookies) {
            val result = rpc.sendRawTransactionTo(node.copy(cookieFile = cookieFile), "deadbeef").first()

            assertTrue("got $result", result.exceptionOrNull() is NodeNotReadyException)
        }
        assertTrue(atNode.isEmpty())
        assertTrue(atSettingsPort.isEmpty())
    }

    @Test
    fun `the phone's own broadcast with a cookie that cannot be opened sends nothing`() = runBlocking {
        val unopenable = Unopenable(File(dir, "unopenable").path)
        val phone = FlorestaRpcImpl(Gson(), preferences) { unopenable }

        val result = phone.sendRawTransaction("deadbeef").first()

        val error = result.exceptionOrNull()
        assertTrue("got $result", error is NodeNotReadyException)
        assertTrue("the read error is kept", error?.cause is java.io.IOException)
        assertTrue(atSettingsPort.isEmpty())
    }

    @Test
    fun `each request carries the cookie of that moment`() = runBlocking {
        rpc.sendRawTransaction("deadbeef").first()
        settingsCookie.writeText("settings:rotated")
        rpc.sendRawTransaction("deadbeef").first()

        assertEquals(
            listOf(Credentials.basic("settings", "secret"), Credentials.basic("settings", "rotated")),
            atSettingsPort.map { it.authorization },
        )
    }

    @Test
    fun `a broadcast is never redirected`() = runBlocking {
        val elsewhere = mutableListOf<Seen>()
        val target = server(elsewhere)
        val atOrigin = mutableListOf<Seen>()
        val redirecting = server(atOrigin) { exchange ->
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${target.address.port}/")
            reply(exchange, 307, "")
        }

        val result = rpc.sendRawTransactionTo(node.copy(rpcPort = redirecting.address.port.toString()), "deadbeef").first()

        assertTrue("got $result", result.isFailure)
        assertEquals("POST", atOrigin.single().method)
        assertTrue("the redirect was not followed", elsewhere.isEmpty())
    }
}
