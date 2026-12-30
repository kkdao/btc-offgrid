package com.github.jvsena42.mandacaru.domain.offgrid

import java.io.ByteArrayOutputStream

/**
 * Joins [OffgridMessage.TxPart]s arriving at an exit back into transactions. Parts come from
 * strangers' radios, so everything here is bounded: [MAX_PER_SENDER] unfinished presses per
 * sender, [MAX_SESSIONS] in all, [TxChunker.MAX_TX_BYTES] per transaction and [timeoutMs] to
 * finish one. A sender holds two so a late part of an earlier press does not end the next
 * one. A transaction is handed on only when its bytes hash back to the session id.
 *
 * An exit that asks for stamps joins only a press its sender opened with a stamped
 * [OffgridMessage.Open]: see [open] and the last parameter of [accept].
 *
 * Not thread safe: call it from one coroutine.
 */
class TxReassembler(
    /** Senders whose unfinished sends are dropped last when there is no room. */
    private val isKept: (RadioId) -> Boolean = { false },
    private val timeoutMs: Long = TIMEOUT_MS,
    private val nowMs: () -> Long,
) {

    sealed interface Outcome {
        /** Stored, or a repeat of a part already held; more parts are needed. */
        data class Waiting(val received: Int, val count: Int) : Outcome

        /** Every part arrived and the bytes match the session id. */
        class Complete(
            val sessionId: Int,
            val rawTx: ByteArray,
            val attempt: Int = 0,
            val network: Int = OffgridNetwork.BITCOIN.code,
        ) : Outcome

        /**
         * The part was refused. Unless the reason is [DropReason.BAD_PART] or
         * [DropReason.NOT_OPENED], so was its session.
         */
        data class Dropped(val reason: DropReason) : Outcome
    }

    enum class DropReason { BAD_PART, MISMATCH, TOO_LARGE, DAMAGED, NOT_OPENED }

    /** One press's parts: parts of different presses, or naming different networks, are never joined. */
    private class Session(val id: Int, val attempt: Int, val count: Int, val network: Int, val startedMs: Long) {
        val parts = HashMap<Int, ByteArray>()
        var bytes = 0
    }

    private data class Key(val sender: RadioId, val sessionId: Int, val attempt: Int)

    /** Oldest session first. */
    private val sessions = LinkedHashMap<Key, Session>()

    /**
     * Makes room for the parts of the press [opening] names, with its part count and network.
     * A press that already has room keeps what it holds. When all room is held by kept senders,
     * one that is not kept gets none.
     */
    fun open(sender: RadioId, opening: OffgridMessage.Open) {
        if (opening.count !in 1..OffgridCodec.MAX_PARTS) return
        dropExpired()
        makeSession(Key(sender, opening.sessionId, opening.attempt), opening.count, opening.network)
    }

    /**
     * @param onlyOpened when true a part is stored only for a press that [open] made room for,
     * and any other is dropped with nothing kept.
     */
    fun accept(sender: RadioId, part: OffgridMessage.TxPart, onlyOpened: Boolean = false): Outcome {
        if (!isWellFormed(part)) return Outcome.Dropped(DropReason.BAD_PART)
        dropExpired()
        val key = Key(sender, part.sessionId, part.attempt)
        val session = (if (onlyOpened) sessions[key] else makeSession(key, part.count, part.network))
            ?: return Outcome.Dropped(DropReason.NOT_OPENED)
        val reason = store(session, part)
        if (reason != null) {
            sessions.remove(key)
            return Outcome.Dropped(reason)
        }
        if (session.parts.size < session.count) {
            return Outcome.Waiting(session.parts.size, session.count)
        }
        sessions.remove(key)
        val rawTx = join(session)
        return if (TxChunker.sessionIdOf(rawTx) == session.id) {
            Outcome.Complete(session.id, rawTx, session.attempt, session.network)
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
        sessions.values.removeAll { now - it.startedMs >= timeoutMs }
    }

    /**
     * The session of this press. A new one first makes room by dropping the oldest of a sender
     * that is not kept. With none of those left, a kept sender's drops the oldest of all, and
     * any other gets null.
     */
    private fun makeSession(key: Key, count: Int, network: Int): Session? {
        sessions[key]?.let { return it }
        val ofSender = sessions.keys.filter { it.sender == key.sender }
        if (ofSender.size >= MAX_PER_SENDER) sessions.remove(ofSender.first())
        if (sessions.size >= MAX_SESSIONS) {
            val oldest = sessions.keys.firstOrNull { !isKept(it.sender) } ?: sessions.keys.first().takeIf { isKept(key.sender) }
            sessions.remove(oldest ?: return null)
        }
        return Session(key.sessionId, key.attempt, count, network, nowMs()).also { sessions[key] = it }
    }

    /** Returns why the session must be dropped, or null when the part is stored or a repeat. */
    private fun store(session: Session, part: OffgridMessage.TxPart): DropReason? {
        if (part.count != session.count || part.network != session.network) return DropReason.MISMATCH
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
        const val MAX_PER_SENDER = 2
        const val MAX_SESSIONS = 16
        const val TIMEOUT_MS = 5 * 60 * 1000L
    }
}
