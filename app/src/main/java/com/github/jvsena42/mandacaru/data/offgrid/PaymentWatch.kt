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
import com.github.jvsena42.mandacaru.domain.offgrid.TxReassembler
import com.github.jvsena42.mandacaru.domain.offgrid.WatchNote
import com.github.jvsena42.mandacaru.domain.offgrid.scriptHashOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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

    /** What is kept, null until it was read. Nothing is written over it before. */
    private var saved: String? = null
    private val _state = MutableStateFlow(PaymentWatchState())
    val state: StateFlow<PaymentWatchState> = _state.asStateFlow()

    /** A payment this phone just proved, each one once. */
    private val _received = Channel<WatchedPayment>(Channel.UNLIMITED)
    val received: ReceiveChannel<WatchedPayment> = _received

    private val woken = Channel<Unit>(Channel.CONFLATED)

    /** Reads what was kept, once. False when it can't be read now: whether there is something to wait for is then not known. */
    suspend fun load(): Boolean = lock.withLock { loadNow() }

    private suspend fun loadNow(): Boolean {
        if (saved != null) return true
        val text = runSuspendCatching { preferences.getString(PreferenceKeys.OFFGRID_PAYMENT_WATCH, "") }.getOrElse {
            log.add("Receiver: this phone could not read what it waits for")
            return false
        }
        saved = text
        val kept = PaymentWatchState.read(text)
        _state.value = _state.value.over(kept.copy(addresses = current(kept.addresses)), MAX_ADDRESSES)
        return true
    }

    /** Whether the user wants to be told. A no lets go of every address. */
    suspend fun setWanted(isWanted: Boolean) = change {
        it.copy(isWanted = isWanted, addresses = if (isWanted) it.addresses else emptyList(), contact = WatchContact.ASKING)
    }

    /** Waits for payments to [address], which pays [script]. For one already waited for the time starts again. */
    suspend fun watch(wallet: String, network: OffgridNetwork, address: String, script: ByteArray) = change { state ->
        val hash = scriptHashOf(script).toHexString()
        if (state.isWanted != true) return@change state
        if (state.addresses.any { it.network == network && it.scriptHash == hash }) {
            val shownAgain = state.addresses.map { if (it.network == network && it.scriptHash == hash) it.copy(sinceMs = nowMs()) else it }
            return@change state.copy(addresses = shownAgain)
        }
        // Full: one that is paid goes first, then the oldest.
        val leaves = state.addresses.takeIf { it.size >= MAX_ADDRESSES }?.let { all -> all.firstOrNull { it.isPaid } ?: all.first() }
        state.copy(
            addresses = state.addresses.filter { it != leaves } + WatchedAddress(wallet, network, address, hash, nowMs()),
            contact = WatchContact.ASKING,
        )
    }

    /** Lets go of the addresses of a wallet removed from this phone. */
    suspend fun forget(wallet: String) = change { state ->
        state.copy(addresses = state.addresses.filter { it.wallet != wallet }, told = state.told.filter { it.wallet != wallet })
    }

    /** Lets go of the addresses that were waited for long enough. */
    suspend fun tidy() = change { it.copy(addresses = current(it.addresses)) }

    /** Asks again now: the phone slept, and its timers with it. */
    fun wake() {
        woken.trySend(Unit)
    }

    /** Asks and listens until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        load()
        val picked = MutableStateFlow<RadioId?>(null)
        val parts = TxReassembler(nowMs = nowMs)
        launch(start = CoroutineStart.UNDISPATCHED) { exitId.collect { picked.value = it } }
        launch(start = CoroutineStart.UNDISPATCHED) {
            link.incomingFromExit.collect { if (it.encrypted && it.from == picked.value) hear(it, parts) }
        }
        // Payments that come in change the state too, and must not start the asking over.
        val asked = state.map { s -> if (s.isBusy) s.addresses.map { it.scriptHash } else emptyList() }.distinctUntilChanged()
        combine(asked, picked, link.state.map { it == RadioState.Connected }.distinctUntilChanged(), ::Triple)
            .collectLatest { (hashes, exit, isConnected) ->
                when {
                    hashes.isEmpty() -> Unit
                    exit == null -> setContact(WatchContact.NO_EXIT)
                    !isConnected -> setContact(WatchContact.NO_RADIO)
                    else -> keepAsking(exit)
                }
            }
    }

    private suspend fun keepAsking(exit: RadioId) {
        while (true) {
            tidy()
            val contact = askAll(exit)
            setContact(contact)
            val wait = if (contact == WatchContact.NO_ANSWER) AFTER_NO_ANSWER_MS else AGAIN_MS
            withTimeoutOrNull(wait) { woken.receive() }
        }
    }

    /** Asks for every address of the network in use now, and says how it went. */
    private suspend fun askAll(exit: RadioId): WatchContact {
        val now = runSuspendCatching { network() }.getOrNull() ?: return WatchContact.NO_ANSWER
        val answers = state.value.addresses.filter { it.network == now }.map { address ->
            val known = state.value.told.filter { it.scriptHash == address.scriptHash }.takeLast(OffgridMessage.WatchAsk.MAX_KNOWN)
            OffgridSender(link, now).askWatch(exit, address.scriptHash.hexToByteArray(), known.map { PaymentWatches.startOf(it.txid) })
        }
        val notes = answers.map { (it as? OffgridSender.WatchStatus.Answered)?.note }
        val contact = when {
            notes.any { it == null } -> WatchContact.NO_ANSWER
            WatchNote.NO_SERVER in notes -> WatchContact.NO_SERVER
            else -> WatchContact.WATCHING
        }
        if (answers.isNotEmpty()) log.add("Receiver: asked the exit to watch ${answers.size}, ${contact.name.lowercase().replace('_', ' ')}")
        return contact
    }

    private suspend fun hear(message: RadioMessage, parts: TxReassembler) {
        when (val heard = OffgridCodec.decode(message.bytes)) {
            is OffgridMessage.WatchNews -> hearNews(heard)
            is OffgridMessage.ProofPart -> {
                val whole = parts.accept(message.from, heard.part) as? TxReassembler.Outcome.Complete ?: return
                hearProof(whole.rawTx)
            }
            else -> Unit
        }
    }

    private suspend fun hearNews(news: OffgridMessage.WatchNews) {
        val stage = when (news.note) {
            WatchNote.WATCHING -> return
            WatchNote.NO_SERVER -> return setContact(WatchContact.NO_SERVER)
            WatchNote.SEEN -> PaymentStage.SEEN
            WatchNote.GONE -> PaymentStage.GONE
            WatchNote.TOO_LARGE -> PaymentStage.TOO_LARGE
        }
        val start = news.sessionId.toHexString()
        val payment = WatchedPayment(news.txid.toHexString(), news.sats, stage)
        change { state ->
            state.copy(addresses = state.addresses.map { if (it.scriptHash.startsWith(start)) it.with(payment) else it })
        }
    }

    /**
     * Only for an address of the network in use: test coins must not pass for bitcoin after a
     * switch. The next ask on that network does not name the payment, so its proof comes again.
     */
    private suspend fun hearProof(bytes: ByteArray) {
        val now = runSuspendCatching { network() }.getOrNull()
        var isNew = false
        change { state ->
            var told = state.told
            val addresses = state.addresses.map { address ->
                if (address.network != now) return@map address
                val proved = PaymentProof.check(bytes, address.scriptHash.hexToByteArray(), address.network) ?: return@map address
                val payment = WatchedPayment(proved.txid, proved.sats, PaymentStage.PROVED, proved.timeSeconds)
                if (told.none { it.txid == payment.txid && it.scriptHash == address.scriptHash }) {
                    isNew = true
                    // Before it is saved: a phone that dies while it saves tells it again.
                    _received.trySend(payment)
                    told = told + ToldPayment(address.wallet, address.address, address.scriptHash, payment.txid)
                }
                address.with(payment)
            }
            state.copy(addresses = addresses, told = told.takeLast(MAX_TOLD))
        }
        log.add(if (isNew) "Receiver: a payment is in a block, checked here" else "Receiver: a proof that shows no new payment, ignored")
    }

    /** [payment] in place of what was known of it. What this phone proved, no later word takes back. */
    private fun WatchedAddress.with(payment: WatchedPayment): WatchedAddress {
        val before = payments.firstOrNull { it.txid == payment.txid }
        val isKept = before?.stage == PaymentStage.PROVED && payment.stage != PaymentStage.PROVED
        // Gone means nothing about a payment nobody here heard of.
        if (isKept || (before == null && payment.stage == PaymentStage.GONE)) return this
        val others = payments.filter { it.txid != payment.txid }
        if (others.size < MAX_PAYMENTS) return copy(payments = others + payment)
        // Full: a word of the exit goes before a payment this phone proved.
        val leaves = others.firstOrNull { it.stage != PaymentStage.PROVED } ?: others.first().takeIf { payment.stage == PaymentStage.PROVED }
        return if (leaves == null) this else copy(payments = others - leaves + payment)
    }

    /** Those still waited for. One from a clock that was ahead counts from now. */
    private fun current(addresses: List<WatchedAddress>): List<WatchedAddress> {
        val now = nowMs()
        return addresses.map { if (it.sinceMs > now) it.copy(sinceMs = now) else it }.filter { now - it.sinceMs < KEEP_MS }
    }

    private suspend fun setContact(contact: WatchContact) = lock.withLock { _state.value = _state.value.copy(contact = contact) }

    /** Changes the state and keeps it. One that can't be saved holds until the app ends. */
    private suspend fun change(how: (PaymentWatchState) -> PaymentWatchState) = lock.withLock {
        loadNow()
        val after = how(_state.value)
        _state.value = after
        val text = after.stored()
        if (saved != null && text != saved) {
            runSuspendCatching { preferences.setString(PreferenceKeys.OFFGRID_PAYMENT_WATCH, text) }
                .onSuccess { saved = text }
                .onFailure { log.add("Receiver: this phone could not save what it waits for") }
        }
    }

    companion object {
        /** As many as one radio gets on an exit. */
        const val MAX_ADDRESSES = PaymentWatches.MAX_PER_SENDER
        const val MAX_PAYMENTS = 16

        /** How many payments are remembered as told. */
        const val MAX_TOLD = 500

        /** How long an address is waited for. */
        const val KEEP_MS = 7 * 24 * 60 * 60 * 1000L

        /** How long until an exit that watches is asked again. */
        const val AGAIN_MS = 30 * 60 * 1000L
        const val AFTER_NO_ANSWER_MS = 3 * 60 * 1000L
    }
}
