package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/** What Android wants before the app may look for a radio. */
internal fun bluetoothPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

internal fun hasBluetoothPermissions(context: Context): Boolean =
    bluetoothPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

/** Android 10 and 11 find no radio while Location is off. */
internal fun needsLocation(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationOn(context)

internal fun isLocationOn(context: Context): Boolean {
    val manager = context.getSystemService(LocationManager::class.java) ?: return true
    return LocationManagerCompat.isLocationEnabled(manager)
}
