package com.github.jvsena42.mandacaru.presentation.ui.screens.main

import androidx.annotation.DrawableRes
import com.github.jvsena42.mandacaru.R



enum class Destinations(
    val route: String,
    val label: String,
    @DrawableRes val icon: Int
) {
    NODE(route = "Node", label = "Node", R.drawable.ic_node),
    BLOCKCHAIN(route = "Blockchain", label = "Blocks", R.drawable.ic_blockchain),
    TRANSACTION(route = "Transaction", label = "Wallet", R.drawable.ic_transaction),
    RADIO(route = "Radio", label = "Radio", R.drawable.ic_radio),
    SETTINGS(route = "Settings", label = "Settings", R.drawable.ic_settings);

    companion object {
        /** The extra a notification puts on the intent that opens the app, naming the tab to show. */
        const val EXTRA_OPEN_TAB = "open_tab"

        /** The tab an intent asked for by name, or null when it names none of them. */
        fun asked(name: String?): Destinations? = entries.firstOrNull { it.name == name }
    }
}
