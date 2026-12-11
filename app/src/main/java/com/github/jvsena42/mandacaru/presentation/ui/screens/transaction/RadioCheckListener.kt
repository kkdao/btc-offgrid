package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Listens for what the exit's server test said about the transaction being sent by radio. It
 * comes beside the exit's answer, in no set order, so listening starts before the first part.
 * Only one transaction is listened for at a time.
 */
class RadioCheckListener(private val link: RadioLink) {
    private var job: Job? = null

    fun start(scope: CoroutineScope, dispatcher: CoroutineDispatcher, exit: Long, sessionId: Int, onCheck: (CheckNote) -> Unit) {
        job?.cancel()
        job = scope.launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(LISTEN_MS) {
                link.incoming.collect { message ->
                    if (message.from != exit || !message.encrypted) return@collect
                    val checked = OffgridCodec.decode(message.bytes) as? OffgridMessage.Checked ?: return@collect
                    if (checked.sessionId == sessionId) onCheck(checked.note)
                }
            }
        }
    }

    private companion object {
        /** Long enough for every part, a second ask and the answer, and no longer. */
        const val LISTEN_MS = 10 * 60 * 1000L
    }
}
