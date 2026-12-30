package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatchState
import com.github.jvsena42.mandacaru.data.wallet.SpendableCheck
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.data.wallet.scriptHexOf
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.bitcoindevkit.Network

/** What [watch] waits for, as the card with the wallets shows and changes it. Does nothing without one. */
internal class WalletWatch(private val watch: PaymentWatch?) {

    val changes: Flow<PaymentWatchState> = watch?.state ?: emptyFlow()

    /** What is watched for [wallet], and nothing of another one. */
    fun shown(wallet: SpendableDescriptor?): PaymentWatchState {
        val state = watch?.state?.value ?: return PaymentWatchState()
        val key = wallet?.fileKey
        return state.copy(
            addresses = state.addresses.filter { it.wallet == key },
            told = state.told.filter { it.wallet == key },
            isFull = state.addresses.count { !it.isPaid } >= PaymentWatch.MAX_ADDRESSES,
        )
    }

    /** The script hashes paid by what the radio brought, checked by this phone. Another wallet can have the same ones as [wallet]. */
    suspend fun paid(wallet: SpendableDescriptor): Set<String> {
        watch?.load()
        return watch?.state?.value?.told.orEmpty().filter { it.network.name == wallet.network.name }.map { it.scriptHash }.toSet()
    }

    /** Has the exit watch [address] of [wallet], once the user said they want that. */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun watch(wallet: SpendableDescriptor, address: String) {
        val network = OffgridNetwork.fromName(wallet.network.name) ?: return
        val script = scriptHexOf(address, wallet.network)?.hexToByteArray() ?: return
        watch?.watch(wallet.fileKey, network, address, script)
    }

    /** Keeps the user's answer; a yes also counts for the [address] on show. */
    suspend fun setWanted(isWanted: Boolean, wallet: SpendableDescriptor?, address: String?) {
        watch?.setWanted(isWanted)
        if (isWanted && wallet != null && address != null) watch(wallet, address)
    }

    /** Lets go of what is watched for a removed wallet. */
    suspend fun forget(descriptor: String, network: Network) {
        val removed = (SpendableDescriptor.check(descriptor, network) as? SpendableCheck.Usable)?.descriptor ?: return
        watch?.forget(removed.fileKey)
    }
}
