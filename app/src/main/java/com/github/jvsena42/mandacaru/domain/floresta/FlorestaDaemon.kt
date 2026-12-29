package com.github.jvsena42.mandacaru.domain.floresta

import com.github.jvsena42.mandacaru.domain.settings.TorRoute
import java.io.File

interface FlorestaDaemon {
    suspend fun start()
    suspend fun stop()

    /**
     * Stops the node before the process ends. Waits for a start in progress to finish rather
     * than killing it mid-write, and no start runs after it: the process is going away.
     */
    suspend fun stopForExit() = stop()
    fun isRunning(): Boolean

    /** The Tor route the running node was started with, or null when it connects directly. */
    fun runningTorRoute(): TorRoute? = null

    /** What the running node was started with, read as one, or null while it isn't running. */
    fun runningNode(): RunningNode? = null

    /** The JSON-RPC cookie the running node wrote, or null while it isn't running. */
    fun rpcCookieFile(): File?

    /**
     * The node's log for the network it runs on, or the network picked in Settings while it
     * is stopped. Each network keeps its own log, so this is never another network's.
     */
    suspend fun logFile(): File? = null

    suspend fun dumpUtreexoState(): Result<String>

    /** Must be called after [stopForExit] has returned. Wipes chaindata + cfilters, preserves the wallet DB. */
    suspend fun prepareForSnapshotImport(): Result<Unit>
}

/**
 * One started node: the network setting name it runs, the RPC port it listens on, the cookie
 * it writes, its Electrum server's host:port and the year it looks for coins from, null on a
 * network with no such year. Read together, so a request checked against
 * [network] goes to that same node.
 */
data class RunningNode(
    val network: String,
    val rpcPort: String,
    val cookieFile: File,
    val electrumAddress: String = "",
    val walletYear: Int? = null,
)
