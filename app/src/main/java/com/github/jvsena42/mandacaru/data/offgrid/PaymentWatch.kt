package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentProof
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentWatches
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.TxReassembler
import com.github.jvsena42.mandacaru.domain.offgrid.WatchNote
import com.github.jvsena42.mandacaru.domain.offgrid.scriptHashOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The receiver's side: tells the user of a phone with no internet when a payment to an address
 * they gave out is in a block. The picked exit is asked by radio to watch the address and then
 * sends by itself; it is asked again now and then, in case it forgot.
 *
 * Only a [PaymentProof] this phone checked makes a payment [PaymentStage.PROVED]. Whatever else
 * the exit says is shown as its word. An exit that lies can hide a payment, and on mainnet can't
 * make one up without mining a block.
 */
@OptIn(ExperimentalStdlibApi::class)
class PaymentWatch(
    private val link: RadioLink,
    private val exitId: Flow<RadioId?>,
    private val network: suspend () -> OffgridNetwork?,
    private val preferences: PreferencesDataSource,
    private val log: RadioLog,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    /** False until what is kept was read. Nothing is written over it before. */
    private var isLoaded = false

    /** What was last saved whole, null when that is not known: the next change then saves in any case. */
    private var saved: String? = null
    private val _state = MutableStateFlow(PaymentWatchState())
    val state: StateFlow<PaymentWatchState> = _state.asStateFlow()

    private val woken = Channel<Unit>(Channel.CONFLATED)

    /** Reads what was kept, once. False when it can't be read now: whether there is something to wait for is then not known. */
    suspend fun load(): Boolean = lock.withLock {
        loadNow()
        save()
        isLoaded
    }

    private suspend fun loadNow() {
        if (isLoaded) return
        val text = runSuspendCatching { preferences.getString(PreferenceKeys.OFFGRID_PAYMENT_WATCH, "") }.getOrElse {
            log.add("Receiver: this phone could not read what it waits for")
            return
        }
        isLoaded = true
        saved = text
        val kept = PaymentWatchState.read(text)
        _state.value = _state.value.over(kept.copy(addresses = current(kept.addresses)), MAX_ADDRESSES)
    }

    /** Whether the user wants to be told. A yes counts for the exit picked now, a no lets go of every address. */
    suspend fun setWanted(isWanted: Boolean) {
        val exit = if (isWanted) runSuspendCatching { exitId.first() }.getOrNull()?.stored() else null
        change {
            val addresses = if (isWanted) it.addresses else emptyList()
            it.copy(isWanted = isWanted, exit = exit, addresses = addresses, contact = WatchContact.ASKING, answers = emptyMap())
        }
    }

    /**
     * Tells each payment this phone proved with [how], and notes it as told only after that. One
     * that was proved right before the phone died is told at the next start.
     */
    suspend fun tell(how: (ToldPayment) -> Unit) {
        state.map { s -> s.told.filter { !it.isTold } }.distinctUntilChanged().collect { waiting ->
            for (payment in waiting) {
                runCatching { how(payment) }.onFailure { log.add("Receiver: this phone could not show a payment") }
                change { s -> s.copy(told = s.told.map { if (it.isSame(payment)) it.copy(isTold = true) else it }) }
            }
        }
    }

    /** Waits for payments to [address], which pays [script]. For one already waited for the time starts again. */
    suspend fun watch(wallet: String, network: OffgridNetwork, address: String, script: ByteArray) = change { state ->
        val hash = scriptHashOf(script).toHexString()
        val shown = WatchedAddress(wallet, network, address, hash, nowMs())
        if (state.isWanted != true) return@change state
        if (state.addresses.any { it.isSame(shown) }) {
            // Two wallets of one key have the same addresses: the one in use shows it.
            val again = state.addresses.map { if (it.isSame(shown)) it.copy(wallet = wallet, sinceMs = shown.sinceMs) else it }
            return@change state.copy(addresses = again)
        }
        // Full: one that is paid goes first, then the oldest. One shown again counts from then.
        val leaves = state.addresses.takeIf { it.size >= MAX_ADDRESSES }?.let { all -> all.firstOrNull { it.isPaid } ?: all.minBy { it.sinceMs } }
        state.copy(
            addresses = state.addresses.filter { it != leaves } + shown,
            contact = WatchContact.ASKING,
        )
    }

    /**
     * Lets go of the addresses of a wallet removed from this phone. Which of them were paid stays,
     * as hashes: loaded again, the wallet must not give one out a second time.
     */
    suspend fun forget(wallet: String) = change { state ->
        state.copy(
            addresses = state.addresses.filter { it.wallet != wallet },
            told = state.told.map { if (it.wallet == wallet) it.copy(address = "", isTold = true) else it },
        )
    }

    /** Lets go of the addresses that were waited for long enough. */
    suspend fun tidy() = change { it.copy(addresses = current(it.addresses)) }

    /** Asks again now: the phone slept, and its timers with it. */
    fun wake() {
        woken.trySend(Unit)
    }

    /** Asks and listens until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        while (!load()) delay(READ_AGAIN_MS)
        val picked = MutableStateFlow<RadioId?>(null)
        val parts = TxReassembler(timeoutMs = PARTS_MS, nowMs = nowMs)
        launch(start = CoroutineStart.UNDISPATCHED) { exitId.collect { picked.value = it } }
        launch(start = CoroutineStart.UNDISPATCHED) {
            link.incomingFromExit.collect { if (it.encrypted && it.from == picked.value) hear(it, parts) }
        }
        // Payments that come in change the state too, and must not start the asking over.
        val asked = state.map { s -> if (s.isBusy) s.addresses.map { it.network to it.scriptHash } to s.exit else null }
            .distinctUntilChanged()
        combine(asked, picked, link.state.map { it == RadioState.Connected }.distinctUntilChanged(), ::Triple)
            .collectLatest { (wanted, exit, isConnected) ->
                when {
                    wanted == null -> Unit
                    exit == null -> setContact(WatchContact.NO_EXIT)
                    // The yes came before any exit was picked: it counts for this one, and starts this over.
                    wanted.second == null -> change { if (it.exit == null) it.copy(exit = exit.stored()) else it }
                    wanted.second != exit.stored() -> setContact(WatchContact.NEW_EXIT)
                    !isConnected -> setContact(WatchContact.NO_RADIO)
                    else -> {
                        startAsking()
                        keepAsking(exit)
                    }
                }
            }
    }

    /** What kept it from asking is over. What the exit said of the addresses before still counts beside a new one. */
    private suspend fun startAsking() = lock.withLock {
        val state = _state.value
        val wasHeld = !state.contact.isAnswer && state.contact != WatchContact.ASKING
        _state.value = state.copy(contact = WatchContact.ASKING, answers = if (wasHeld) emptyMap() else state.answers)
    }

    private suspend fun keepAsking(exit: RadioId) {
        while (true) {
            tidy()
            // One that came before asks for nothing more than this.
            woken.tryReceive()
            val contact = askAll(exit)
            // It heard the question, or it did not.
            val isHeard = contact != WatchContact.NO_ANSWER && contact != WatchContact.NO_KEY && contact != WatchContact.NO_RADIO
            val wait = if (isHeard) AGAIN_MS else AFTER_NO_ANSWER_MS
            withTimeoutOrNull(wait) { woken.receive() }
        }
    }

    /** Asks for every address of the network in use now, and says how it went. */
    private suspend fun askAll(exit: RadioId): WatchContact {
        val now = runSuspendCatching { network() }.getOrNull() ?: return WatchContact.NO_ANSWER.also { setContact(it) }
        lock.withLock { _state.value = _state.value.copy(network = now) }
        val answers = state.value.addresses.filter { it.network == now }.map { address ->
            // Read now: news may have come while the one before was asked about.
            val payments = state.value.addresses.firstOrNull { it.isSame(address) }?.payments.orEmpty()
            // One too large for the radio is known too, else the exit says so again after each ask. The last
            // ones: a proof that comes again moves its payment there, so in the end every one is named.
            val tooLarge = payments.filter { it.stage == PaymentStage.TOO_LARGE }.map { it.txid }
            val told = state.value.told.filter { it.network == address.network && it.scriptHash == address.scriptHash }.map { it.txid }
            val known = (tooLarge + told).takeLast(OffgridMessage.WatchAsk.MAX_KNOWN).map(PaymentWatches::startOf)
            val waiting = payments.filter { it.stage == PaymentStage.SEEN }.takeLast(OffgridMessage.WatchAsk.MAX_WAITING)
                .map { PaymentWatches.markOf(it.txid).hexToInt() }
            val status = OffgridSender(link, now, resultTimeoutMs = ANSWER_MS)
                .askWatch(exit, address.scriptHash.hexToByteArray(), known, waiting)
            lock.withLock {
                // An answer is heard with the other news too. What the exit said is left as it was noted
                // there, as it can be a later word, but that may still be to come.
                val isNoted = status is OffgridSender.WatchStatus.Answered && _state.value.answers[address.scriptHash]?.isOfExit == true
                if (!isNoted) _state.value = _state.value.answered(listOf(address.scriptHash), contactOf(status))
            }
            address.scriptHash
        }
        val contact = lock.withLock {
            val state = _state.value
            val worst = if (answers.isEmpty()) {
                WatchContact.OTHER_NETWORK
            } else {
                PaymentWatchState.worst(state.answers.filterKeys { it in answers }.values)
            }
            _state.value = state.copy(contact = worst)
            worst
        }
        if (answers.isNotEmpty()) log.add("Receiver: asked the exit to watch ${answers.size}, ${contact.name.lowercase().replace('_', ' ')}")
        return contact
    }

    private fun contactOf(status: OffgridSender.WatchStatus): WatchContact = when (status) {
        is OffgridSender.WatchStatus.Answered -> contactOf(status.note) ?: WatchContact.NO_ANSWER
        // A key error can also come from the other side, for a message that did go out.
        is OffgridSender.WatchStatus.NotDelivered -> if (status.failure.mayHaveLeft) WatchContact.NO_ANSWER else when (status.failure.reason) {
            SendFailureReason.KEY_UNKNOWN, SendFailureReason.KEY_CHANGED, SendFailureReason.KEY_UNREADABLE -> WatchContact.NO_KEY
            SendFailureReason.NOT_CONNECTED -> WatchContact.NO_RADIO
            else -> WatchContact.NO_ANSWER
        }
        OffgridSender.WatchStatus.NoAnswer -> WatchContact.NO_ANSWER
    }

    /** What [note] says of the watching itself, null for one about a payment. */
    private fun contactOf(note: WatchNote): WatchContact? = when (note) {
        WatchNote.WATCHING -> WatchContact.WATCHING
        WatchNote.NO_SERVER -> WatchContact.NO_SERVER
        WatchNote.UNABLE -> WatchContact.UNABLE
        WatchNote.SERVER_AWAY -> WatchContact.SERVER_AWAY
        WatchNote.SEEN, WatchNote.GONE, WatchNote.TOO_LARGE -> null
    }

    private suspend fun hear(message: RadioMessage, parts: TxReassembler) {
        when (val heard = OffgridCodec.decode(message.bytes)) {
            is OffgridMessage.WatchNews -> hearNews(heard)
            is OffgridMessage.ProofPart -> {
                val whole = parts.accept(message.from, heard.part) as? TxReassembler.Outcome.Complete ?: return
                hearProof(whole.rawTx, whole.network)
            }
            else -> Unit
        }
    }

    private suspend fun hearNews(news: OffgridMessage.WatchNews) {
        val now = networkOf(news.network) ?: return
        val start = news.sessionId.toHexString()
        contactOf(news.note)?.let { heard ->
            return change { state ->
                val meant = state.addresses.filter { it.network == now && it.scriptHash.startsWith(start) }
                state.answered(meant.map { it.scriptHash }, heard)
            }
        }
        val txid = news.txid.toHexString()
        val stage = if (news.note == WatchNote.TOO_LARGE) PaymentStage.TOO_LARGE else PaymentStage.SEEN
        change { state ->
            val addresses = state.addresses.map {
                when {
                    it.network != now || !it.scriptHash.startsWith(start) -> it
                    news.note == WatchNote.GONE -> it.without(txid)
                    else -> it.with(WatchedPayment(txid, news.sats, stage))
                }
            }
            state.copy(addresses = addresses)
        }
    }

    /** The network in use, when that is the one with [code]: test coins never pass for others, or for bitcoin, after a switch. */
    private suspend fun networkOf(code: Int): OffgridNetwork? {
        val now = runSuspendCatching { network() }.getOrNull()?.takeIf { it.code == code }
        if (now == null) log.add("Receiver: news of a payment on another network, ignored")
        return now
    }

    private suspend fun hearProof(bytes: ByteArray, code: Int) {
        val now = networkOf(code) ?: return
        var isNew = false
        change { state ->
            var told = state.told
            val addresses = state.addresses.map { address ->
                if (address.network != now) return@map address
                val proved = PaymentProof.check(bytes, address.scriptHash.hexToByteArray(), address.network) ?: return@map address
                val payment = WatchedPayment(proved.txid, proved.sats, PaymentStage.PROVED, proved.timeSeconds)
                val paid = ToldPayment(
                    address.wallet, address.network, address.address, address.scriptHash, payment.txid, payment.sats, payment.blockSeconds,
                )
                val before = told.firstOrNull { it.isSame(paid) }
                if (before == null) isNew = true
                // One that comes again is not told again, but goes last: the next ask then names it.
                told = told.filter { it !== before } + (before?.copy(wallet = paid.wallet, address = paid.address) ?: paid)
                address.with(payment)
            }
            // Too many: the oldest goes whose address is not watched, as that one could be told again.
            while (told.size > MAX_TOLD) told = told - (told.firstOrNull { t -> addresses.none { it.scriptHash == t.scriptHash } } ?: told.first())
            state.copy(addresses = addresses, told = told)
        }
        log.add(if (isNew) "Receiver: a payment is in a block, checked here" else "Receiver: a proof that shows no new payment, ignored")
    }

    /** [payment] in place of what was known of it. What this phone proved, no later word takes back. */
    private fun WatchedAddress.with(payment: WatchedPayment): WatchedAddress {
        val before = payments.firstOrNull { it.txid == payment.txid }
        if (before?.stage == PaymentStage.PROVED && payment.stage != PaymentStage.PROVED) return this
        val others = payments.filter { it.txid != payment.txid }
        if (others.size < MAX_PAYMENTS) return copy(payments = others + payment)
        // Full: a word of the exit goes before a payment this phone proved.
        val leaves = others.firstOrNull { it.stage != PaymentStage.PROVED } ?: others.first().takeIf { payment.stage == PaymentStage.PROVED }
        return if (leaves == null) this else copy(payments = others - leaves + payment)
    }

    /** With the payment on the way that has [txid], or only that mark of it, as gone. It means nothing about any other. */
    private fun WatchedAddress.without(txid: String): WatchedAddress {
        val mark = PaymentWatches.markOf(txid)
        val isMark = txid.drop(mark.length).all { it == '0' }
        fun isIt(other: String) = other == txid || (isMark && other.startsWith(mark))
        return copy(payments = payments.map { if (it.stage == PaymentStage.SEEN && isIt(it.txid)) it.copy(stage = PaymentStage.GONE) else it })
    }

    /** Those still waited for. One from a clock that was ahead, or years behind, counts from now. */
    private fun current(addresses: List<WatchedAddress>): List<WatchedAddress> {
        val now = nowMs()
        // A phone whose battery was empty can start years back: such a clock says nothing.
        if (now < OLDEST_CLOCK_MS) return addresses
        return addresses.map { if (it.sinceMs !in OLDEST_CLOCK_MS..now) it.copy(sinceMs = now) else it }.filter { now - it.sinceMs < KEEP_MS }
    }

    private suspend fun setContact(contact: WatchContact) = lock.withLock { _state.value = _state.value.copy(contact = contact) }

    /** Changes the state and keeps it. One that can't be saved holds until the app ends. */
    private suspend fun change(how: (PaymentWatchState) -> PaymentWatchState) = lock.withLock {
        loadNow()
        _state.value = how(_state.value)
        save()
    }

    /** Saves what changed, or what an earlier try did not save for sure. */
    private suspend fun save() {
        val text = _state.value.stored()
        if (isLoaded && text != saved) {
            saved = null
            runSuspendCatching { preferences.setString(PreferenceKeys.OFFGRID_PAYMENT_WATCH, text) }
                .onSuccess { saved = text }
                .onFailure { log.add("Receiver: this phone could not save what it waits for") }
        }
        _state.value = _state.value.copy(isUnsaved = saved != text)
    }

    companion object {
        /** As many as one radio gets on an exit. */
        const val MAX_ADDRESSES = PaymentWatches.MAX_PER_SENDER
        const val MAX_PAYMENTS = OffgridMessage.WatchAsk.MAX_WAITING

        /** How many payments are remembered as told. */
        const val MAX_TOLD = 500

        /** How long an address is waited for. */
        const val KEEP_MS = 7 * 24 * 60 * 60 * 1000L

        /** How long until an exit that watches is asked again. */
        const val AGAIN_MS = 30 * 60 * 1000L
        const val AFTER_NO_ANSWER_MS = 3 * 60 * 1000L

        /** How long an exit has to answer: three messages before it, a minute each. */
        private const val ANSWER_MS = 3 * 60 * 1000L
        const val READ_AGAIN_MS = 60 * 1000L

        /** How long the parts of one proof may take: twenty, each sent twice with over a minute of waiting. */
        private const val PARTS_MS = 60 * 60 * 1000L

        /** The start of December 2026, before this was made. */
        private const val OLDEST_CLOCK_MS = 1_796_083_200_000L
    }
}
