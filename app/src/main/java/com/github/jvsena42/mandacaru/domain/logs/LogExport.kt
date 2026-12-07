package com.github.jvsena42.mandacaru.domain.logs

import java.io.File

/** Copies the node's log, redacted, to a file of its own for sharing. */
object LogExport {

    /**
     * Each export gets its own name, so an app that opens an earlier share later still reads
     * that share and not a newer one, which may come from another network's log.
     */
    fun copyForSharing(logFile: File, shareDir: File, nowMs: Long = System.currentTimeMillis()): File {
        shareDir.mkdirs()
        val network = logFile.parentFile?.name ?: "node"
        val copy = File(shareDir, "debug-$network-$nowMs.log")
        LogRedactor.copyRedacted(logFile, copy)
        return copy
    }
}
