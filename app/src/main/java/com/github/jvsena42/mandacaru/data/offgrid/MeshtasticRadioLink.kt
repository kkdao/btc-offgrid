package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.DEFAULT_PAIRING_CODE
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.REGION_UNSET
import com.github.jvsena42.mandacaru.domain.offgrid.RadioRegions
import com.github.jvsena42.mandacaru.domain.offgrid.RadioBattery
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNameResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.domain.offgrid.Stamper
import com.github.jvsena42.mandacaru.domain.offgrid.cleanRadioName
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString
import org.meshtastic.proto.AdminMessage
import org.meshtastic.proto.Config.BluetoothConfig
import org.meshtastic.proto.Config.LoRaConfig
import org.meshtastic.proto.Config.LoRaConfig.RegionCode
import org.meshtastic.proto.DeviceMetrics
import org.meshtastic.proto.HardwareModel
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.NodeInfo
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.Routing
import org.meshtastic.proto.User
import org.meshtastic.sdk.AdminResult
import org.meshtastic.sdk.ConfigBundle
import org.meshtastic.sdk.ConnectionState
import org.meshtastic.sdk.InMemoryStorageProvider
import org.meshtastic.sdk.MeshEvent
import org.meshtastic.sdk.MessageId
import org.meshtastic.sdk.MeshtasticException
import org.meshtastic.sdk.NodeId
import org.meshtastic.sdk.RadioClient
import org.meshtastic.sdk.SendFailure
import org.meshtastic.sdk.SendOutcome
import org.meshtastic.sdk.nodeMap
import org.meshtastic.sdk.send
import org.meshtastic.sdk.setBluetoothConfig
import org.meshtastic.sdk.setLoraConfig
import org.meshtastic.sdk.transport.ble.BleResilience
import org.meshtastic.sdk.transport.ble.BleScanner
import org.meshtastic.sdk.transport.ble.BleTransport
import org.meshtastic.sdk.transport.ble.DiscoveredRadio
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * [RadioLink] over a Meshtastic radio reached by Bluetooth, with the official Meshtastic
 * library.
 *
 * Messages travel as private direct messages on Meshtastic's private application port,
 * encrypted to the other radio's public key, so radios that pass them along cannot read them.
 * Only packets on that port addressed to this radio itself are handed on.
 *
 * Not tried on a real radio yet.
 */
class MeshtasticRadioLink(
    private val log: RadioLog,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Whether a key, as hex, may be used for an exit: asked before every message to one, on the key it would use. */
    private val checkKey: suspend (RadioId, String) -> KeyCheck = { _, _ -> KeyCheck.OK },
    /** Whether a radio's message used another key, as hex, than the one kept for it. */
    private val isOtherKey: (RadioId, String) -> Boolean = { _, _ -> false },
) : RadioLink {

    private val _state = MutableStateFlow<RadioState>(RadioState.Disconnected)
    override val state: StateFlow<RadioState> = _state.asStateFlow()

    private val _ownRadio = MutableStateFlow<OwnRadio?>(null)
    override val ownRadio: StateFlow<OwnRadio?> = _ownRadio.asStateFlow()

    private val _nodes = MutableStateFlow<List<RadioNode>>(emptyList())

    /** The connected radio's name as it answered on this connection, or that nothing is known of it now. */
    private val ownName = MutableStateFlow(OwnName.UNKNOWN)

    /** One question about the name at a time: the read at a connection never crosses a rename. */
    private val nameLock = Mutex()
    override val nodes: StateFlow<List<RadioNode>> = _nodes.asStateFlow()

    private val _incoming = MutableSharedFlow<RadioMessage>(
        extraBufferCapacity = INCOMING_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incoming: Flow<RadioMessage> = _incoming.asSharedFlow()
    override val incomingFromExit: Flow<RadioMessage> = _incoming.filter { isFromKnownKey(it, isOtherKey) }

    private val _incomingText = MutableSharedFlow<RadioMessage>(
        extraBufferCapacity = INCOMING_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incomingText: Flow<RadioMessage> = _incomingText.asSharedFlow()

    /** An ask sent over a real radio goes with a stamp first. */
    override val stamper: Stamper = Stamper()

    /** Radios seen by the last scans, by Bluetooth address: connecting needs the scan's own record. */
    private val found = ConcurrentHashMap<String, DiscoveredRadio>()
    private val requests = LatestRequest(scope)


    @Volatile
    private var client: RadioClient? = null
    private var watcher: Job? = null

    override fun scan(): Flow<FoundRadio> = BleScanner.scan().map { radio ->
        found[radio.address] = radio
        FoundRadio(name = cleanRadioName(radio.name), address = radio.address, rssi = radio.rssi)
    }

    override suspend fun connect(radio: FoundRadio) = requests.run {
        close()
        val label = radio.name ?: radio.address
        log.add("Radio: connecting to $label")
        _state.value = RadioState.Connecting
        val newClient = runSuspendCatching { buildClient(radio) }.getOrElse {
            fail("Could not open Bluetooth: ${it.message.orEmpty()}")
            return@run
        }
        client = newClient
        // Listening starts before the connection does, so nothing the radio says first is missed.
        watcher = scope.launch(start = CoroutineStart.UNDISPATCHED) { watch(newClient) }
        val connected = runSuspendCatching { withTimeoutOrNull(CONNECT_TIMEOUT) { newClient.connect() } }
        when {
            connected.isFailure -> {
                close()
                fail("Could not connect: ${connected.exceptionOrNull()?.message.orEmpty()}")
            }
            connected.getOrNull() == null -> {
                close()
                fail(
                    "No connection after ${CONNECT_TIMEOUT.inWholeSeconds} seconds. " +
                        "Is the radio on and near, and was the pairing code typed?",
                )
            }
        }
    }

    override suspend fun disconnect() = requests.run {
        close()
        _state.value = RadioState.Disconnected
        log.add("Radio: disconnected")
    }

    override suspend fun send(to: RadioId, bytes: ByteArray): SendResult = sendOn(to, bytes, PortNum.PRIVATE_APP, checkKey)

    override suspend fun answer(to: RadioId, bytes: ByteArray): SendResult = sendOn(to, bytes, PortNum.PRIVATE_APP, ANY_KEY)

    override suspend fun sendText(to: RadioId, text: String): SendResult =
        sendOn(to, text.toByteArray(Charsets.UTF_8), PortNum.TEXT_MESSAGE_APP, ANY_KEY)

    private suspend fun sendOn(to: RadioId, bytes: ByteArray, port: PortNum, check: suspend (RadioId, String) -> KeyCheck): SendResult {
        val current = client?.takeIf { it.connection.value is ConnectionState.Connected }
            ?: return SendResult.Failed(SendFailureReason.NOT_CONNECTED)
        // An exit picked while the other kind of radio was in use is no Meshtastic radio.
        val target = to.meshtasticNumber?.let(::NodeId) ?: return SendResult.Failed(SendFailureReason.KEY_UNKNOWN)
        val key = runSuspendCatching { current.nodeSnapshot()[target]?.user?.public_key }.getOrNull()
        keyRefusal(to, key, check)?.let { return it }
        key ?: return SendResult.Failed(SendFailureReason.KEY_UNKNOWN)
        return runSuspendCatching { sendEncrypted(current, target, key, bytes, port) }.getOrElse(::toSendResult)
    }

    /**
     * Sets a fixed pairing code on the connected radio, when it is [radioId]. Bluetooth is kept
     * on whatever the radio reported before, so the change cannot leave the radio unreachable.
     * The library first reads the radio's Bluetooth settings and sends nothing when that fails,
     * so whether the new settings were built tells a change never sent from one that may have left.
     */
    override suspend fun setPairingCode(radioId: RadioId, code: Int): RadioSettingResult {
        val current = connectedTo(radioId) ?: return RadioSettingResult.NOT_SENT
        var built = false
        val result = runSuspendCatching {
            current.admin.setBluetoothConfig {
                built = true
                withOwnCode(this, code)
            }
        }.getOrNull()
        return settingResultOf(built, result)
    }

    override val regions: List<String> = REGIONS.map { it.name }

    /**
     * Sets [region] on the connected radio, when it is [radioId]. Like the pairing code, the
     * library reads the radio's own radio settings first and changes only the region in them.
     */
    override suspend fun setRegion(radioId: RadioId, region: String): RadioSettingResult {
        val code = REGIONS.firstOrNull { it.name == region } ?: return RadioSettingResult.NOT_SENT
        val current = connectedTo(radioId) ?: return RadioSettingResult.NOT_SENT
        var built = false
        val result = runSuspendCatching {
            current.admin.setLoraConfig {
                built = true
                withRegion(this, code)
            }
        }.getOrNull()
        return settingResultOf(built, result)
    }

    /**
     * Renames the connected radio, when it is [radioId] and its own answer still reads [from].
     * The owner record the radio answered with goes back whole, with only the long name replaced.
     * After a write that may have left, the name counts as not read until the next connection.
     */
    override suspend fun rename(
        radioId: RadioId,
        from: String,
        to: String,
        isStillWanted: () -> Boolean,
    ): RadioNameResult = nameLock.withLock {
        val current = connectedTo(radioId) ?: return@withLock RadioNameResult.NotSent
        RenameSteps(
            read = { (runSuspendCatching { current.admin.getOwner() }.getOrNull() as? AdminResult.Success)?.value },
            isStillConnected = { connectedTo(radioId) === current },
            isStillWanted = isStillWanted,
            write = { runSuspendCatching { current.admin.setOwner(it) }.getOrNull() is AdminResult.Success },
            onName = { ownName.value = it },
        ).rename(from, to)
    }

    /** The client, while it is connected to the radio [radioId]. */
    private fun connectedTo(radioId: RadioId): RadioClient? =
        client?.takeIf { it.connection.value is ConnectionState.Connected && _ownRadio.value?.id == radioId }

    /**
     * Sends one private message and waits for the other radio's own acknowledgement. The library
     * also counts "a relay radio repeated it" as acknowledged; that alone is not delivery, so
     * the wait goes on until the other radio itself confirms or the time is up.
     *
     * The message id is picked first and only that message's own acknowledgement is waited for,
     * from before the message leaves, so a fast one is not missed and other traffic is passed
     * over. The library's own event stream keeps the newest 64 events only, so a flood of them
     * can still lose it; the message then counts as not confirmed and is tried again.
     */
    private suspend fun sendEncrypted(current: RadioClient, target: NodeId, key: ByteString, bytes: ByteArray, port: PortNum): SendResult =
        coroutineScope {
            val messageId = current.nextPacketId()
            val proof = CompletableDeferred<Unit>()
            val listener = launch(start = CoroutineStart.UNDISPATCHED) {
                awaitDeliveryProof(current.events, messageId, target)
                proof.complete(Unit)
            }
            val handle = current.send {
                id(messageId)
                to(target)
                wantAck()
                pkiEncrypted(key)
                data(port, bytes)
            }
            // From here on the message may be on the air, whatever goes wrong.
            val failure = runSuspendCatching { handle.await() }.fold(
                onSuccess = { outcome -> (outcome as? SendOutcome.Failure)?.let { failureOf(it.reason) } },
                onFailure = { SendResult.Failed(SendFailureReason.OTHER, it.message.orEmpty(), mayHaveLeft = true) },
            )
            val result = verdict(failure, proof, ACK_TIMEOUT, LATE_ACK_WAIT)
            listener.cancel()
            result
        }

    private fun buildClient(radio: FoundRadio): RadioClient {
        val transport = found[radio.address]?.let { BleTransport(it, resilience = RESILIENCE) }
            ?: BleTransport(address = radio.address, resilience = RESILIENCE)
        return RadioClient.Builder()
            .transport(transport)
            .storage(InMemoryStorageProvider())
            .sendAckTimeout(ACK_TIMEOUT)
            .build()
    }

    /**
     * Ends the current connection. The client is retired first, so no new send starts on it and
     * a send still waiting ends as "the radio was lost". The listener stops last, so an answer
     * that comes in until then is still handed on. Never cut short: half a close would leave a
     * connected client that nothing holds.
     */
    private suspend fun close() = withContext(NonCancellable) {
        val old = client
        client = null
        old?.let { runSuspendCatching { withTimeoutOrNull(CLOSE_TIMEOUT) { it.disconnect() } } }
        watcher?.cancelAndJoin()
        watcher = null
        _ownRadio.value = null
        _nodes.value = emptyList()
    }

    private fun fail(reason: String) {
        _state.value = RadioState.Failed(reason)
        log.add("Radio: $reason")
    }

    /** Mirrors one client's flows into this link's state until it is cancelled. */
    private suspend fun watch(current: RadioClient) = coroutineScope {
        // First, and at once: from here on every packet the client hands out is seen.
        launch(start = CoroutineStart.UNDISPATCHED) {
            current.packets.collect { packet ->
                toRadioMessage(packet, current.ownNode.value?.num)?.let { _incoming.emit(it) }
                toTextMessage(packet, current.ownNode.value?.num)?.let { _incomingText.emit(it) }
            }
        }
        launch {
            // A client that has not started yet says "not connected"; that is not news.
            current.connection.dropWhile { it is ConnectionState.Disconnected }
                .map(::toRadioState).distinctUntilChanged().collect {
                    _state.value = it
                    log.add("Radio: ${describe(it)}")
                }
        }
        // The radio's Bluetooth settings, read from the radio itself at each connection. The
        // library's own copy also takes in local writes the radio never confirmed.
        // It belongs to this connection: dropped when the connection ends, read again on the next.
        val bluetooth = MutableStateFlow<BluetoothConfig?>(null)
        launch {
            current.connection.collectLatest { state ->
                bluetooth.value = null
                ownName.value = OwnName.UNKNOWN
                if (state is ConnectionState.Connected) {
                    bluetooth.value = readBluetooth(current)
                    // The radio's name, the same way: its own answer, one question after the other.
                    nameLock.withLock { ownName.value = OwnName(readName(current), isAnswered = true) }
                }
            }
        }
        launch {
            // The battery reading changes often, so the line is logged only when it reads differently.
            var logged: String? = null
            combine(current.ownNode, current.configBundle, bluetooth, ownName, ::toOwnRadio).distinctUntilChanged().collect { own ->
                _ownRadio.value = own
                val line = own?.let { "Radio: this radio is ${it.name} ${radioIdText(it.id)}, region ${regionText(it.region)}" }
                if (line != null && line != logged) log.add(line)
                logged = line
            }
        }
        launch {
            combine(current.nodeMap(), current.ownNode) { nodes, own ->
                nodes.values.filter { it.num != own?.num }.map(::toRadioNode).sortedBy { it.name }
            }.distinctUntilChanged().collect { _nodes.value = it }
        }
    }

    private fun toRadioState(state: ConnectionState): RadioState = when (state) {
        is ConnectionState.Connected -> RadioState.Connected
        is ConnectionState.Disconnected, is ConnectionState.Disconnecting -> RadioState.Disconnected
        is ConnectionState.Failed -> RadioState.Failed(state.cause.message.orEmpty())
        else -> RadioState.Connecting
    }

    private fun describe(state: RadioState): String = when (state) {
        RadioState.Connected -> "connected"
        RadioState.Connecting -> "connecting"
        RadioState.Disconnected -> "not connected"
        is RadioState.Failed -> "failed: ${state.reason}"
    }

    private suspend fun readBluetooth(current: RadioClient): BluetoothConfig? {
        val answer = runSuspendCatching { current.admin.getConfig(AdminMessage.ConfigType.BLUETOOTH_CONFIG) }.getOrNull()
        val fresh = (answer as? AdminResult.Success)?.value?.bluetooth
        if (fresh == null) log.add("Radio: could not read its Bluetooth settings")
        return fresh
    }

    private suspend fun readName(current: RadioClient): String? {
        val answer = runSuspendCatching { current.admin.getOwner() }.getOrNull()
        val fresh = cleanRadioName((answer as? AdminResult.Success)?.value?.long_name)
        if (fresh == null) log.add("Radio: it did not give its name")
        return fresh
    }

    /** [bluetooth] and [nameRead] are the radio's own answers on this connection, never the library's copy. */
    private fun toOwnRadio(node: NodeInfo?, config: ConfigBundle?, bluetooth: BluetoothConfig?, nameRead: OwnName): OwnRadio? {
        node ?: return null
        return OwnRadio(
            nameRead = nameRead.name,
            isNameAnswered = nameRead.isAnswered,
            id = radioIdOf(node.num),
            name = nameOf(node),
            region = regionOf(config?.configs?.firstNotNullOfOrNull { it.lora }),
            pairing = pairingOf(bluetooth),
            battery = batteryOf(node.device_metrics),
            model = modelOf(config?.metadata?.hw_model ?: node.user?.hw_model),
            firmware = cleanRadioName(config?.metadata?.firmware_version)?.let { "Meshtastic ${it.take(MAX_VERSION)}" },
        )
    }

    private fun toRadioNode(node: NodeInfo) = RadioNode(
        id = radioIdOf(node.num),
        name = nameOf(node),
        hasKey = node.user?.public_key?.size == PUBLIC_KEY_BYTES,
        lastHeard = lastHeardOf(node.last_heard),
        key = node.user?.public_key?.takeIf { it.size == PUBLIC_KEY_BYTES }?.hex().orEmpty(),
    )

    private fun nameOf(node: NodeInfo): String =
        cleanRadioName(node.user?.long_name) ?: radioIdText(radioIdOf(node.num))

    private fun toSendResult(error: Throwable): SendResult.Failed = when (error) {
        is MeshtasticException.NotConnected -> SendResult.Failed(SendFailureReason.NOT_CONNECTED)
        is MeshtasticException.PayloadTooLarge -> SendResult.Failed(SendFailureReason.TOO_LARGE)
        else -> SendResult.Failed(SendFailureReason.OTHER, error.message.orEmpty())
    }

    companion object {
        private const val INCOMING_BUFFER = 64
        private const val PUBLIC_KEY_BYTES = 32

        // An exit answers whoever wrote to it: the key is that radio's own business.
        private val ANY_KEY: suspend (RadioId, String) -> KeyCheck = { _, _ -> KeyCheck.OK }

        /** Whether [message] used the key kept for the radio it names, or none is kept or said. */
        fun isFromKnownKey(message: RadioMessage, isOtherKey: (RadioId, String) -> Boolean): Boolean =
            message.key.isEmpty() || !isOtherKey(message.from, message.key)

        /** Why nothing may go to radio [to] with [key], or null when that is the key to use. */
        suspend fun keyRefusal(to: RadioId, key: ByteString?, check: suspend (RadioId, String) -> KeyCheck): SendResult.Failed? {
            if (key == null || key.size != PUBLIC_KEY_BYTES) return SendResult.Failed(SendFailureReason.KEY_UNKNOWN)
            return when (check(to, key.hex())) {
                KeyCheck.OK -> null
                KeyCheck.CHANGED -> SendResult.Failed(SendFailureReason.KEY_CHANGED)
                KeyCheck.UNREADABLE -> SendResult.Failed(SendFailureReason.KEY_UNREADABLE, "couldn't read the exit's saved key")
            }
        }

        /** 2024-01-01, in seconds since 1970: no real "last heard" time is older than this app. */
        private const val EARLIEST_REAL_TIME = 1_704_067_200L
        private val CONNECT_TIMEOUT = 90.seconds
        private val CLOSE_TIMEOUT = 10.seconds
        private const val NOT_CONFIRMED = "The other radio did not confirm it; a relay radio may have passed it on"

        /** A relayed message and its acknowledgement can take a while on a slow radio setting. */
        private val ACK_TIMEOUT = 60.seconds

        /** How long an acknowledgement may still come after the library gave up on its message. */
        private val LATE_ACK_WAIT = 10.seconds
        private val RESILIENCE = BleResilience(bondFirst = true, autoConnectFallback = true, refreshStaleGattCache = true)
        private val KEY_ERRORS = setOf(
            Routing.Error.PKI_UNKNOWN_PUBKEY,
            Routing.Error.PKI_FAILED,
            Routing.Error.PKI_SEND_FAIL_PUBLIC_KEY,
        )

        fun radioIdOf(nodeNum: Int): RadioId = RadioId.meshtastic(nodeNum.toLong())

        private const val MAX_VERSION = 24

        /** The name of [model], null when the radio gave none that says which it is. */
        fun modelOf(model: HardwareModel?): String? = when (model) {
            null, HardwareModel.UNSET, HardwareModel.PRIVATE_HW -> null
            HardwareModel.T_ECHO -> "T-Echo"
            HardwareModel.TRACKER_T1000_E -> "T1000-E"
            HardwareModel.HELTEC_V3 -> "Heltec V3"
            HardwareModel.HELTEC_V4 -> "Heltec V4"
            else -> model.name.replace('_', ' ')
        }

        /** The region in the radio settings [lora]; null while they have not arrived. */
        fun regionOf(lora: LoRaConfig?): String? = lora?.region?.name

        /** How the log names a region. */
        fun regionText(region: String?): String = when (region) {
            null -> "not read yet"
            REGION_UNSET -> "not set"
            else -> region
        }

        /** The battery reading in [metrics], or null when the radio sent none. */
        /**
         * The radio's "last heard" time, or null when it cannot be a real date: a radio whose
         * clock was never set counts from when it was switched on.
         */
        fun lastHeardOf(seconds: Int): Long? =
            Integer.toUnsignedLong(seconds).takeIf { it >= EARLIEST_REAL_TIME }

        fun batteryOf(metrics: DeviceMetrics?): RadioBattery? {
            val percent = metrics?.battery_level
            val volts = metrics?.voltage?.takeIf { it > 0f }
            return if (percent == null && volts == null) null else RadioBattery(percent, volts)
        }

        /** How a radio set up like [bluetooth] pairs; [Pairing.NOT_REPORTED] while it has not said. */
        fun pairingOf(bluetooth: BluetoothConfig?): Pairing = when (bluetooth?.mode) {
            null -> Pairing.NOT_REPORTED
            BluetoothConfig.PairingMode.NO_PIN -> Pairing.NO_CODE
            BluetoothConfig.PairingMode.RANDOM_PIN -> Pairing.RANDOM_CODE
            BluetoothConfig.PairingMode.FIXED_PIN ->
                if (bluetooth.fixed_pin == DEFAULT_PAIRING_CODE) Pairing.DEFAULT_CODE else Pairing.OWN_CODE
        }

        /** How a settings write ended: [built] says whether the library got as far as building it. */
        fun settingResultOf(built: Boolean, result: AdminResult<Unit>?): RadioSettingResult = when {
            !built -> RadioSettingResult.NOT_SENT
            result is AdminResult.Success -> RadioSettingResult.SENT
            else -> RadioSettingResult.NOT_CONFIRMED
        }

        /**
         * The regions a radio can be set to: those with a band the firmware knows. UNSET would
         * stop it sending, and a code the library has but the firmware lacks would too.
         */
        private val REGIONS = RegionCode.entries.filter { it.name in RadioRegions.BANDS }

        /** [owner] with [name] as its long name; the rest kept. */
        fun withLongName(owner: User, name: String): User = owner.newBuilder().long_name(name).build()

        /** [current] with [region] as its region; the rest kept. */
        fun withRegion(current: LoRaConfig, region: RegionCode): LoRaConfig = current.newBuilder().region(region).build()

        /** [current] with Bluetooth on and [code] as its fixed pairing code; the rest kept. */
        fun withOwnCode(current: BluetoothConfig, code: Int): BluetoothConfig =
            current.newBuilder().enabled(true).mode(BluetoothConfig.PairingMode.FIXED_PIN).fixed_pin(code).build()

        /**
         * A failure the library reports for a message it had already taken. The radio going away
         * while the message waits for its acknowledgement ends here too, so "not connected" from
         * this side does not mean the message stayed on the phone.
         */
        fun failureOf(failure: SendFailure): SendResult.Failed =
            SendResult.Failed(reasonOf(failure), failure.toString(), mayHaveLeft = !neverLeft(failure))

        private fun reasonOf(failure: SendFailure): SendFailureReason = when (failure) {
            SendFailure.NoRoute -> SendFailureReason.NO_ROUTE
            SendFailure.MaxRetransmit, SendFailure.AckTimeout, SendFailure.Timeout -> SendFailureReason.NO_ACK
            SendFailure.Disconnected, SendFailure.HandshakeFailed -> SendFailureReason.NOT_CONNECTED
            is SendFailure.Other -> if (failure.routingError in KEY_ERRORS) SendFailureReason.KEY_UNKNOWN else SendFailureReason.OTHER
            is SendFailure.QueueRejected ->
                if (failure.res == Routing.Error.PKI_SEND_FAIL_PUBLIC_KEY.value) SendFailureReason.KEY_UNKNOWN else SendFailureReason.OTHER
            else -> SendFailureReason.OTHER
        }

        /**
         * The kinds that show the message cannot have reached the other radio's app: the library
         * or this radio's own queue held it back. A routing error is not one of them, a key error
         * included: any radio on the way can report one for a message that already left, and the
         * library does not say which radio it came from.
         */
        private fun neverLeft(failure: SendFailure): Boolean = when (failure) {
            SendFailure.HandshakeFailed, SendFailure.Cancelled, SendFailure.IdCollision, SendFailure.QueueFull -> true
            is SendFailure.QueueRejected -> true
            else -> false
        }

        /**
         * Whether [report] shows that the radio [target] itself got the message [id]. An
         * acknowledgement our own radio made up after overhearing a relay, one from any third
         * radio, or one whose proof the radio checked and found wrong, is not that.
         */
        fun isDeliveryProof(report: MeshEvent.RoutingReport, id: MessageId, target: NodeId): Boolean =
            report.requestId == id && report.isAck && report.from == target &&
                report.ackProof != MeshPacket.AckProofStatus.ACK_PROOF_INVALID

        /** Returns the report in [events] that shows the radio [target] itself got the message [id]. */
        suspend fun awaitDeliveryProof(events: Flow<MeshEvent>, id: MessageId, target: NodeId): MeshEvent.RoutingReport =
            events.filterIsInstance<MeshEvent.RoutingReport>().first { isDeliveryProof(it, id, target) }

        /**
         * How a send ended. The other radio's own acknowledgement decides: with it the message is
         * delivered even if the library gave up meanwhile, and without it inside [wait] the
         * message is not confirmed even if the library was content. When the library gives up on
         * a message that may have left, its acknowledgement can still be on the way over another
         * path, so it gets [lateWait] more.
         */
        suspend fun verdict(
            libraryFailure: SendResult.Failed?,
            proof: Deferred<Unit>,
            wait: Duration,
            lateWait: Duration,
        ): SendResult {
            val extra = when {
                libraryFailure == null -> wait
                libraryFailure.mayHaveLeft -> lateWait
                else -> Duration.ZERO
            }
            val proven = proof.isCompleted || withTimeoutOrNull(extra) { proof.await() } != null
            return when {
                proven -> SendResult.Delivered
                libraryFailure != null -> libraryFailure
                else -> SendResult.Failed(SendFailureReason.NO_ACK, NOT_CONFIRMED)
            }
        }

        /**
         * The btc-offgrid message in [packet], or null when the packet is anything else. Only
         * private port packets addressed to this radio itself count: a broadcast, or a message
         * for another radio that this radio merely overheard, is never handed on.
         */
        fun toRadioMessage(packet: MeshPacket, ownNodeNum: Int?): RadioMessage? = directOn(packet, ownNodeNum, PortNum.PRIVATE_APP)

        /** A direct text message to this radio itself, as any Meshtastic app sends one; null otherwise. */
        fun toTextMessage(packet: MeshPacket, ownNodeNum: Int?): RadioMessage? = directOn(packet, ownNodeNum, PortNum.TEXT_MESSAGE_APP)

        private fun directOn(packet: MeshPacket, ownNodeNum: Int?, port: PortNum): RadioMessage? {
            val data = packet.decoded ?: return null
            val isForThisRadio = ownNodeNum != null && packet.to == ownNodeNum && packet.from != ownNodeNum
            if (data.portnum != port || !isForThisRadio) return null
            return RadioMessage(
                from = radioIdOf(packet.from),
                bytes = data.payload.toByteArray(),
                encrypted = packet.pki_encrypted,
                // The radio fills this in with the key it decrypted the message with.
                key = packet.public_key.hex(),
            )
        }
    }
}

/**
 * What is known of the connected radio's own name: [name] as it answered, cleaned, and whether
 * the asking is over. [UNKNOWN] while the answer is out and after a write of the name.
 */
internal data class OwnName(val name: String?, val isAnswered: Boolean) {
    companion object {
        val UNKNOWN = OwnName(null, isAnswered = false)
    }
}

/**
 * The steps of a rename, in the one order that is safe. [read] asks the radio for its owner
 * record, null when it gave none. [isStillConnected] says whether that radio is still the one
 * connected. [isStillWanted] says whether the caller still wants the write. [write] sends an
 * owner record and says whether the radio confirmed. [onName] is told what is known of the
 * radio's name from then on.
 */
internal class RenameSteps(
    private val read: suspend () -> User?,
    private val isStillConnected: () -> Boolean,
    private val isStillWanted: () -> Boolean,
    private val write: suspend (User) -> Boolean,
    private val onName: (OwnName) -> Unit,
) {
    /**
     * Writes [to] in place of [from]. Nothing is written when the radio gives no record. The
     * read took time, so its answer is used only when that radio is still the connected one:
     * otherwise nothing is noted or written. A name other than [from] is noted and not written
     * over. The caller is asked last whether it still wants the write, and nothing is waited
     * for between its yes and the write. From the write on nothing is known of the name until
     * the next connection reads it.
     */
    suspend fun rename(from: String, to: String): RadioNameResult {
        val owner = read() ?: return RadioNameResult.NotSent
        if (!isStillConnected()) return RadioNameResult.NotSent
        val name = cleanRadioName(owner.long_name)
        if (name != from) {
            // A fresh answer from the radio: the tab shows it from now on.
            onName(OwnName(name, isAnswered = true))
            return RadioNameResult.Differs(name.orEmpty())
        }
        if (!isStillWanted()) return RadioNameResult.Dropped
        onName(OwnName.UNKNOWN)
        return if (write(MeshtasticRadioLink.withLongName(owner, to))) RadioNameResult.Sent else RadioNameResult.NotConfirmed
    }
}
