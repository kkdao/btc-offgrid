package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An exit that announced itself: its [key] as hex, the work it asks for a link, and when it was heard, in seconds. */
data class KnownExit(val id: String, val key: String, val linkCost: Double, val lastHeard: Long)

/** Locks a secret so that only this phone can read it, and opens it again. */
interface SecretBox {
    fun lock(secret: ByteArray): ByteArray

    /** Null when what locked [locked] is gone for good, so nothing can ever open it. Throws when it failed for now. */
    fun open(locked: ByteArray): ByteArray?
}

/**
 * What this phone keeps for Reticulum: its own key, locked with [box], the proof of work its
 * announces carry as an exit, the region of its radio, how long that sent in the last hour, and
 * the exits it heard.
 */
@OptIn(ExperimentalStdlibApi::class)
class ReticulumState(private val preferences: PreferencesDataSource, private val box: SecretBox) {
    private val lock = Mutex()

    /**
     * This phone's own key. The first time, and when the old one can never be read again, it is
     * [make]d and used only once it reads back as kept: with a key that is gone after a restart,
     * an exit would be another one to every sender that picked it.
     */
    suspend fun key(make: () -> ByteArray): ByteArray = lock.withLock {
        val kept = preferences.getString(PreferenceKeys.OFFGRID_RETICULUM_KEY, "")
        val old = runCatching { kept.hexToByteArray() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(box::open)
        old ?: make().also { fresh ->
            // The proof of work was for the key before.
            preferences.setString(PreferenceKeys.OFFGRID_RETICULUM_STAMP, "")
            preferences.setString(PreferenceKeys.OFFGRID_RETICULUM_KEY, box.lock(fresh).toHexString())
            val again = box.open(preferences.getString(PreferenceKeys.OFFGRID_RETICULUM_KEY, "").hexToByteArray())
            check(again.contentEquals(fresh)) { "this phone could not keep its key" }
        }
    }

    /** The proof of work kept for [key], empty while there is none. */
    suspend fun stamp(): ByteArray =
        runSuspendCatching { preferences.getString(PreferenceKeys.OFFGRID_RETICULUM_STAMP, "").hexToByteArray() }.getOrDefault(ByteArray(0))

    suspend fun setStamp(stamp: ByteArray) = preferences.setString(PreferenceKeys.OFFGRID_RETICULUM_STAMP, stamp.toHexString())

    /** The region picked for the radio, one of [RNodeSettings.BY_REGION], or null while none is: the radio then stays off. */
    suspend fun region(): String? =
        preferences.getString(PreferenceKeys.OFFGRID_RETICULUM_REGION, "").takeIf { it in RNodeSettings.BY_REGION }

    suspend fun setRegion(region: String) = preferences.setString(PreferenceKeys.OFFGRID_RETICULUM_REGION, region)

    /** The exits heard so far, the last one heard first. A line that does not read is left out. */
    suspend fun exits(): List<KnownExit> =
        preferences.getString(PreferenceKeys.OFFGRID_RETICULUM_EXITS, "").lines().mapNotNull { line ->
            val parts = line.split(' ')
            if (parts.size != FIELDS) return@mapNotNull null
            val linkCost = parts[COST].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null
            parts[HEARD].toLongOrNull()?.let { KnownExit(parts[0], parts[1], linkCost, it) }
        }

    suspend fun setExits(exits: List<KnownExit>) = preferences.setString(
        PreferenceKeys.OFFGRID_RETICULUM_EXITS,
        exits.joinToString("\n") { "${it.id} ${it.key} ${it.linkCost} ${it.lastHeard}" },
    )

    /** The milliseconds the radio sent in each minute since 1970 that [HourOfSending] still counts. */
    suspend fun sentMinutes(): Map<Long, Long> =
        preferences.getString(PreferenceKeys.OFFGRID_RETICULUM_SENT, "").lines().mapNotNull { line ->
            val minute = line.substringBefore(' ').toLongOrNull()
            val ms = line.substringAfter(' ').toLongOrNull()
            if (minute == null || ms == null) null else minute to ms
        }.toMap()

    suspend fun setSentMinutes(sent: Map<Long, Long>) = preferences.setString(
        PreferenceKeys.OFFGRID_RETICULUM_SENT,
        sent.entries.joinToString("\n") { "${it.key} ${it.value}" },
    )

    private companion object {
        const val FIELDS = 4
        const val COST = 2
        const val HEARD = 3
    }
}
