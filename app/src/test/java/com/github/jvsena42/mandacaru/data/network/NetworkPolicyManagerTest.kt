package com.github.jvsena42.mandacaru.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito

class NetworkPolicyManagerTest {

    @Test
    fun `Wi-Fi counts as ready only once the app is bound to it`() {
        val cm = Mockito.mock(ConnectivityManager::class.java)
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.getSystemService(ConnectivityManager::class.java)).thenReturn(cm)
        val wifi = Mockito.mock(Network::class.java)
        val callback = ArgumentCaptor.forClass(ConnectivityManager.NetworkCallback::class.java)

        Mockito.mockConstruction(
            NetworkRequest.Builder::class.java,
            Mockito.withSettings().defaultAnswer(Mockito.RETURNS_SELF),
        ).use {
            val policy = NetworkPolicyManager(context, MapPreferences())
            policy.apply()
            Mockito.verify(cm).requestNetwork(Mockito.any(), callback.capture())

            Mockito.`when`(cm.bindProcessToNetwork(wifi)).thenReturn(false)
            callback.value.onAvailable(wifi)
            assertTrue(policy.isWaitingForWifi.value)

            Mockito.`when`(cm.bindProcessToNetwork(wifi)).thenReturn(true)
            callback.value.onAvailable(wifi)
            assertFalse(policy.isWaitingForWifi.value)
        }
    }
}
