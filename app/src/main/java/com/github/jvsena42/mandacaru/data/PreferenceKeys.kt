package com.github.jvsena42.mandacaru.data

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey

enum class PreferenceKeys(val dataStoreKey: Preferences.Key<String>) {
    CURRENT_NETWORK(stringPreferencesKey("CURRENT_NETWORK")),
    CURRENT_RPC_PORT(stringPreferencesKey("CURRENT_RPC_PORT")),
    PENDING_UTREEXO_SNAPSHOT(stringPreferencesKey("PENDING_UTREEXO_SNAPSHOT")),
    WALLET_BIRTHDAY_YEAR(stringPreferencesKey("WALLET_BIRTHDAY_YEAR")),
    WALLET_NEEDS_RESCAN(stringPreferencesKey("WALLET_NEEDS_RESCAN")),
    UPDATE_LAST_CHECK(stringPreferencesKey("UPDATE_LAST_CHECK")),
    UPDATE_LATEST_VERSION(stringPreferencesKey("UPDATE_LATEST_VERSION")),
    UPDATE_LATEST_APK_URL(stringPreferencesKey("UPDATE_LATEST_APK_URL")),
    UPDATE_SEEN_VERSION(stringPreferencesKey("UPDATE_SEEN_VERSION")),
    GEOIP_LAST_CHECK(stringPreferencesKey("GEOIP_LAST_CHECK")),
    GEOIP_DB_MONTH(stringPreferencesKey("GEOIP_DB_MONTH")),
    GEOIP_FLAGS_ENABLED(stringPreferencesKey("GEOIP_FLAGS_ENABLED")),
    USE_ALSO_MOBILE_DATA(stringPreferencesKey("USE_ALSO_MOBILE_DATA")),
    ENABLE_ADVANCED_FEATURES(stringPreferencesKey("ENABLE_ADVANCED_FEATURES")),
    CUSTOM_ELECTRUM_PORT(stringPreferencesKey("CUSTOM_ELECTRUM_PORT")),
    TOR_ENABLED(stringPreferencesKey("TOR_ENABLED")),
    CUSTOM_TOR_PROXY(stringPreferencesKey("CUSTOM_TOR_PROXY")),
    TOR_MODE(stringPreferencesKey("TOR_MODE")),
    OFFGRID_EXIT_MODE(stringPreferencesKey("OFFGRID_EXIT_MODE")),
    OFFGRID_SENDER_ONLY(stringPreferencesKey("OFFGRID_SENDER_ONLY")),
    OFFGRID_EXIT_ID(stringPreferencesKey("OFFGRID_EXIT_ID")),

    /** The public key each picked exit radio had when first used: "radioId keyHex" lines. */
    OFFGRID_EXIT_KEYS(stringPreferencesKey("OFFGRID_EXIT_KEYS")),
    OFFGRID_RADIO_ADDRESS(stringPreferencesKey("OFFGRID_RADIO_ADDRESS")),

    /** The name each radio had before this app named it as an exit: "radioId name" lines. */
    OFFGRID_RADIO_NAMES(stringPreferencesKey("OFFGRID_RADIO_NAMES")),

    /** This phone's own Reticulum key, locked with a key only this phone has. */
    OFFGRID_RETICULUM_KEY(stringPreferencesKey("OFFGRID_RETICULUM_KEY")),

    /** The proof of work this phone's announces carry as an exit, made for that key. */
    OFFGRID_RETICULUM_STAMP(stringPreferencesKey("OFFGRID_RETICULUM_STAMP")),

    /** As OFFGRID_EXIT_ID and OFFGRID_RADIO_ADDRESS, for Reticulum, so each kind of radio finds its own again. */
    OFFGRID_RETICULUM_EXIT_ID(stringPreferencesKey("OFFGRID_RETICULUM_EXIT_ID")),
    OFFGRID_RETICULUM_RADIO_ADDRESS(stringPreferencesKey("OFFGRID_RETICULUM_RADIO_ADDRESS")),
    OFFGRID_RETICULUM_REGION(stringPreferencesKey("OFFGRID_RETICULUM_REGION")),

    /** The exits heard on Reticulum: "id key linkCost lastHeard" lines, the last one heard first. */
    OFFGRID_RETICULUM_EXITS(stringPreferencesKey("OFFGRID_RETICULUM_EXITS")),

    /** How long the radio sent in the last hour, where a region limits it: "minute milliseconds" lines. */
    OFFGRID_RETICULUM_SENT(stringPreferencesKey("OFFGRID_RETICULUM_SENT")),

    /** The addresses this phone waits for payments to, and whether its user wants that. */
    OFFGRID_PAYMENT_WATCH(stringPreferencesKey("OFFGRID_PAYMENT_WATCH")),
    OFFGRID_USE_SERVER(stringPreferencesKey("OFFGRID_USE_SERVER")),
    OFFGRID_OWN_SERVER(stringPreferencesKey("OFFGRID_OWN_SERVER")),

    /** Only read, for a server saved by 0.1.0-beta: the network is kept with the address now. */
    OFFGRID_OWN_SERVER_NETWORK(stringPreferencesKey("OFFGRID_OWN_SERVER_NETWORK")),

    /**
     * The wallets the send card can build from, as "NETWORK descriptor" lines; the first line of
     * a network is the one in use.
     */
    OFFLINE_WALLET_DESCRIPTORS(stringPreferencesKey("OFFLINE_WALLET_DESCRIPTORS")),

    /** The networks whose node wallets were copied into the list once, one name per line. */
    OFFLINE_WALLET_IMPORTED(stringPreferencesKey("OFFLINE_WALLET_IMPORTED")),

    /** When each wallet file's coins were last read: "fileKey seconds" lines. */
    OFFLINE_WALLET_READ_AT(stringPreferencesKey("OFFLINE_WALLET_READ_AT"))
}
