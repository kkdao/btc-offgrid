package com.github.jvsena42.mandacaru.presentation.ui.screens.settings

import androidx.compose.runtime.Stable
import com.florestad.Network
import com.github.jvsena42.mandacaru.domain.floresta.WalletBirthday
import com.github.jvsena42.mandacaru.domain.geoip.PEER_FLAGS_ENABLED_BY_DEFAULT
import com.github.jvsena42.mandacaru.domain.model.UpdateStatus
import com.github.jvsena42.mandacaru.domain.settings.ADVANCED_FEATURES_ENABLED_BY_DEFAULT
import com.github.jvsena42.mandacaru.domain.wallet.DescriptorUtils

data class PendingDescriptor(
    val descriptor: String,
    val summary: DescriptorUtils.DescriptorSummary,
)

@Stable
data class SettingsUiState(
    val descriptorText: String = "",
    val isDescriptorScanSheetOpen: Boolean = false,
    val descriptorScanProgress: Float = 0f,
    val descriptorScanError: String = "",
    val pendingScannedDescriptor: PendingDescriptor? = null,
    val descriptorToShare: String? = null,
    val electrumAddress: String = "",
    val electrumPortText: String = "",
    val savedElectrumPort: String = "",
    val defaultElectrumPort: String = "",
    val electrumPortError: Int? = null,
    val nodeAddress: String = "",
    val nodeAddressError: Int? = null,
    val isNodeAddressValid: Boolean = false,
    val snackBarMessage: String = "",
    val selectedNetwork: String = "",
    val isLoading: Boolean = false,
    val descriptors: List<String> = emptyList(),
    /** The wallets kept on this phone for building sends, shown when the node lists none. */
    val keptWallets: List<String> = emptyList(),
    val needsDescriptor: Boolean = false,
    val network: List<Network> = Network.entries,
    val isDescriptorsExpanded: Boolean = false,
    val isNetworkExpanded: Boolean = false,
    val isNodeExpanded: Boolean = false,
    val isAboutExpanded: Boolean = false,
    val isDonateExpanded: Boolean = false,
    val walletBirthdayYear: Int = WalletBirthday.defaultYear(),
    val isBirthdayExpanded: Boolean = false,
    val isBirthdayPickerOpen: Boolean = false,
    val pendingBirthdayYear: Int? = null,
    /** An older year picked for the wallet about to be loaded, null to keep [walletBirthdayYear]. */
    val loadFromYear: Int? = null,
    val isLoadYearPickerOpen: Boolean = false,
    /** No node runs on this phone (Sender only), so there is no search to start earlier. */
    val isNodeOff: Boolean = false,
    val updateStatus: UpdateStatus = UpdateStatus(),
    val isRescanning: Boolean = false,
    val rescanBlocksProcessed: Int? = null,
    val rescanBlocksTotal: Int? = null,
    val useAlsoMobileData: Boolean = false,
    val isDataUsageExpanded: Boolean = false,
    val enableAdvancedFeatures: Boolean = ADVANCED_FEATURES_ENABLED_BY_DEFAULT,
    val isPeerFlagsEnabled: Boolean = PEER_FLAGS_ENABLED_BY_DEFAULT,
    val isPeerFlagsExpanded: Boolean = false,
    val isDeveloperToolsExpanded: Boolean = false,
) {
    /** Only the mainnet search starts at a year. */
    val isLoadYearAsked: Boolean get() = selectedNetwork == Network.BITCOIN.name && !isNodeOff
}
