package com.github.jvsena42.mandacaru.data.offgrid

/** What the Reticulum library tells the app. Called from the library's own thread: return at once. */
interface ReticulumEvents {
    /** An exit announced itself. [key] is its public key as hex, which [id] is worked out from. */
    fun onExit(id: String, key: String, linkCost: Double)

    /** A message from [from], which proved that it holds [key]. */
    fun onMessage(from: String, key: String, bytes: ByteArray)

    fun onLog(line: String)
}

/** How the library says a send ended. */
enum class ReticulumSend {
    DELIVERED,

    /** The other side did not open a link, or it is gone. Nothing of the message went out. */
    NO_LINK,

    /** The other side's key is not known. Nothing went out. */
    UNKNOWN,

    /** Nothing went out. */
    TOO_LARGE,

    /** The message may have gone out, and may have arrived. */
    NOT_CONFIRMED,
}

/** This phone on the Reticulum network, as a sender or as an exit, until [stop]. */
interface ReticulumNode {
    /** What the other side knows this phone by, as hex. */
    val id: String

    /** Takes one packet the radio heard. */
    fun receive(packet: ByteArray)

    /**
     * Sends [bytes] to [to] and waits for its signed confirmation. Blocks the thread for up to
     * [timeoutMs], and as an exit only answers a phone that wrote to this one.
     */
    fun send(to: String, bytes: ByteArray, timeoutMs: Long): ReticulumSend

    fun stop()
}

/** A sender keeps one link open at a time and takes none from others. */
interface ReticulumSender : ReticulumNode {
    /** Makes an exit known that announced itself in an earlier run. */
    fun remember(exit: KnownExit)

    /** Ends the [send] that waits now, if any. */
    fun cancelSend()
}

interface ReticulumExit : ReticulumNode {
    /**
     * The proof of work the announces carry, for the app to keep. Finding it takes long. Null
     * when it was not found within [timeoutMs]; the search goes on and a later call returns it.
     */
    fun stamp(timeoutMs: Long): ByteArray?

    /** Tells every radio in reach that this exit is here. Throws while the proof of work is not found. */
    fun announce()
}

/** Starts this phone on the network. [send] takes each packet for the radio and throws when it cannot. */
interface ReticulumLibrary {
    fun newKey(): ByteArray
    fun sender(key: ByteArray, events: ReticulumEvents, send: (ByteArray) -> Unit): ReticulumSender
    fun exit(key: ByteArray, stamp: ByteArray, events: ReticulumEvents, send: (ByteArray) -> Unit): ReticulumExit
}
