package com.github.jvsena42.mandacaru.data.offgrid

/** One connection to a radio, from [open] to [close]. A new one needs a new object. */
interface RNodeConnection : RNodePort {
    /** Connects and starts reading. Throws [java.io.IOException] when the radio could not be reached or paired. */
    suspend fun open()

    /** Returns when the connection is gone. */
    suspend fun awaitLost()

    suspend fun close()
}
