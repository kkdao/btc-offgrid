package com.github.jvsena42.mandacaru.presentation.ui.screens.settings

sealed interface SettingsEvents {
    data class OnExportLogs(val uri: android.net.Uri) : SettingsEvents
    data class OpenReleasePage(val url: String) : SettingsEvents
    data object OpenDeveloperLogs : SettingsEvents
}
