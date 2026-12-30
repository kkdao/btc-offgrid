package com.github.jvsena42.mandacaru.fakes

import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNameResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.domain.offgrid.Stamper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.filter

/**
 * Hand-rolled fake of [RadioLink]. Records what was sent, answers every send with [onSend]
 * (delivered by default) and lets a test push messages in with [receive].
 */
class FakeRadioLink(val ownId: RadioId = mesh(0x0000_0001L)) : RadioLink {

    /** Makes the stamps for what a sender here asks; null as a link from before them. */
    override var stamper: Stamper? = null

    override val state = MutableStateFlow<RadioState>(RadioState.Connected)
    override val ownRadio = MutableStateFlow<OwnRadio?>(OwnRadio(ownId, "Fake radio", "JP"))
    override val nodes = MutableStateFlow<List<RadioNode>>(emptyList())

    private val messages = MutableSharedFlow<RadioMessage>(extraBufferCapacity = 64)
    override val incoming: Flow<RadioMessage> = messages

    /** The key of every radio that counts as its own; null holds nobody to one. */
    var exitKey: String? = null
    override val incomingFromExit: Flow<RadioMessage> = messages.filter { exitKey == null || it.key == exitKey }

    private val texts = MutableSharedFlow<RadioMessage>(extraBufferCapacity = 64)
    override val incomingText: Flow<RadioMessage> = texts
    val sentTexts = mutableListOf<Pair<RadioId, String>>()

    suspend fun receiveText(from: RadioId, text: String, encrypted: Boolean = true) {
        texts.emit(RadioMessage(from, text.toByteArray(Charsets.UTF_8), encrypted))
    }

    override suspend fun sendText(to: RadioId, text: String): SendResult {
        sentTexts.add(to to text)
        return SendResult.Delivered
    }

    var foundRadios: List<FoundRadio> = emptyList()
    val connectedTo = mutableListOf<FoundRadio>()
    var onConnect: () -> Unit = { state.value = RadioState.Connected }
    val sent = mutableListOf<Pair<RadioId, ByteArray>>()
    var onSend: suspend (to: RadioId, bytes: ByteArray) -> SendResult = { _, _ -> SendResult.Delivered }
    val pairingCodes = mutableListOf<Pair<RadioId, Int>>()
    var onSetPairingCode: suspend (code: Int) -> RadioSettingResult = { RadioSettingResult.SENT }
    override val regions = listOf("JP", "EU_868", "US")
    val regionWrites = mutableListOf<Pair<RadioId, String>>()
    var onSetRegion: suspend (region: String) -> RadioSettingResult = { RadioSettingResult.SENT }

    suspend fun receive(from: RadioId, bytes: ByteArray, encrypted: Boolean = true, key: String = "") {
        messages.emit(RadioMessage(from, bytes, encrypted, key))
    }

    override fun scan(): Flow<FoundRadio> = foundRadios.asFlow()

    override suspend fun connect(radio: FoundRadio) {
        connectedTo.add(radio)
        onConnect()
    }

    override suspend fun disconnect() {
        state.value = RadioState.Disconnected
    }

    override suspend fun send(to: RadioId, bytes: ByteArray): SendResult {
        sent.add(to to bytes)
        return onSend(to, bytes)
    }

    val answered = mutableListOf<Pair<RadioId, ByteArray>>()

    override suspend fun answer(to: RadioId, bytes: ByteArray): SendResult {
        answered.add(to to bytes)
        return send(to, bytes)
    }

    override suspend fun setPairingCode(radioId: RadioId, code: Int): RadioSettingResult {
        pairingCodes.add(radioId to code)
        return onSetPairingCode(code)
    }

    override suspend fun setRegion(radioId: RadioId, region: String): RadioSettingResult {
        regionWrites.add(radioId to region)
        return onSetRegion(region)
    }

    /** The name the radio gives when it is asked right before a write; null for a radio that gives none. */
    var nameOnRadio: String? = "Fake radio"
    val nameWrites = mutableListOf<Triple<RadioId, String, String>>()
    var onRename: suspend (to: String) -> RadioNameResult = { RadioNameResult.Sent }

    /** Runs while the radio is asked for its name right before a write. */
    var onNameRead: suspend () -> Unit = {}

    /**
     * Like the real link: nothing is written unless the radio's own name is still [from] and the
     * caller still wants it, another name is noted, and nothing is known of the name after a write.
     */
    override suspend fun rename(radioId: RadioId, from: String, to: String, isStillWanted: () -> Boolean): RadioNameResult {
        if (ownRadio.value?.id != radioId) return RadioNameResult.NotSent
        onNameRead()
        val name = nameOnRadio ?: return RadioNameResult.NotSent
        if (name != from) {
            ownRadio.value = ownRadio.value?.copy(nameRead = name, isNameAnswered = true)
            return RadioNameResult.Differs(name)
        }
        if (!isStillWanted()) return RadioNameResult.Dropped
        ownRadio.value = ownRadio.value?.copy(nameRead = null, isNameAnswered = false)
        nameWrites.add(Triple(radioId, from, to))
        return onRename(to).also { if (it == RadioNameResult.Sent) nameOnRadio = to }
    }
}
