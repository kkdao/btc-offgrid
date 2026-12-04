package com.github.jvsena42.mandacaru.domain.offgrid

import java.io.ByteArrayOutputStream

/**
 * Joins [OffgridMessage.TxPart]s arriving at an exit back into transactions. Parts come from
 * strangers' radios, so everything here is bounded: one unfinished transaction per sender,
 * [MAX_SENDERS] senders, [TxChunker.MAX_TX_BYTES] per transaction and [TIMEOUT_MS] to finish
 * one. A transaction is handed on only when its bytes hash back to the session id.
 *
 * Not thread safe: call it from one coroutine.
 */
class TxReassembler(private val nowMs: () -> Long) {

    sealed interface Outcome {
        /** Stored, or a repeat of a part already held; more parts are needed. */
        data class Waiting(val received: Int, val count: Int) : Outcome

        /** Every part arrived and the bytes match the session id. */
        class Complete(val sessionId: Int, val rawTx: ByteArray, val attempt: Int = 0) : Outcome

        /** The part was refused. Unless the reason is [DropReason.BAD_PART], so was its session. */
        data class Dropped(val reason: DropReason) : Outcome
    }

    enum class DropReason { BAD_PART, MISMATCH, TOO_LARGE, DAMAGED }

    /** One press's parts: parts of different presses are never joined. */
    private class Session(val id: Int, val attempt: Int, val count: Int, val startedMs: Long) {
        val parts = HashMap<Int, ByteArray>()
        var bytes = 0
    }

    /** Keyed by the sender's radio id, oldest session first. */
    private val sessions = LinkedHashMap<Long, Session>()

    fun accept(sender: Long, part: OffgridMessage.TxPart): Outcome {
        if (!isWellFormed(part)) return Outcome.Dropped(DropReason.BAD_PART)
        dropExpired()
        val session = sessionFor(sender, part)
        val reason = store(session, part)
        if (reason != null) {
            sessions.remove(sender)
            return Outcome.Dropped(reason)
        }
        if (session.parts.size < session.count) {
            return Outcome.Waiting(session.parts.size, session.count)
        }
        sessions.remove(sender)
        val rawTx = join(session)
        return if (TxChunker.sessionIdOf(rawTx) == session.id) {
            Outcome.Complete(session.id, rawTx, session.attempt)
        } else {
            Outcome.Dropped(DropReason.DAMAGED)
        }
    }

    private fun isWellFormed(part: OffgridMessage.TxPart): Boolean =
        part.count in 1..OffgridCodec.MAX_PARTS &&
            part.index in 0 until part.count &&
            part.data.isNotEmpty() &&
            part.data.size <= OffgridCodec.MAX_MESSAGE_BYTES - OffgridCodec.TX_PART_HEADER_BYTES

    private fun dropExpired() {
        val now = nowMs()
        sessions.values.removeAll { now - it.startedMs >= TIMEOUT_MS }
    }

    /** The sender's session for this transaction; a part of another transaction starts over. */
    private fun sessionFor(sender: Long, part: OffgridMessage.TxPart): Session {
        sessions[sender]?.takeIf { it.id == part.sessionId && it.attempt == part.attempt }?.let { return it }
        sessions.remove(sender)
        if (sessions.size >= MAX_SENDERS) sessions.remove(sessions.keys.first())
        return Session(part.sessionId, part.attempt, part.count, nowMs()).also { sessions[sender] = it }
    }

    /** Returns why the session must be dropped, or null when the part is stored or a repeat. */
    private fun store(session: Session, part: OffgridMessage.TxPart): DropReason? {
        if (part.count != session.count) return DropReason.MISMATCH
        val held = session.parts[part.index]
        if (held != null) {
            return if (held.contentEquals(part.data)) null else DropReason.MISMATCH
        }
        if (session.bytes + part.data.size > TxChunker.MAX_TX_BYTES) return DropReason.TOO_LARGE
        session.parts[part.index] = part.data.copyOf()
        session.bytes += part.data.size
        return null
    }

    private fun join(session: Session): ByteArray {
        val out = ByteArrayOutputStream(session.bytes)
        for (index in 0 until session.count) out.write(session.parts.getValue(index))
        return out.toByteArray()
    }

    companion object {
        const val MAX_SENDERS = 16
        const val TIMEOUT_MS = 5 * 60 * 1000L
    }
}
