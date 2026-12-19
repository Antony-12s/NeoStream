package com.neostream.app.runtime

import java.io.File
import java.security.MessageDigest

/**
 * P1-5: writes a runtime file only when its SHA-256 differs from what is already on disk.
 * Skipping identical rewrites shortens cold start (no `.xpi` re-zip / `user.js` rewrite on every
 * launch), saves flash writes, and keeps file mtimes stable so Firefox does not re-scan the
 * unchanged extension.
 */
object HashedFileWriter {

    /** Running totals for the current process (diagnostics / logcat only). */
    @Volatile
    var writtenCount: Int = 0
        private set

    @Volatile
    var skippedCount: Int = 0
        private set

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = sha256(bytes).joinToString("") { "%02x".format(it) }

    /** @return true if the file was (re)written, false if the existing content was identical. */
    fun writeIfChanged(file: File, bytes: ByteArray): Boolean {
        if (file.isFile && file.length() == bytes.size.toLong()) {
            val existing = runCatching { file.readBytes() }.getOrNull()
            if (existing != null && sha256(existing).contentEquals(sha256(bytes))) {
                skippedCount++
                return false
            }
        }
        file.parentFile?.mkdirs()
        // Write to a sibling temp file and rename, so a crash never leaves a half-written file.
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
        writtenCount++
        return true
    }

    fun writeTextIfChanged(file: File, text: String): Boolean =
        writeIfChanged(file, text.toByteArray(Charsets.UTF_8))
}
