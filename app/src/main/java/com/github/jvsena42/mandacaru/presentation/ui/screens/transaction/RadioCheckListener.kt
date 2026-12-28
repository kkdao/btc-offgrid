package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One press of "send by radio": the [exit] it goes to, its transaction and the number of the press. */
data class RadioPress(val exit: RadioId, val sessionId: Int, val attempt: Int)

/**
 * Listens for what the exit's server test said about the transaction being sent by radio. It
 * comes beside the exit's answer, in no set order, so listening starts before the first part
 * and goes on a while after the send ended. Only one press is listened for at a time, and a
 * late note about an earlier press of the same transaction is not this one's.
 */
class RadioCheckListener(private val link: RadioLink) {
    private var job: Job? = null

    /** Listens from now until [LATE_NOTE_MS] after [send], the press's own job, has ended. */
    fun start(scope: CoroutineScope, dispatcher: CoroutineDispatcher, press: RadioPress, send: Job, onCheck: (CheckNote) -> Unit) {
        job?.cancel()
        job = scope.launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            val listening = launch(start = CoroutineStart.UNDISPATCHED) {
                link.incomingFromExit.collect { message ->
                    if (message.from != press.exit || !message.encrypted) return@collect
                    val checked = OffgridCodec.decode(message.bytes) as? OffgridMessage.Checked ?: return@collect
                    if (checked.sessionId == press.sessionId && checked.attempt == press.attempt) onCheck(checked.note)
                }
            }
            send.join()
            delay(LATE_NOTE_MS)
            listening.cancel()
        }
    }

    companion object {
        /** The note leaves the exit beside its answer, so by then it has come or it won't. */
        const val LATE_NOTE_MS = 2 * 60 * 1000L
    }
}
