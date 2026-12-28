package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import kotlinx.coroutines.withTimeoutOrNull
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.TxChunker
import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.data.NodeNotReadyException
import com.github.jvsena42.mandacaru.data.NodeRejectedException
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.wallet.BuiltMatch
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.QrTransactionScanner
import com.github.jvsena42.mandacaru.domain.scan.ScanState
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.tooLongToShow
import com.github.jvsena42.mandacaru.domain.scan.withAddresses
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

@Suppress("LongParameterList")
class TransactionViewModel(
    private val florestaRpc: FlorestaRpc,
    private val qrScanner: QrTransactionScanner,
    private val transactionDecoder: TransactionDecoder,
    private val radioLink: RadioLink,
    private val offgridSettings: OffgridSettings,
    private val radioLog: RadioLog,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** A transaction built on this phone: a signed one must be that one, or nothing is sent. */
    private val pending: PendingSend = PendingSend(),
    /** Marks the coins of a sent transaction built here as spent in the wallet [descriptor]. */
    onBuiltSent: suspend (descriptor: SpendableDescriptor, signedRawHex: String) -> Result<Unit> =
        { _, _ -> Result.success(Unit) },
    /**
     * Marks the coins of a sent transaction not built here as spent in the kept wallet that has
     * them, if one does; false when that couldn't be found out.
     */
    onScannedSent: suspend (signedRawHex: String) -> Boolean = { true },
    /** Whether a transaction not built here spends a kept wallet's coins with a signature that isn't valid for them. */
    private val hasBadSignature: suspend (signedRawHex: String) -> Boolean = { false },
    /** The node running on this phone; a local broadcast checks its network and posts to it. */
    private val runningNode: () -> RunningNode? = { null },
) : ViewModel() {

    private val _uiState = MutableStateFlow(TransactionUiState())
    val uiState = _uiState.asStateFlow()

    private var searchJob: Job? = null
    private var scanErrorJob: Job? = null
    private var decodeJob: Job? = null
    @Volatile
    private var radioJob: Job? = null
    private val checks = RadioCheckListener(radioLink)
    private val recorder = SentRecorder(pending, onBuiltSent, onScannedSent)

    // Counts scanner openings: a scan belongs to the opening it was made in.
    private var scannerOpenings = 0

    // Numbers the send notice cards.
    private var noticeIds = 0L

    init {
        viewModelScope.launch {
            offgridSettings.nodeOff.collect { isNodeOff -> _uiState.update { it.copy(isNodeOff = isNodeOff == true) } }
        }
        viewModelScope.launch {
            // Its draft no longer waits to be recorded: a note asking for that no longer applies.
            pending.draft.collect { dropStaleRecordNote() }
        }
    }

    fun onAction(action: TransactionAction) {
        when (action) {
            is TransactionAction.OnSearchChanged -> {
                _uiState.update {
                    it.copy(transactionId = action.transactionId, errorMessage = "")
                }
                debouncedSearch()
            }
            // Only the text that was shown: a newer one waiting behind it stays.
            is TransactionAction.ClearSnackBarMessage -> _uiState.update { it.withoutMessage(action.shown) }
            is TransactionAction.ClearBroadcastResult -> _uiState.update { it.withoutResult(action.shown) }
            is TransactionAction.OnDismissSendNotice -> _uiState.update {
                it.copy(sendNotices = it.sendNotices.filterNot { notice -> notice.id == action.id })
            }
            TransactionAction.OnDismissRecordNote -> _uiState.update { it.copy(recordNote = null) }
            is TransactionAction.OnRawTxChanged -> {
                _uiState.update { it.copy(rawTxHex = action.rawTx, broadcastResult = "") }
            }
            TransactionAction.OnClickBroadcast -> broadcastPasted(_uiState.value.rawTxHex)
            TransactionAction.OnClickScan -> openScanner()
            TransactionAction.OnDismissScanner -> closeScanner()
            is TransactionAction.OnQrFrameScanned -> handleScannedFrame(action.payload, action.opening)
            // Typed into the scanner that is open now.
            is TransactionAction.OnScanPasteSubmitted -> handleScannedFrame(action.text, _uiState.value.scannerOpening)
            TransactionAction.OnConfirmBroadcast -> {
                // The exit said it sent this one: the sheet sends it no more.
                val decoded = _uiState.value.takeUnless { it.isRadioResultGood }?.decodedTx ?: return
                broadcastChecked(decoded, submitted = null, isStaged = true)
            }
            TransactionAction.OnSendByRadio -> sendByRadio()
            is TransactionAction.OnPayAgain -> onPayAgain(action.yes)
            TransactionAction.OnStopRadioSend -> radioJob?.cancel()
            TransactionAction.OnDismissConfirmation -> closeConfirmation()
        }
    }

    /**
     * Sends the scanned transaction to the chosen exit by radio. The transaction id the exit
     * answers with is compared with the one this phone computed from the scanned transaction.
     */
    private fun sendByRadio(allowed: String? = null) {
        val state = _uiState.value
        val decoded = state.decodedTx ?: return
        // The exit said it sent this one: the sheet sends it no more, and its answer stays.
        if (state.isBusyOrSent) return
        val exit = offgridSettings.exitId.value
        val payload = radioPayload(decoded)
        // Read once here: what is checked is what gets recorded once the exit says it sent it.
        val draft = pending.current()
        val problem = radioProblem(state, decoded, draft, hasExit = exit != null, hasPayload = payload != null)
        val ask = if (problem == null) pending.askBefore(decoded, draft, allowed, SendWay.RADIO) else null
        if (ask != null) return _uiState.update { it.copy(payAgain = ask) }
        // What was checked is what goes: nothing removes or holds the draft until this send ends.
        val reserved = problem == null && (draft == null || pending.reserve(draft))
        if (!reserved || exit == null || payload == null) {
            _uiState.update {
                // That it waits to be recorded is told on the draft's note; the exit's answer stays.
                if (problem == ALREADY_SENT) {
                    it.waitingNote(draft)
                } else {
                    it.copy(radioResult = problem ?: CHANGED_NOW, radioResultExit = null, isRadioResultGood = false)
                }
            }
            // A draft recorded since it was read leaves no note.
            dropStaleRecordNote()
            return
        }
        val (rawTx, txid) = payload
        _uiState.update {
            it.copy(isSendingByRadio = true, canStopRadio = true, radioProgress = "Starting", radioFraction = 0f, radioResult = "", radioCheck = "")
        }
        val press = RadioPress(exit, TxChunker.sessionIdOf(rawTx), Random.nextInt(OffgridCodec.ATTEMPTS))
        // Set once this send's outcome was shown: a Stop after that changes nothing.
        val ended = AtomicBoolean(false)
        // Started only once it is the sheet's send and its finalizer is in place.
        val job = viewModelScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            radioSend(decoded, draft, press, rawTx, txid, ended)
        }
        radioJob = job
        // The exit's server test comes beside its answer: listened for from before the first part.
        checks.start(viewModelScope, ioDispatcher, press, job) { note ->
            radioLog.add(radioCheckLog(note))
            showCheck(job, decoded.rawHex, note)
        }
        run {
            // The one place a send ends: the draft is released first, then the sheet is free,
            // so a Send right after finds the draft free, whatever way this one ended.
            job.invokeOnCompletion { cause ->
                draft?.let(pending::release)
                val stopped = cause is CancellationException && ended.compareAndSet(false, true)
                if (stopped) radioLog.add("Sender: $STOPPED")
                _uiState.update {
                    // A newer send owns the sheet by now: this one leaves it alone.
                    if (radioJob !== job) return@update it
                    val idle = it.copy(isSendingByRadio = false, canStopRadio = false)
                    when {
                        !stopped -> idle
                        idle.decodedTx?.rawHex != decoded.rawHex -> idle.notice(decoded.txid, SendWay.RADIO, STOPPED)
                        // What was sent is no longer known: the exit may still send it.
                        else -> idle.notice(decoded.txid, SendWay.RADIO, STOPPED).copy(
                            radioProgress = "",
                            radioResult = STOPPED,
                            radioResultExit = null,
                            isRadioResultGood = false,
                        )
                    }
                }
            }
        }
        job.start()
    }

    private fun onPayAgain(yes: Boolean) {
        val ask = _uiState.value.payAgain ?: return
        _uiState.update { it.copy(payAgain = null) }
        val decoded = _uiState.value.takeUnless { it.isRadioResultGood }?.decodedTx
        when {
            !yes -> Unit
            ask.way == SendWay.RADIO -> sendByRadio(ask.rawHex)
            ask.isPasted -> broadcastPasted(_uiState.value.rawTxHex, ask.rawHex)
            decoded != null -> broadcastChecked(decoded, submitted = null, isStaged = true, allowed = ask.rawHex)
        }
    }

    // A late [note] about the send [job] doesn't go under a newer send of the same transaction.
    private fun showCheck(job: Job, rawHex: String, note: CheckNote) =
        _uiState.update { if (radioJob === job) it.withCheck(rawHex, note) else it }

    private suspend fun radioSend(
        decoded: DecodedTransaction,
        draft: PendingSend.Draft?,
        press: RadioPress,
        rawTx: ByteArray,
        txid: ByteArray,
        ended: AtomicBoolean,
    ) {
        val exit = press.exit
        run {
            val network = runSuspendCatching { offgridSettings.network() }.getOrNull()
            val refusal = radioRefusal(decoded, draft, network?.name, hasBadSignature)
            // Kept before the first part leaves: from then on the exit may have it, whatever comes back.
            val attempt = if (refusal == null) pending.tried.start(draft, decoded) else null
            if (network == null || attempt == null) {
                if (ended.compareAndSet(false, true)) stopRadioSend(refusal ?: NOT_KEPT, decoded.rawHex)
                return
            }
            val on = network.name.lowercase()
            radioLog.add("Sender: sending ${decoded.txid} ($on) to ${radioIdText(exit)}")
            // What the exit says belongs to this transaction: another one on screen by now doesn't show it.
            fun TransactionUiState.isThisOne() = decodedTx?.rawHex == decoded.rawHex
            // Set the moment the exit's checked answer is heard, without suspending, so a Stop
            // that lands after it can't lose it: the answer is then handled as if no Stop came.
            // The send's scope ends only after its listener has, so the catch reads it whole.
            val answered = AtomicReference<OffgridSender.Report?>(null)
            val report = try {
                OffgridSender(radioLink, network, newAttempt = { press.attempt }).send(exit, rawTx, txid) { step ->
                    if (step is OffgridSender.Step.ExitAnswered) answered.compareAndSet(null, step.report)
                    val text = radioStepText(step)
                    radioLog.add("Sender: $text")
                    _uiState.update {
                        val stop = it.canStopRadio && answered.get() == null
                        if (it.isThisOne()) {
                            it.copy(radioProgress = text, radioFraction = radioStepFraction(step, it.radioFraction), canStopRadio = stop)
                        } else {
                            it.copy(canStopRadio = stop)
                        }
                    }
                }
            } catch (stop: CancellationException) {
                answered.get() ?: throw stop
            }.let { returned -> answered.get() ?: returned }
            if (report.leftNothing()) attempt.neverLeft()
            // From here on a Stop changes nothing: what the exit said is shown and recorded whole.
            if (!ended.compareAndSet(false, true)) return
            withContext(NonCancellable) { finishRadioSend(decoded, draft, exit, report) }
        }
    }

    private suspend fun finishRadioSend(
        decoded: DecodedTransaction,
        draft: PendingSend.Draft?,
        exit: RadioId,
        report: OffgridSender.Report,
    ) {
        run {
            fun TransactionUiState.isThisOne() = decodedTx?.rawHex == decoded.rawHex
            val text = radioReportText(report)
            radioLog.add("Sender: $text")
            val sent = report == OffgridSender.Report.ExitSaysSent
            // Sent: the answer shows now, and older warnings about it go, not after the wallet
            // is waited for.
            if (sent) {
                _uiState.update {
                    val now = it.confirmedSent(decoded)
                    if (now.isThisOne()) {
                        now.copy(radioProgress = "", radioResult = text, radioResultExit = exit, isRadioResultGood = true)
                    } else {
                        now
                    }
                }
            }
            val note = if (sent) recorder.record(decoded, draft) else null
            _uiState.update {
                // An answer that it didn't go, or may not have, goes on its card at once, so a
                // retry can't take it off the screen while it may still matter.
                val now = (if (sent) it.sentNow(decoded.txid) else it).told(draft, note)
                    .notice(decoded.txid, SendWay.RADIO, text.takeUnless { sent }, exit)
                if (!now.isThisOne()) {
                    now.copy(canStopRadio = false)
                } else {
                    now.copy(
                        canStopRadio = false,
                        radioProgress = "",
                        radioResult = text,
                        radioResultExit = exit,
                        isRadioResultGood = sent,
                        // Sent now: an earlier "not sent, send it by radio" no longer applies.
                        sheetSendProblem = if (sent) "" else it.sheetSendProblem,
                    )
                }
            }
            dropStaleRecordNote()
        }
    }

    /** Why [decoded] can't be sent by radio now, or null. */
    private fun radioProblem(
        state: TransactionUiState,
        decoded: DecodedTransaction,
        draft: PendingSend.Draft?,
        hasExit: Boolean,
        hasPayload: Boolean,
    ): String? = onHold(draft) ?: when {
        // A send already made and waiting to be recorded is told first: nothing else applies.
        radioLink.state.value !is RadioState.Connected -> "Connect a radio on the Radio screen first."
        !hasExit -> "Pick the exit on the Radio screen first."
        !hasPayload -> "Couldn't read this transaction."
        else -> changedSinceScan(state, draft) ?: notTheBuiltOne(decoded.rawHex, draft)
    }

    // A refusal belongs to [rawHex]: another transaction on screen by now doesn't show it.
    private fun stopRadioSend(why: String, rawHex: String) = _uiState.update { it.radioRefused(why, rawHex) }

    private fun openScanner() {
        // What is on the sheet is what is being sent: another scan waits until that ends.
        if (_uiState.value.let { it.isBroadcasting || it.isSendingByRadio }) {
            _uiState.update { it.copy(errorMessage = BUSY) }
            return
        }
        scanErrorJob?.cancel()
        qrScanner.reset()
        val opening = ++scannerOpenings
        _uiState.update {
            it.copy(
                isScannerVisible = true,
                scannerOpening = opening,
                scanProgress = 0f,
                scanError = "",
                decodedTx = null,
                broadcastResult = "",
            )
        }
    }

    private fun closeScanner() {
        scanErrorJob?.cancel()
        // A decode still running belongs to the scanner closed now: it opens no sheet later.
        decodeJob?.cancel()
        qrScanner.reset()
        _uiState.update { it.copy(isScannerVisible = false, isDecoding = false, scanProgress = 0f, scanError = "") }
    }

    private fun handleScannedFrame(payload: String, opening: Int) {
        val current = _uiState.value
        // A frame belongs to the scanner opening whose camera saw it, if that is still open.
        if (!current.isScannerVisible || current.scannerOpening != opening) return
        if (current.isDecoding || current.decodedTx != null || current.scanError.isNotEmpty()) return
        when (val state = qrScanner.ingest(payload)) {
            is ScanState.Idle -> Unit
            is ScanState.InProgress ->
                _uiState.update { it.copy(scanProgress = state.progress, scanError = "") }
            is ScanState.Error -> showScanError(state.reason, opening)
            is ScanState.Complete -> decodePayload(state)
        }
    }

    private fun decodePayload(complete: ScanState.Complete) {
        _uiState.update { it.copy(isDecoding = true, scanError = "") }
        val opening = _uiState.value.scannerOpening
        fun TransactionUiState.isSameOpening() = isScannerVisible && scannerOpening == opening
        decodeJob = viewModelScope.launch(ioDispatcher) {
            transactionDecoder.decode(complete.payload, complete.transport)
                .onSuccess { scanned ->
                    if (!_uiState.value.isSameOpening()) return@launch
                    val draft = pending.current()
                    (onHold(draft) ?: notTheBuiltOne(scanned.rawHex, draft) ?: scanned.tooLongToShow())?.let { problem ->
                        if (problem == ALREADY_SENT && draft != null) {
                            showWaitingInScanner(draft, opening)
                        } else {
                            showScanError(problem, opening)
                        }
                        return@launch
                    }
                    // The fee of a transaction built here comes from its own coins, not the QR.
                    val network = runSuspendCatching { offgridSettings.network() }.getOrNull()
                    val decoded = scanned.withAddresses(network?.name).builtAs(draft?.built)
                    _uiState.update {
                        // Only into the scanner it was scanned in, if that is still open; what a
                        // radio send said belongs to the transaction it was about.
                        if (!it.isSameOpening()) return@update it
                        it.copy(
                            decodedTx = decoded,
                            sheetSendProblem = "",
                            checkedDraftId = draft?.id,
                            isScannerVisible = false,
                            isDecoding = false,
                            scanProgress = 0f,
                            radioProgress = "",
                            radioResult = "", radioCheck = "",
                            isRadioResultGood = false,
                        )
                    }
                }
                .onFailure { error ->
                    Log.e(TAG, "decode error: ${error.message}", error)
                    showScanError(error.message ?: "Couldn't decode the QR code", opening)
                }
        }
    }

    /**
     * Null unless [draft] was already sent and only waits for its coins to be marked spent, or
     * was found not to match its wallet: then nothing is sent, neither it nor another one,
     * until the Send card has recorded or removed it.
     */
    private fun onHold(draft: PendingSend.Draft?): String? = when {
        draft?.sentHex != null -> ALREADY_SENT
        draft?.hold != null -> HELD_DRAFT
        else -> null
    }

    /**
     * A problem sending [decoded] through this phone's node: in the confirm sheet while that shows
     * it, so what the sheet says is always about its own transaction; on a card of its own
     * otherwise, and also at once when it is the answer to a [tried] send, so a retry can't take
     * it off the screen. That [draft] waits to be recorded is told only on the draft's note.
     */
    private fun TransactionUiState.withSendProblem(
        decoded: DecodedTransaction,
        text: String,
        draft: PendingSend.Draft? = null,
        tried: Boolean = false,
    ): TransactionUiState = when {
        text == ALREADY_SENT -> waitingNote(draft)
        !isSheetFor(decoded.rawHex) -> notice(decoded.txid, SendWay.NODE, text)
        tried -> copy(sheetSendProblem = text).notice(decoded.txid, SendWay.NODE, text)
        else -> copy(sheetSendProblem = text)
    }

    /**
     * Adds a card for [text] about one try at sending [txid] by [way]. Older cards stay, each until
     * the person closes it or [txid] is sent: one outcome never hides another. The same text
     * again for the same transaction, way and [exit] (the radio exit that answered) adds nothing.
     */
    private fun TransactionUiState.notice(txid: String, way: SendWay, text: String?, exit: RadioId? = null): TransactionUiState {
        if (text.isNullOrEmpty()) return this
        val card = SendNotice(0, txid, way, text, exit)
        if (sendNotices.any { it.copy(id = 0) == card }) return this
        return copy(sendNotices = sendNotices + card.copy(id = ++noticeIds))
    }

    /** [draft] waits to be recorded: told on its note, unless that has a note already. */
    private fun TransactionUiState.waitingNote(draft: PendingSend.Draft?) =
        if (draft != null && recordNote?.draftId != draft.id) {
            copy(recordNote = RecordNote(draft.id, ALREADY_SENT))
        } else {
            this
        }

    /**
     * Takes away a recording note whose draft no longer waits to be recorded. Runs on every change
     * of the draft, and after a note is put up: a draft recorded while the note was on its way
     * can't leave it standing.
     */
    private fun dropStaleRecordNote() {
        var scannerFreed = false
        _uiState.update {
            val note = it.recordNote
            scannerFreed = false
            if (note == null || waitsToBeRecorded(note.draftId)) {
                it
            } else {
                // The scanner's copy of the note goes with it.
                scannerFreed = it.scanError.isNotEmpty() && it.scanError == note.text
                it.copy(recordNote = null, scanError = if (scannerFreed) "" else it.scanError)
            }
        }
        if (scannerFreed) {
            // The scanner reads again at once, on the main thread where its pause is kept.
            viewModelScope.launch {
                if (_uiState.value.scanError.isNotEmpty()) return@launch
                scanErrorJob?.cancel()
                qrScanner.reset()
            }
        }
    }

    /** Whether draft [id] is pending and its sent transaction waits to be recorded. */
    private fun waitsToBeRecorded(id: String?) = pending.current()?.let { it.id == id && it.sentHex != null } == true

    private fun closeConfirmation() = _uiState.update {
        // A radio send takes a while; its sheet stays until the answer is in. Whenever it
        // closes, by any gesture and at any moment, a problem it was showing, or was just
        // given, moves to the send notice card rather than going unseen.
        // Once the exit said it sent it, only the wallet is waited for: the sheet may close, and
        // the send stays under way, holding its draft, until that ends.
        if (it.isSendingByRadio && !it.isRadioResultGood) {
            it
        } else {
            val refusal = it.radioResult.takeIf { _ -> !it.isRadioResultGood }
            val told = it.decodedTx?.let { tx ->
                it.notice(tx.txid, SendWay.NODE, it.sheetSendProblem)
                    .notice(tx.txid, SendWay.RADIO, refusal, it.radioResultExit)
            } ?: it
            told.copy(
                decodedTx = null,
                radioProgress = "",
                radioResult = "", radioCheck = "",
                radioResultExit = null,
                isRadioResultGood = false,
                sheetSendProblem = "",
            )
        }
    }

    /**
     * Shows [reason] in scanner [opening], if that opening is still open, and clears it after a
     * pause. Done on the main thread, where the scanner is opened and closed: an error of an
     * older opening can't replace or cancel the pause of a newer one, and closing cancels it.
     */
    private fun showScanError(reason: String, opening: Int) {
        viewModelScope.launch {
            if (isOpen(opening)) setScanError(reason)
        }
    }

    /**
     * [draft] waits to be recorded: scanner [opening] shows the draft's own note, put up on the
     * main thread in the same step that checks the draft still waits, and taken off with that
     * note ([dropStaleRecordNote]). A draft recorded by then frees the scanner instead.
     */
    private fun showWaitingInScanner(draft: PendingSend.Draft, opening: Int) {
        viewModelScope.launch {
            if (!isOpen(opening)) return@launch
            if (!waitsToBeRecorded(draft.id)) {
                qrScanner.reset()
                _uiState.update { it.copy(isDecoding = false, scanProgress = 0f) }
                return@launch
            }
            _uiState.update { it.waitingNote(draft) }
            // Up while it applies: it goes with the note, or when the scanner closes.
            setScanError(_uiState.value.recordNote?.text ?: ALREADY_SENT, expires = false)
        }
    }

    private fun isOpen(opening: Int) = _uiState.value.let { it.isScannerVisible && it.scannerOpening == opening }

    // On the main thread only.
    private fun setScanError(reason: String, expires: Boolean = true) {
        scanErrorJob?.cancel()
        _uiState.update { it.copy(scanError = reason, scanProgress = 0f, isDecoding = false) }
        if (!expires) return
        scanErrorJob = viewModelScope.launch {
            delay(SCAN_ERROR_COOLDOWN)
            qrScanner.reset()
            _uiState.update { it.copy(scanError = "", scanProgress = 0f) }
        }
    }

    private fun debouncedSearch() {
        searchJob?.cancel()
        searchJob = viewModelScope.launch(ioDispatcher) {
            delay(500.milliseconds)

            val txId = _uiState.value.transactionId.trim()

            if (txId.isEmpty()) {
                _uiState.update { it.copy(isSearchLoading = false, searchResult = null) }
                return@launch
            }

            if (!txId.matches(SEARCH_REGEX)) {
                _uiState.update {
                    it.copy(isSearchLoading = false, errorMessage = "Invalid transaction ID format")
                }
                return@launch
            }

            _uiState.update { it.copy(isSearchLoading = true) }

            florestaRpc.getTransaction(txId).collect { result ->
                result.onSuccess { data ->
                    Log.d(TAG, "getTransaction: success")
                    _uiState.update {
                        it.copy(searchResult = data, isSearchLoading = false)
                    }
                }.onFailure { error ->
                    Log.e(TAG, "getTransaction error: ${error.message}")
                    if (error.message == "Transaction not found") {
                        florestaRpc.getBlockchainInfo().collect { infoResult ->
                            infoResult.onSuccess { info ->
                                val syncPercent =
                                    (info.result.progress * PERCENTAGE_MULTIPLIER).toInt()
                                val msg = if (info.result.ibd) {
                                    "Node is still syncing ($syncPercent%)." +
                                        " Transaction may appear once the relevant block is processed."
                                } else {
                                    "Transaction not found"
                                }
                                _uiState.update {
                                    it.copy(errorMessage = msg, isSearchLoading = false, searchResult = null)
                                }
                            }.onFailure {
                                _uiState.update {
                                    it.copy(errorMessage = "Transaction not found", isSearchLoading = false, searchResult = null)
                                }
                            }
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                errorMessage = error.message ?: "Failed to fetch transaction",
                                isSearchLoading = false,
                                searchResult = null
                            )
                        }
                    }
                }
            }
        }
    }

    // The node accepts unsigned transactions (it has no UTXO set to check them against), so a
    // pasted one goes through the same signed-ness check as a scanned one.
    @OptIn(ExperimentalStdlibApi::class)
    private fun broadcastPasted(rawHex: String, allowed: String? = null) {
        // Hex copied from a terminal or a chat often arrives wrapped across lines
        val hex = rawHex.filterNot { it.isWhitespace() }
        if (hex.isEmpty()) return
        if (!hex.matches(BROADCAST_REGEX) || hex.length % 2 != 0) {
            _uiState.update { it.copy(errorMessage = "Invalid hex format") }
            return
        }
        transactionDecoder.decode(hex.hexToByteArray(), ScanTransport.SINGLE)
            .onSuccess { decoded -> broadcastChecked(decoded, submitted = rawHex, isStaged = false, allowed = allowed) }
            .onFailure { error ->
                _uiState.update {
                    it.copy(errorMessage = error.message ?: "Couldn't read this transaction.")
                }
            }
    }

    /**
     * Sends [decoded] through this phone's node, after checking it again against what is
     * pending now and the network the node runs. A transaction on the sheet ([isStaged]) must
     * also have been checked against that same draft when it was scanned.
     */
    private fun broadcastChecked(decoded: DecodedTransaction, submitted: String?, isStaged: Boolean, allowed: String? = null) {
        val state = _uiState.value
        // A second tap while the node call runs would send it again; a radio send may be under way.
        if (state.isBroadcasting || state.isSendingByRadio) return
        val draft = pending.current()
        // The node read once: the one whose network is checked is the one that gets it. With no
        // node started, nothing is sent: the port in settings may be another program's.
        val node = runningNode()
        // A send already made and waiting to be recorded is told first: nothing else applies.
        val problem = onHold(draft)
            ?: (if (node == null) NO_NODE else null)
            ?: (if (isStaged) changedSinceScan(state, draft) else null)
            ?: notTheBuiltOne(decoded.rawHex, draft)
            ?: otherNetwork(draft, node?.network)
            ?: shownForOther(decoded, node?.network)
        if (problem != null || node == null) {
            _uiState.update { it.withSendProblem(decoded, problem.orEmpty(), draft) }
            // A draft recorded since it was read leaves no note.
            dropStaleRecordNote()
            return
        }
        pending.askBefore(decoded, draft, allowed, SendWay.NODE, isPasted = !isStaged)?.let { ask ->
            return _uiState.update { it.copy(payAgain = ask) }
        }
        broadcastTransaction(decoded, draft, node, submitted)
    }

    /** [submitted] is the pasted text this came from, cleared once it is sent if it is still there. */
    private fun broadcastTransaction(
        decoded: DecodedTransaction,
        draft: PendingSend.Draft?,
        node: RunningNode,
        submitted: String?,
    ) {
        val hex = decoded.rawHex.trim()
        if (hex.isEmpty()) return

        if (!hex.matches(BROADCAST_REGEX)) {
            _uiState.update { it.withSendProblem(decoded, "Invalid hex format") }
            return
        }

        // What was checked is what goes: nothing removes or holds the draft until this send ends.
        if (draft != null && !pending.reserve(draft)) {
            _uiState.update { it.withSendProblem(decoded, CHANGED_NOW) }
            return
        }
        _uiState.update {
            // A retry of the sheet's own transaction starts with no old warning.
            it.copy(isBroadcasting = true, broadcastResult = "", sheetSendProblem = if (it.isSheetFor(hex)) "" else it.sheetSendProblem)
        }

        // Released when the send ends, and also if it is cancelled before it starts.
        viewModelScope.launch(ioDispatcher) {
            nodeSend(decoded, draft, node, submitted, hex)
        }.invokeOnCompletion { draft?.let(pending::release) }
    }

    private suspend fun nodeSend(
        decoded: DecodedTransaction,
        draft: PendingSend.Draft?,
        node: RunningNode,
        submitted: String?,
        hex: String,
    ) {
        run {
            if (runSuspendCatching { offgridSettings.isSenderOnly() }.getOrDefault(false)) {
                _uiState.update {
                    it.withSendProblem(decoded, "This phone runs as Sender only, with no node: send it by radio.")
                        .copy(isBroadcasting = false)
                }
                return
            }
            badSignature(decoded, draft, hasBadSignature)?.let { why ->
                _uiState.update { it.withSendProblem(decoded, why).copy(isBroadcasting = false) }
                return
            }
            // Kept before the node gets it: its answer can be lost after it passed it on.
            val attempt = pending.tried.start(draft, decoded)
            if (attempt == null) {
                _uiState.update { it.withSendProblem(decoded, NOT_KEPT).copy(isBroadcasting = false) }
                return
            }
            florestaRpc.sendRawTransactionTo(node, hex).collect { result ->
                result.onSuccess { data ->
                    Log.d(TAG, "broadcast: success")
                    if (!data.result.equals(decoded.txid, ignoreCase = true)) {
                        // No id, or another one: whether it went is unknown, so it stays as it was.
                        _uiState.update {
                            it.withSendProblem(
                                decoded,
                                "The node's answer didn't name this transaction (${decoded.txid})," +
                                    " so it isn't known whether it was sent. Search for it above before sending again.",
                                tried = true,
                            ).copy(isBroadcasting = false)
                        }
                        return@onSuccess
                    }
                    // Sent: older warnings about it go now, not after the wallet is waited for.
                    _uiState.update { it.confirmedSent(decoded) }
                    val note = recorder.record(decoded, draft)
                    _uiState.update {
                        // A newer transaction scanned meanwhile stays on screen.
                        val closes = it.decodedTx?.rawHex == hex
                        val told = it.sentNow(decoded.txid).told(draft, note)
                        told.copy(
                            broadcastResult = data.result,
                            isBroadcasting = false,
                            decodedTx = if (closes) null else it.decodedTx,
                            rawTxHex = if (submitted != null && it.rawTxHex == submitted) "" else it.rawTxHex,
                            radioProgress = "",
                            radioResult = "", radioCheck = "",
                            isRadioResultGood = false,
                        )
                    }
                    dropStaleRecordNote()
                }.onFailure { error ->
                    Log.e(TAG, "broadcast: failed")
                    if (isNotDelivered(error)) attempt.neverLeft()
                    _uiState.update { it.withSendProblem(decoded, failureText(error), tried = true).copy(isBroadcasting = false) }
                }
            }
        }
    }


    override fun onCleared() {
        super.onCleared()
        searchJob?.cancel()
        scanErrorJob?.cancel()
        decodeJob?.cancel()
    }

    companion object {
        private const val TAG = "TransactionViewModel"
        private const val PERCENTAGE_MULTIPLIER = 100
        private val SEARCH_REGEX = Regex("^[a-fA-F0-9]{64}$")
        private val BROADCAST_REGEX = Regex("^[a-fA-F0-9]+$")
        private val SCAN_ERROR_COOLDOWN = 10.seconds
        private const val ALREADY_SENT = "The transaction built on this phone was already sent, and this phone" +
            " hasn't finished recording it. Nothing was sent. Tap Read the coins again on the Send card."
        private const val HELD_DRAFT = "The transaction built on this phone is on hold; the Send card says why." +
            " Nothing was sent."
        private const val BUSY = "Wait for the send under way to finish."
        private const val STOPPED = "Stopped. If the exit got every part it may still send it. " +
            "Sending the same transaction again is safe."
        private const val CHANGED_NOW = "The transaction built on this phone changed, is on hold or is being sent." +
            " Nothing was sent."
        private const val NO_NODE =
            "This phone's node isn't running, so nothing was sent. Send it by radio, or wait for the node to start."
    }
}

/** [txid] went: every card about an earlier try of it no longer applies. */
private fun TransactionUiState.sentNow(txid: String) = copy(sendNotices = sendNotices.filterNot { it.txid == txid })

private fun TransactionUiState.isSheetFor(hex: String) = decodedTx?.rawHex?.trim() == hex.trim()

/**
 * The node said no, or the request never went out: not sent. Anything else (a timeout, a
 * cut connection) may come after the node already had it, so it is told as unknown.
 */
private fun failureText(error: Throwable): String {
    val message = error.message ?: "Failed to broadcast transaction"
    return if (isNotDelivered(error)) {
        message
    } else {
        "No clear answer from the node ($message), so it isn't known whether it was sent." +
            " Search for it above before sending again."
    }
}

private const val BAD_SIGNATURE =
    "A signature in this transaction isn't valid for your coin, so it can never go through. Nothing was sent." +
        " Sign it again on your signer, then scan it again."

private const val NOT_KEPT =
    "Couldn't save on this phone that this is being sent, so nothing was sent. Free some space and try again."

// A refused connection means the request never reached the node.
private fun isNotDelivered(error: Throwable): Boolean =
    error is NodeRejectedException || error is NodeNotReadyException || error is java.net.ConnectException

// No part of this try can have got to the exit radio. Anything else, a refusal by the exit too,
// leaves the exit holding a signed transaction it can pass on later.
private fun OffgridSender.Report.leftNothing(): Boolean =
    this == OffgridSender.Report.TooLarge || (this is OffgridSender.Report.PartNotDelivered && reachedNothing)

/**
 * [decoded] went: older cards about it go, and so does what its open sheet still said about
 * earlier tries, so closing the sheet can't bring one back.
 */
private fun TransactionUiState.confirmedSent(decoded: DecodedTransaction): TransactionUiState {
    val now = sentNow(decoded.txid)
    return when {
        !isSheetFor(decoded.rawHex) -> now
        isRadioResultGood -> now.copy(sheetSendProblem = "")
        else -> now.copy(sheetSendProblem = "", radioResult = "", radioResultExit = null)
    }
}

/**
 * What recording [draft]'s sent transaction said ([note]) goes on the draft's note: the draft
 * keeps the sent transaction (saved or, failing that, in memory) until it is recorded, and
 * [dropStaleRecordNote] takes the note away once it is.
 */
private fun TransactionUiState.told(draft: PendingSend.Draft?, note: String?) =
    if (note != null && draft != null) copy(recordNote = RecordNote(draft.id, note)) else this

/**
 * Null when nothing was built on this phone ([draft] null), or when [signedRawHex] is the
 * built transaction with its signatures; otherwise what differs. It runs when the transaction
 * is scanned or pasted, and again with the draft read at the moment it is sent.
 */
private fun notTheBuiltOne(signedRawHex: String, draft: PendingSend.Draft?): String? {
    if (draft == null) return null
    val differences = BuiltMatch.differences(signedRawHex, draft.built, draft.wallet)
    if (differences.isEmpty()) return null
    return "This isn't the transaction built on this phone. " + differences.joinToString(" ") +
        " Nothing was sent. To send another one, tap Start over on the Send card first."
}

/**
 * Null when the draft pending now is the one [state]'s transaction was checked against when
 * it was scanned: a Start over or a new build since then means scanning it again.
 */
private fun changedSinceScan(state: TransactionUiState, draft: PendingSend.Draft?): String? =
    if (state.checkedDraftId == draft?.id) {
        null
    } else {
        "The transaction built on this phone changed since this one was scanned. Nothing was sent. Scan it again."
    }

/** Null when [draft] is for [network], the network name of where it is about to go. */
private fun otherNetwork(draft: PendingSend.Draft?, network: String?): String? {
    val builtFor = draft?.wallet?.network?.name ?: return null
    if (builtFor == network) return null
    val now = network?.lowercase() ?: "no running node"
    return "The transaction built on this phone is for ${builtFor.lowercase()}, but this send goes to $now." +
        " Nothing was sent. Pick ${builtFor.lowercase()} in Settings, or tap Start over on the Send card."
}

/**
 * Null when [decoded]'s addresses were shown as [network], where it is about to go, writes them,
 * or weren't shown: what the person compared with the signer is what is sent.
 */
private fun shownForOther(decoded: DecodedTransaction, network: String?): String? {
    val shown = decoded.network ?: return null
    if (shown == network) return null
    return "Its addresses were shown for ${shown.lowercase()}, but this send goes to ${network?.lowercase()}." +
        " Nothing was sent. Scan it again."
}

/** Why [decoded] isn't sent by radio after all, read as the send starts, or null; [network] is this phone's. */
private suspend fun radioRefusal(
    decoded: DecodedTransaction,
    draft: PendingSend.Draft?,
    network: String?,
    hasBadSignature: suspend (signedRawHex: String) -> Boolean,
): String? = if (network == null) {
    "Couldn't read this phone's bitcoin network setting."
} else {
    otherNetwork(draft, network) ?: shownForOther(decoded, network) ?: badSignature(decoded, draft, hasBadSignature)
}

/**
 * Why [decoded], not built here, can never go through, or null: the node and the exit may take
 * it and say sent. With a [draft], its signatures were checked against that already.
 */
private suspend fun badSignature(
    decoded: DecodedTransaction,
    draft: PendingSend.Draft?,
    hasBadSignature: suspend (signedRawHex: String) -> Boolean,
): String? =
    BAD_SIGNATURE.takeIf { draft == null && runSuspendCatching { hasBadSignature(decoded.rawHex.trim()) }.getOrDefault(false) }

private fun TransactionUiState.radioRefused(why: String, rawHex: String) =
    if (decodedTx?.rawHex != rawHex) {
        copy(canStopRadio = false)
    } else {
        copy(
            canStopRadio = false,
            radioProgress = "",
            radioResult = why,
            radioResultExit = null,
            isRadioResultGood = false,
        )
    }

/** The raw transaction and its 32 byte id, or null when either cannot be read. */
@OptIn(ExperimentalStdlibApi::class)
private fun radioPayload(decoded: DecodedTransaction): Pair<ByteArray, ByteArray>? {
    val rawTx = runCatching { decoded.rawHex.hexToByteArray() }.getOrNull()
    val txid = runCatching { decoded.txid.hexToByteArray() }.getOrNull()
    return if (rawTx != null && txid?.size == OffgridCodec.TXID_BYTES) rawTx to txid else null
}
