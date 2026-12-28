package com.github.jvsena42.mandacaru.domain.offgrid

/** The most bytes of a name a radio keeps and sends on (Meshtastic firmware 2.8, MAX_LONG_NAME_BYTES). */
const val RADIO_NAME_MAX_BYTES = 24

/** Longer than any name a radio's firmware ever kept (39 bytes): such a name is not saved to put back. */
private const val SAVED_NAME_MAX_BYTES = 39

/**
 * The names a radio carries when its owner names it as an exit, and when the name is taken off
 * again. Every name here was cleaned with [cleanRadioName] first, so what a screen shows is
 * exactly what is written to the radio.
 */
object ExitName {

    /** Whether [name] says the radio is an exit. */
    fun isTagged(name: String): Boolean = name.trimEnd().endsWith(EXIT_NAME_TAG)

    /**
     * [name] with the tag at its end, cut on a whole character so that all of it fits in what a
     * radio keeps. Null when [name] already ends in the tag, or has nothing that draws to put the tag behind.
     */
    fun tagged(name: String): String? {
        if (isTagged(name)) return null
        val room = RADIO_NAME_MAX_BYTES - EXIT_NAME_TAG.toByteArray(Charsets.UTF_8).size
        val base = cut(name.trim(), room).trimEnd()
        // A base that draws nothing would read back as no name once the tag is off again.
        return if (cleanRadioName(base) == null) null else base + EXIT_NAME_TAG
    }

    /**
     * The name to write when the tag is taken off [name]. [saved] is the name kept for this radio
     * before it was tagged, and is put back only when [name] is still what tagging it gives:
     * a radio renamed since, by anyone, just loses the tag. Null when [name] has no tag, or
     * nothing that draws would be left.
     */
    fun untagged(name: String, saved: String?): String? {
        if (!isTagged(name)) return null
        val shown = name.trimEnd()
        if (saved != null && tagged(saved) == shown) return saved
        return shown.removeSuffix(EXIT_NAME_TAG).trim().takeIf { cleanRadioName(it) != null }
    }

    /** Whether [name] is one worth keeping to put back: not tagged, not blank, not longer than a radio's name can be. */
    fun isWorthSaving(name: String): Boolean =
        name.isNotBlank() && !isTagged(name) && name.toByteArray(Charsets.UTF_8).size <= SAVED_NAME_MAX_BYTES

    /** [text] up to [maxBytes] bytes of UTF-8, never ending inside a character. */
    private fun cut(text: String, maxBytes: Int): String {
        val kept = StringBuilder()
        var bytes = 0
        var at = 0
        while (at < text.length) {
            val point = text.codePointAt(at)
            val size = String(Character.toChars(point)).toByteArray(Charsets.UTF_8).size
            if (bytes + size > maxBytes) break
            kept.appendCodePoint(point)
            bytes += size
            at += Character.charCount(point)
        }
        return kept.toString()
    }
}

/** How a write of a radio's name ended. */
sealed interface RadioNameResult {
    /** Sent, and the radio confirmed. A radio restarts after its name changed. */
    data object Sent : RadioNameResult

    /** Nothing was sent: that radio was not the one connected, or it did not give its name. */
    data object NotSent : RadioNameResult

    /**
     * Nothing was sent: by the time the write was due the caller no longer wanted it. A radio
     * was picked on the Radio tab by then, or the phone was no exit any more.
     */
    data object Dropped : RadioNameResult

    /** The radio did not confirm: it may have the old name or the new one. */
    data object NotConfirmed : RadioNameResult

    /** Nothing was sent: the radio's name, read right before the write, is [name] and not the one shown. */
    data class Differs(val name: String) : RadioNameResult
}
