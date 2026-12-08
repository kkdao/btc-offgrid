package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The transaction this phone built and showed to the signer, while it waits for the signed one.
 * Kept in memory only: after a restart the person builds it again.
 */
class PendingSend {
    private val _built = MutableStateFlow<BuiltSend?>(null)
    val built: StateFlow<BuiltSend?> = _built.asStateFlow()

    fun set(send: BuiltSend) {
        _built.value = send
    }

    fun clear() {
        _built.value = null
    }
}
