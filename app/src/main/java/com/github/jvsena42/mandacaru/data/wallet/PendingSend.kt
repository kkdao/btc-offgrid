package com.github.jvsena42.mandacaru.data.wallet

import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.bitcoindevkit.Psbt
import java.io.File
import java.util.UUID

/**
 * The transaction this phone built and showed to the signer, while it waits to be signed and
 * sent. Saved in [file] (in the app's private folder), so the check of the signed one still runs
 * if Android stops the app while the person is at the signer. Null [file] keeps it in memory.
 */
class PendingSend(private val file: File? = null) {

    /**
     * One built transaction and the wallet it spends from, read together. [id] is new for each
     * build, so two equal builds are still two drafts. [sentHex] is the signed transaction once
     * it was sent but its coins could not yet be marked spent, kept to try that again.
     * [hold] is why nothing may be sent from it now, or null.
     */
    data class Draft(
        val id: String,
        val built: BuiltSend,
        val wallet: SpendableDescriptor,
        val sentHex: String? = null,
        val hold: Hold? = null,
    )

    /** Why a draft can't be sent now. */
    enum class Hold {
        /** It doesn't match its wallet's coins, and couldn't be removed. In memory only. */
        MISMATCH,

        /**
         * Not checked against its wallet yet: a draft read back from the saved copy, or one whose
         * wallet couldn't be opened. In memory only; lifted by a check that passes.
         */
        UNCHECKED,

        /** Its saved copy says it may have been sent, but that signed transaction can't be read. */
        RECEIPT_UNREADABLE,
    }

    /** The sends that left this phone, or may have, with no word that they went. */
    val tried = TriedSends(file?.let { File(it.path + ".tried") })

    private val _draft = MutableStateFlow<Draft?>(null)
    val draft: StateFlow<Draft?> = _draft.asStateFlow()

    private val _built = MutableStateFlow<BuiltSend?>(null)
    val built: StateFlow<BuiltSend?> = _built.asStateFlow()

    private val _paid = MutableSharedFlow<List<String>>(extraBufferCapacity = PAID_BUFFER)

    /** The outputs, as script hex, of each transaction just sent ([tellPaid]). */
    val paid: SharedFlow<List<String>> = _paid.asSharedFlow()

    private val lock = Any()

    // The id of the draft being sent now: while set, nothing removes or holds that draft.
    private var sendingId: String? = null

    // A check during the send would have held or removed the draft: it is held once the send ends.
    private var checkFailedWhileSending = false

    init {
        val restored = file?.takeIf { it.exists() }?.let(::restore)
        if (restored == null) file?.let(::forget) else show(restored.first)
        // Version 0.1.0-beta kept no record of a send with no clear answer: its draft may be one.
        restored?.first?.takeIf { !restored.second && it.sentHex == null }?.let { draft ->
            tried.assume(draft, unsignedTxid(draft))
        }
    }

    /** The pending draft, or null when nothing is pending. */
    fun current(): Draft? = _draft.value

    /**
     * Keeps [send] as pending, as a new draft. Fails, keeping what was pending before, when it
     * can't be saved: a build the check would forget after a restart is not shown to the signer.
     */
    /**
     * Keeps [send] as pending only if nothing is pending: two builds finishing at once never
     * replace each other's draft, nor one still to be sent or recorded.
     */
    fun setIfNone(send: BuiltSend, wallet: SpendableDescriptor): Result<Draft> = synchronized(lock) {
        if (_draft.value != null) return Result.failure(IllegalStateException("a draft is pending"))
        set(send, wallet)
    }

    fun set(send: BuiltSend, wallet: SpendableDescriptor): Result<Draft> = synchronized(lock) {
        if (sendingId != null) return Result.failure(IllegalStateException("a draft is being sent"))
        val draft = Draft(UUID.randomUUID().toString(), send, wallet)
        runCatching { save(draft) }.map { show(draft); draft }
    }

    /**
     * Keeps [signedRawHex] with [draft], if it is still the pending one. In memory it is kept even
     * when it can't be saved, so nothing sends it again in this run; false then, or if another
     * draft is pending.
     */
    fun markSent(draft: Draft, signedRawHex: String): Boolean = synchronized(lock) {
        val now = _draft.value
        if (now?.id != draft.id) return false
        val sent = now.copy(sentHex = signedRawHex, hold = null)
        show(sent)
        runCatching { save(sent) }.isSuccess
    }

    /**
     * Marks [draft] as being sent, if it is the pending one, not held and not sent: until
     * [release], Start over doesn't remove it and no check holds or removes it, so what was
     * checked is what goes and its sent transaction has a draft to be kept with. False if not.
     */
    fun reserve(draft: Draft): Boolean = synchronized(lock) {
        val now = _draft.value?.takeIf { it.id == draft.id && sendingId == null }
        if (now == null || now.hold != null || now.sentHex != null) return false
        sendingId = draft.id
        true
    }

    /**
     * Ends the [reserve] of [draft]. If a check during the send found it wrong, or couldn't run,
     * and the draft is still pending and unsent, it is held until a check passes.
     */
    fun release(draft: Draft) = synchronized(lock) {
        if (sendingId != draft.id) return
        sendingId = null
        if (!checkFailedWhileSending) return
        checkFailedWhileSending = false
        val now = _draft.value
        if (now?.id == draft.id && now.sentHex == null) show(now.copy(hold = Hold.UNCHECKED))
    }

    /** Whether a draft is being sent now. */
    fun isSending(): Boolean = synchronized(lock) { sendingId != null }

    /**
     * Sets or lifts (null) the [Hold] of [draft] after a check, if it is still the pending one,
     * not sent and not being sent: a send while the check ran wins. A hold from the saved copy
     * is not lifted.
     */
    fun hold(draft: Draft, hold: Hold?): Boolean = synchronized(lock) {
        val now = _draft.value
        if (now?.id != draft.id || now.sentHex != null || now.hold == Hold.RECEIPT_UNREADABLE) return false
        if (sendingId == draft.id) {
            if (hold != null) checkFailedWhileSending = true
            return false
        }
        show(now.copy(hold = hold))
        true
    }

    /** Forgets [draft] after a check found it wrong, if it is still pending, unsent and not being sent. */
    fun clearUnsent(draft: Draft): Boolean = synchronized(lock) {
        val now = _draft.value
        if (now?.id != draft.id || now.sentHex != null || now.hold == Hold.RECEIPT_UNREADABLE) return false
        if (sendingId == draft.id) {
            checkFailedWhileSending = true
            return false
        }
        forgetNow()
    }

    /**
     * Keeps [built] as what [draft] shows, under the same id, if it is still the pending one and
     * not sent: for a summary worked out again from the same PSBT. Fails if it can't be saved.
     */
    fun replaceBuilt(draft: Draft, built: BuiltSend): Result<Draft> = synchronized(lock) {
        val now = _draft.value
        if (now?.id != draft.id || now.sentHex != null) return Result.failure(IllegalStateException("not pending"))
        val kept = now.copy(built = built)
        runCatching { save(kept) }.map { show(kept); kept }
    }

    /**
     * Forgets what is pending (Start over); one that may have left stays in [tried]. False, and
     * nothing forgotten, while it is being sent, or when its saved copy can't be removed: it would come back after a restart, so it stays
     * until it can.
     */
    fun clear(): Boolean = synchronized(lock) {
        if (sendingId != null) return false
        forgetNow()
    }

    /** Forgets [draft], once sent and recorded, if it is still the pending one; false if not, or on a file error. */
    fun clear(draft: Draft): Boolean = synchronized(lock) {
        if (_draft.value?.id != draft.id) return false
        forgetNow().also { if (it) tried.remove(draft.id) }
    }

    /** Says that a transaction with [scripts], as hex, as its outputs was sent: what a form still holds was paid. */
    fun tellPaid(scripts: List<String>) {
        _paid.tryEmit(scripts)
    }

    // The id a signed [draft] has too; null for a wallet whose signatures change it.
    private fun unsignedTxid(draft: Draft): String? =
        if (NATIVE_SEGWIT.none { draft.wallet.text.startsWith(it) }) {
            null
        } else {
            Psbt(draft.built.psbtBase64).use { psbt -> psbt.extractTxUncheckedFeeRate().use { it.computeTxid().toString() } }
        }

    private fun forgetNow(): Boolean {
        if (file != null && !forget(file)) return false
        show(null)
        return true
    }

    private fun show(draft: Draft?): Draft? {
        _draft.value = draft
        _built.value = draft?.built
        return draft
    }

    private fun save(draft: Draft) {
        val f = file ?: return
        val w = draft.wallet
        saveWhole(f, gson.toJson(Saved(draft.id, draft.built, w.text, w.network.name, w.hasKeyOrigin, draft.sentHex, keepsTried = true)))
    }

    // An empty file reads as nothing pending, so a copy that won't delete is emptied instead.
    private fun forget(f: File): Boolean =
        !f.exists() || f.delete() || runCatching { f.writeText("") }.isSuccess

    /**
     * The saved draft, or null when it is unreadable or its parts don't agree: the wallet must
     * be usable, and the PSBT must spend exactly the coins and amounts the saved summary shows
     * and pay exactly its addresses and amounts, with the same fee. Which outputs are the
     * wallet's own is checked again once the wallet is open ([OfflineSend.describe]). With it,
     * whether the version that saved it kept a record of its sends in [tried].
     */
    @Suppress("ReturnCount")
    private fun restore(f: File): Pair<Draft, Boolean>? {
        val saved = runCatching { gson.fromJson(f.readText(), Saved::class.java) }.getOrNull() ?: return null
        val built = saved.built ?: return null
        val network = saved.network?.let(::bdkNetworkNamed) ?: return null
        val wallet = saved.descriptor?.let { SpendableDescriptor.check(it, network) as? SpendableCheck.Usable }
            ?.descriptor ?: return null
        val agrees = runCatching {
            Psbt(built.psbtBase64).use { psbt ->
                val fromPsbt = OfflineSend.coinsAndPayments(psbt, network)
                fromPsbt.first == built.inputs &&
                    fromPsbt.second == built.outputs.map { it.address to it.sats } &&
                    built.feeSats == built.inputs.sumOf { it.sats } - built.outputs.sumOf { it.sats } &&
                    // Outputs above inputs is no transaction a node takes.
                    built.feeSats > 0
            }
        }.getOrDefault(false)
        if (!agrees) return null
        // A kept sent transaction must be this build, signed. One that isn't may still mean it
        // went, so the draft is held rather than offered to send.
        val sentHex = saved.sentHex?.takeIf {
            runCatching { BuiltMatch.differences(it, built, wallet).isEmpty() }.getOrDefault(false)
        }
        val hold = when {
            saved.sentHex != null && sentHex == null -> Hold.RECEIPT_UNREADABLE
            // Read back, it is checked against its wallet before it goes to the signer or is sent.
            sentHex == null -> Hold.UNCHECKED
            else -> null
        }
        return Draft(saved.id ?: UUID.randomUUID().toString(), built, wallet, sentHex, hold) to saved.keepsTried
    }

    private data class Saved(
        val id: String?,
        val built: BuiltSend?,
        val descriptor: String?,
        val network: String?,
        val hasKeyOrigin: Boolean,
        val sentHex: String?,
        /** False in a file from a version that kept no [tried]. */
        val keepsTried: Boolean,
    )

    private companion object {
        val gson = Gson()
        const val PAID_BUFFER = 8

        // Their signatures stay out of the transaction id.
        val NATIVE_SEGWIT = listOf("wpkh(", "tr(")
    }
}
