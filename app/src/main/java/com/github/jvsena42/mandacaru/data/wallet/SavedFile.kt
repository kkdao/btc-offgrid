package com.github.jvsena42.mandacaru.data.wallet

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Writes [text] to [file] whole or not at all: on the disk under another name first, then put in
 * place by one rename, so a phone that loses power midway keeps the old file or has the new one.
 */
internal fun saveWhole(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.path + ".tmp")
    FileOutputStream(tmp).use { out ->
        out.write(text.toByteArray(Charsets.UTF_8))
        out.fd.sync()
    }
    if (!tmp.renameTo(file)) {
        tmp.delete()
        throw IOException("couldn't save it in the app's folder")
    }
}
