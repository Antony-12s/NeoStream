package com.neostream.app.runtime

import android.content.Context
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

data class ExtractionResult(
    val entriesExtracted: Int,
    val durationMs: Long,
    val alreadyInstalled: Boolean
)

/**
 * Streams `assets/neostream_micro_runtime_arm64.tar.xz` directly into `$NEOSTREAM_ROOT`
 * with zero intermediate disk copy, preserving Unix executable permissions and symlinks
 * cleanly in Non-Root Android user-space across User 0, User 10, and User 11.
 */
object MicroRuntimeExtractor {

    private const val BUFFER_SIZE = 64 * 1024

    fun readBundledManifest(context: Context): JSONObject? {
        return try {
            context.assets.open("micro_runtime/runtime_manifest.json").bufferedReader().use {
                JSONObject(it.readText())
            }
        } catch (_: Exception) {
            null
        }
    }

    fun resolveArchiveAssetPath(context: Context, manifest: JSONObject?): String? {
        val candidates = buildList {
            manifest?.optString("archiveAssetPath")?.takeIf { it.isNotBlank() }?.let { add(it) }
            manifest?.optString("archiveName")?.takeIf { it.isNotBlank() }?.let { add(it) }
            add("neostream_micro_runtime_arm64.tar.xz")
            add("micro_runtime/neostream_micro_runtime_arm64.tar.xz")
        }.distinct()

        for (candidate in candidates) {
            val exists = runCatching {
                context.assets.open(candidate).use { true }
            }.getOrDefault(false)
            if (exists) return candidate
        }
        return null
    }

    fun isExtractedAndUpToDate(context: Context, resolver: RuntimePathResolver): Boolean {
        val manifest = readBundledManifest(context) ?: return false
        if (manifest.optString("mode") != "production") return false
        if (!resolver.firefoxBinaryFile.isFile || !resolver.widevineCdmFile.isFile || !resolver.xvfbBinaryFile.isFile) {
            return false
        }
        val marker = resolver.installedMarkerFile
        if (!marker.isFile) return false
        val installed = runCatching { JSONObject(marker.readText()) }.getOrNull() ?: return false
        val expectedSha = manifest.optString("sha256", "")
        val expectedSchema = manifest.optInt("schemaVersion", 0)
        return installed.optString("sha256", "") == expectedSha &&
            installed.optInt("schemaVersion", -1) == expectedSchema
    }

    fun readLastExtractionDurationMs(resolver: RuntimePathResolver): Long {
        val marker = resolver.installedMarkerFile
        if (!marker.isFile) return 0L
        return runCatching { JSONObject(marker.readText()).optLong("extractionDurationMs", 0L) }.getOrDefault(0L)
    }

    fun ensureExtracted(
        context: Context,
        resolver: RuntimePathResolver,
        onProgress: ((percent: Int, entries: Int, currentName: String) -> Unit)? = null
    ): ExtractionResult {
        if (isExtractedAndUpToDate(context, resolver)) {
            return ExtractionResult(
                entriesExtracted = 0,
                durationMs = readLastExtractionDurationMs(resolver),
                alreadyInstalled = true
            )
        }

        val manifest = readBundledManifest(context)
            ?: throw IOException("Missing runtime_manifest.json in APK assets")
        val assetPath = resolveArchiveAssetPath(context, manifest)
            ?: throw IOException("Missing neostream_micro_runtime_arm64.tar.xz in APK assets")

        val expectedEntries = (manifest.optInt("fileCount", 500) + manifest.optInt("symlinkCount", 200))
            .coerceAtLeast(100)

        val startMs = System.currentTimeMillis()
        resolver.ensureRuntimeDirectories()

        val extractedCount = context.assets.open(assetPath).use { assetStream ->
            extractTarXzStream(assetStream, resolver.runtimeRoot) { count, name ->
                val pct = ((count * 98) / expectedEntries).coerceIn(1, 98)
                onProgress?.invoke(pct, count, name)
            }
        }

        ensureCriticalExecutables(resolver)
        val elapsedMs = System.currentTimeMillis() - startMs

        val markerObj = JSONObject().apply {
            put("schemaVersion", manifest.optInt("schemaVersion", 2))
            put("sha256", manifest.optString("sha256", ""))
            put("archiveName", manifest.optString("archiveName", "neostream_micro_runtime_arm64.tar.xz"))
            put("entriesExtracted", extractedCount)
            put("extractionDurationMs", elapsedMs)
            put("installedAtMs", System.currentTimeMillis())
        }
        resolver.installedMarkerFile.writeText(markerObj.toString(2))
        onProgress?.invoke(100, extractedCount, "ready")

        return ExtractionResult(
            entriesExtracted = extractedCount,
            durationMs = elapsedMs,
            alreadyInstalled = false
        )
    }

    fun extractTarXzStream(
        inputStream: InputStream,
        destDir: File,
        onProgress: ((entriesExtracted: Int, currentName: String) -> Unit)? = null
    ): Int {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("Failed to create destination directory: ${destDir.absolutePath}")
        }
        val canonicalDest = destDir.canonicalPath
        val canonicalPrefix =
            if (canonicalDest.endsWith(File.separator)) canonicalDest else canonicalDest + File.separator
        val deferredHardLinks = mutableListOf<Pair<File, File>>()
        var count = 0

        BufferedInputStream(inputStream, BUFFER_SIZE).use { bis ->
            XZInputStream(bis).use { xzis ->
                TarArchiveInputStream(xzis).use { tais ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var entry: TarArchiveEntry? = tais.nextEntry
                    while (entry != null) {
                        val rawName = entry.name.trimStart('/').removePrefix("./")
                        if (rawName.isNotEmpty() && rawName != ".") {
                            val outFile = File(destDir, rawName)
                            val canonicalOut = normalizePath(destDir, rawName)
                            if (canonicalOut != canonicalDest && !canonicalOut.startsWith(canonicalPrefix)) {
                                throw IOException("Blocked tar path traversal entry: ${entry.name}")
                            }

                            if (entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO) {
                                entry = tais.nextEntry
                                continue
                            }

                            when {
                                entry.isDirectory -> {
                                    if (!outFile.exists()) outFile.mkdirs()
                                }

                                entry.isSymbolicLink -> {
                                    outFile.parentFile?.mkdirs()
                                    deleteIfExistsNoFollow(outFile)
                                    createSymlinkSafe(entry.linkName, outFile)
                                }

                                entry.isLink -> {
                                    outFile.parentFile?.mkdirs()
                                    val targetRel = entry.linkName.trimStart('/').removePrefix("./")
                                    deferredHardLinks.add(outFile to File(destDir, targetRel))
                                }

                                entry.isFile -> {
                                    outFile.parentFile?.mkdirs()
                                    deleteIfExistsNoFollow(outFile)
                                    FileOutputStream(outFile).use { fos ->
                                        var read = tais.read(buffer)
                                        while (read != -1) {
                                            fos.write(buffer, 0, read)
                                            read = tais.read(buffer)
                                        }
                                    }
                                    val mode = entry.mode and 0x0FFF
                                    applyFileModeSafe(outFile, mode)
                                }
                            }

                            count++
                            if (count % 40 == 0) {
                                onProgress?.invoke(count, rawName)
                            }
                        }
                        entry = tais.nextEntry
                    }
                }
            }
        }

        for ((linkFile, targetFile) in deferredHardLinks) {
            runCatching {
                deleteIfExistsNoFollow(linkFile)
                if (targetFile.isFile) {
                    targetFile.copyTo(linkFile, overwrite = true)
                    linkFile.setExecutable(targetFile.canExecute(), false)
                }
            }
        }
        return count
    }

    private fun ensureCriticalExecutables(resolver: RuntimePathResolver) {
        listOf(
            resolver.extractedLdSoFile,
            resolver.firefoxBinaryFile,
            File(resolver.runtimeRoot, "usr/lib/firefox-esr/plugin-container"),
            resolver.widevineCdmFile,
            resolver.xvfbBinaryFile,
            resolver.pulseAudioBinaryFile,
            resolver.dbusDaemonBinaryFile,
            File(resolver.runtimeRoot, "usr/bin/xkbcomp"),
            File(resolver.runtimeRoot, "bin/sh")
        ).forEach { file ->
            if (file.isFile) {
                runCatching { Os.chmod(file.absolutePath, 0x1ED) } // 0755
                file.setExecutable(true, false)
            }
        }
    }

    private fun createSymlinkSafe(linkTarget: String, linkFile: File) {
        try {
            Os.symlink(linkTarget, linkFile.absolutePath)
        } catch (_: Throwable) {
        }
        if (!Files.exists(linkFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            runCatching {
                Files.createSymbolicLink(linkFile.toPath(), Paths.get(linkTarget))
            }
        }
    }

    private fun applyFileModeSafe(outFile: File, mode: Int) {
        if (mode == 0) return
        val safeMode = mode or 0x180 // owner rw
        var applied = false
        try {
            Os.chmod(outFile.absolutePath, safeMode)
            applied = true
        } catch (_: Throwable) {
        }
        val isExec = (mode and 0x49) != 0
        if (!applied || isExec) {
            outFile.setExecutable(isExec, false)
        }
    }

    private fun deleteIfExistsNoFollow(file: File) {
        try {
            Os.remove(file.absolutePath)
        } catch (_: Throwable) {
            runCatching { Files.deleteIfExists(file.toPath()) }
            if (file.exists()) file.delete()
        }
    }

    private fun normalizePath(baseDir: File, relativePath: String): String {
        val parts = mutableListOf<String>()
        for (segment in relativePath.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex) else return ""
                else -> parts.add(segment)
            }
        }
        return File(baseDir.canonicalPath, parts.joinToString(File.separator)).path
    }
}
