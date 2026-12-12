package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import android.util.Log
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.wallet.BuiltMatch
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction

/** Marks the coins of a sent transaction spent in the wallet here that has them. */
class SentRecorder(
    private val pending: PendingSend,
    private val onBuiltSent: suspend (descriptor: SpendableDescriptor, signedRawHex: String) -> Result<Unit>,
    private val onScannedSent: suspend (signedRawHex: String) -> Boolean,
) {
    /** After [decoded] was sent: its coins are marked spent in the wallet that has them, if one here does. */
    suspend fun record(decoded: DecodedTransaction, draft: PendingSend.Draft?): String? {
        pending.tellPaid(decoded.outputs.map { it.scriptHex })
        if (draft != null) return recordIfBuilt(decoded.rawHex.trim(), draft)
        // Not found out: it stays as maybe sent, so a later build still can't pay beside it.
        if (runSuspendCatching { onScannedSent(decoded.rawHex.trim()) }.getOrDefault(false)) pending.tried.removeSent(decoded.txid)
        return null
    }

    /**
     * After [signedRawHex] was sent: if it is the transaction of [draft], its coins are marked
     * spent in the wallet and the Send card starts over. If the wallet can't record it, the
     * draft stays and the returned text says so; a send that may not have gone keeps it too.
     */
    private suspend fun recordIfBuilt(signedRawHex: String, draft: PendingSend.Draft): String? {
        if (BuiltMatch.differences(signedRawHex, draft.built, draft.wallet).isNotEmpty()) return null
        // Kept with the draft first, before the wallet is waited for: if the app stops or the
        // wallet can't record it, Read the coins again on the Send card records it later.
        val kept = pending.markSent(draft, signedRawHex)
        val recorded = runSuspendCatching { onBuiltSent(draft.wallet, signedRawHex).getOrThrow() }
        recorded.exceptionOrNull()?.let { e ->
            Log.e(TAG, "recording the sent transaction failed", e)
            return "It was sent, but the wallet on this phone couldn't mark its coins spent (${e.message})." +
                if (kept) {
                    " Tap Read the coins again on the Send card to try again, and build nothing new until it works."
                } else {
                    " Tap Read the coins again on the Send card now: this phone couldn't save that it was sent," +
                        " so after a restart the same coins may be picked again."
                }
        }
        // Recorded but not cleared: it stays as sent, so the Send card offers no new send of it.
        if (!pending.clear(draft)) {
            Log.w(TAG, "the sent draft was not cleared")
            if (!kept) {
                return "It was sent and its coins are marked spent, but this phone couldn't save that it was sent." +
                    " Nothing more is sent from it now; after a restart, don't send it again."
            }
        }
        return null
    }

    private companion object {
        const val TAG = "SentRecorder"
    }
}
