package com.github.jvsena42.mandacaru.data.wallet

import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * The transaction this phone built and showed to the signer, while it waits to be signed and
 * sent. Saved in [file] (in the app's private folder), so the check of the signed one still runs
 * if Android stops the app while the person is at the signer. Null [file] keeps it in memory.
 */
class PendingSend(private val file: File? = null) {

    private val _built = MutableStateFlow<BuiltSend?>(null)
    val built: StateFlow<BuiltSend?> = _built.asStateFlow()

    /** The wallet it spends from, to mark its coins spent once it is sent; null if unknown. */
    @Volatile var descriptor: SpendableDescriptor? = null
        private set

    private val lock = Any()

    init {
        val saved = file?.takeIf { it.exists() }?.let { f ->
            runCatching { gson.fromJson(f.readText(), Saved::class.java) }.getOrNull()
        }
        if (saved?.built?.psbtBase64.isNullOrEmpty()) {
            file?.delete()
        } else {
            _built.value = saved?.built
            descriptor = saved?.let { s ->
                val network = s.network?.let(::bdkNetworkNamed)
                if (s.descriptor != null && network != null) SpendableDescriptor(s.descriptor, network, s.hasKeyOrigin) else null
            }
        }
    }

    fun set(send: BuiltSend, wallet: SpendableDescriptor? = null) {
        synchronized(lock) {
            file?.let { f ->
                f.parentFile?.mkdirs()
                val tmp = File(f.path + ".tmp")
                tmp.writeText(gson.toJson(Saved(send, wallet?.text, wallet?.network?.name, wallet?.hasKeyOrigin ?: false)))
                tmp.renameTo(f)
            }
            descriptor = wallet
            _built.value = send
        }
    }

    fun clear() {
        synchronized(lock) {
            file?.delete()
            descriptor = null
            _built.value = null
        }
    }

    private data class Saved(
        val built: BuiltSend?,
        val descriptor: String?,
        val network: String?,
        val hasKeyOrigin: Boolean,
    )

    private companion object {
        val gson = Gson()
    }
}
