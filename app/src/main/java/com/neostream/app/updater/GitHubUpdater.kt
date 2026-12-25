package com.neostream.app.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.neostream.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext

/** Thrown with a Thai, user-facing message. */
class UpdateException(message: String) : Exception(message)

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val size: Long,
    /** Lower-case hex SHA-256 from the GitHub API `digest` field, if present. */
    val apiSha256: String?
)

data class ReleaseInfo(
    val tag: String,
    val version: SemVer,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val apk: ReleaseAsset,
    /** Optional sibling "<apk>.sha256" asset. */
    val sha256Asset: ReleaseAsset?
)

sealed class CheckOutcome {
    data class UpdateAvailable(val info: ReleaseInfo) : CheckOutcome()
    data class UpToDate(val latestTag: String) : CheckOutcome()
    /** HTTP 404: repository has no published release yet. */
    object NoRelease : CheckOutcome()
    data class NoApkAsset(val tag: String) : CheckOutcome()
    data class Failed(val message: String) : CheckOutcome()
}

/**
 * GitHub Releases updater. Uses plain HTTPS (443) via [HttpsURLConnection] from the app process
 * only; it never touches the Micro-Runtime (AF_UNIX, Zero-TCP) data paths.
 * All network/disk functions are blocking or suspend on [Dispatchers.IO]: never call on main.
 */
object GitHubUpdater {

    private const val TAG = "NeoStreamUpdater"
    const val TARGET_PACKAGE = "com.neostream.app"
    const val UPDATES_DIR = "updates"
    const val APK_MIME = "application/vnd.android.package-archive"

    private const val MB = 1024L * 1024L
    private const val MIN_FREE_BYTES = 400L * MB
    private const val EXTRA_HEADROOM_BYTES = 150L * MB
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_SIZE = 64 * 1024

    private val APK_STRICT = Regex("""^(?:LumaPlay|NeoStream)-v\d+\.\d+\.\d+\.apk$""", RegexOption.IGNORE_CASE)
    private val APK_LOOSE = Regex("""^(?:LumaPlay|NeoStream)-v.*\.apk$""", RegexOption.IGNORE_CASE)
    private val HEX64 = Regex("""(?<![0-9a-fA-F])[0-9a-fA-F]{64}(?![0-9a-fA-F])""")

    val latestReleaseUrl: String
        get() = "https://api.github.com/repos/${BuildConfig.UPDATE_GITHUB_REPO}/releases/latest"

    private val userAgent: String
        get() = "LumaPlay-Android/${BuildConfig.VERSION_NAME}"

    // ------------------------------------------------------------------ check

    fun checkLatest(currentVersionName: String = BuildConfig.VERSION_NAME): CheckOutcome {
        var conn: HttpsURLConnection? = null
        return try {
            conn = openConnection(latestReleaseUrl, json = true)
            val code = conn.responseCode
            Log.i(TAG, "GET $latestReleaseUrl -> HTTP $code")
            when (code) {
                HttpURLConnection.HTTP_OK -> {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    parseRelease(JSONObject(body), currentVersionName)
                }
                HttpURLConnection.HTTP_NOT_FOUND -> CheckOutcome.NoRelease
                HttpURLConnection.HTTP_FORBIDDEN, 429 -> {
                    val remaining = conn.getHeaderField("X-RateLimit-Remaining")
                    if (remaining == "0" || code == 429) {
                        CheckOutcome.Failed("GitHub จำกัดจำนวนการตรวจชั่วคราว กรุณาลองใหม่ภายหลัง")
                    } else {
                        CheckOutcome.Failed("GitHub ปฏิเสธคำขอ (HTTP $code)")
                    }
                }
                else -> CheckOutcome.Failed("GitHub ตอบกลับผิดปกติ (HTTP $code)")
            }
        } catch (e: UnknownHostException) {
            CheckOutcome.Failed("ไม่มีการเชื่อมต่ออินเทอร์เน็ต")
        } catch (e: SocketTimeoutException) {
            CheckOutcome.Failed("เชื่อมต่อ GitHub ช้าเกินไป กรุณาลองใหม่")
        } catch (e: Exception) {
            Log.w(TAG, "checkLatest failed", e)
            CheckOutcome.Failed("ตรวจหาอัปเดตไม่สำเร็จ (${e.javaClass.simpleName})")
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseRelease(json: JSONObject, currentVersionName: String): CheckOutcome {
        val tag = json.optString("tag_name").ifBlank { json.optString("name") }
        val assets = json.optJSONArray("assets")
        val list = buildList {
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val digest = a.optString("digest").takeIf { it.startsWith("sha256:", ignoreCase = true) }
                    ?.substringAfter(':')?.lowercase(Locale.US)?.takeIf { it.length == 64 }
                add(
                    ReleaseAsset(
                        name = a.optString("name"),
                        downloadUrl = a.optString("browser_download_url"),
                        size = a.optLong("size", -1L),
                        apiSha256 = digest
                    )
                )
            }
        }
        val apk = list.firstOrNull { APK_STRICT.matches(it.name) }
            ?: list.firstOrNull { APK_LOOSE.matches(it.name) && !it.name.contains("-debug", true) }
        val version = SemVer.parse(tag) ?: apk?.let { SemVer.parse(it.name) }
        val current = SemVer.parse(currentVersionName)
        if (version == null || current == null) {
            return CheckOutcome.Failed("อ่านเลขเวอร์ชันจาก release ไม่ได้ ($tag)")
        }
        if (version <= current) return CheckOutcome.UpToDate(tag.ifBlank { "v$version" })
        if (apk == null || apk.downloadUrl.isBlank()) return CheckOutcome.NoApkAsset(tag)
        val shaAsset = list.firstOrNull { it.name.equals("${apk.name}.sha256", ignoreCase = true) }
        return CheckOutcome.UpdateAvailable(
            ReleaseInfo(
                tag = tag,
                version = version,
                title = json.optString("name").ifBlank { tag },
                notes = json.optString("body").trim(),
                htmlUrl = json.optString("html_url"),
                apk = apk,
                sha256Asset = shaAsset
            )
        )
    }

    // ------------------------------------------------------------------ storage

    fun updatesDir(context: Context): File = File(context.cacheDir, UPDATES_DIR)

    /** Deletes leftover update APKs / partial downloads (~137 MB each) from cacheDir/updates. */
    fun purgeStaleDownloads(context: Context): Int {
        val dir = updatesDir(context)
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".apk", true) || f.name.endsWith(".part", true))) {
                if (f.delete()) removed++
            }
        }
        if (removed > 0) Log.i(TAG, "Purged $removed stale update file(s) from ${dir.absolutePath}")
        return removed
    }

    fun requiredFreeBytes(apkSize: Long): Long =
        maxOf(MIN_FREE_BYTES, apkSize.coerceAtLeast(0L) * 2 + EXTRA_HEADROOM_BYTES)

    /** Free bytes on the partition holding cacheDir (/data on Android). */
    fun freeBytes(context: Context): Long =
        runCatching { StatFs(context.cacheDir.absolutePath).availableBytes }.getOrDefault(-1L)

    fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / MB.toDouble())

    // ------------------------------------------------------------------ download

    /**
     * Streams the APK into cacheDir/updates/LumaPlay-v<target>.apk with progress, then verifies
     * size + SHA-256 + package. Cancellation (coroutine cancel) deletes the partial file.
     */
    suspend fun downloadAndVerify(
        context: Context,
        info: ReleaseInfo,
        onProgress: (done: Long, total: Long) -> Unit,
        onVerifying: () -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = updatesDir(context).apply { mkdirs() }
        val free = freeBytes(context)
        val required = requiredFreeBytes(info.apk.size)
        if (free in 0 until required) {
            throw UpdateException(
                "พื้นที่ว่างในเครื่อง (/data) ไม่พอสำหรับอัปเดต\n" +
                    "เหลือว่าง: ${formatMb(free)}\nต้องการอย่างน้อย: ${formatMb(required)}\n" +
                    "กรุณาลบไฟล์หรือแอปที่ไม่ใช้ แล้วลองใหม่"
            )
        }
        val target = File(dir, "LumaPlay-v${info.version}.apk")
        val part = File(dir, target.name + ".part")
        target.delete(); part.delete()

        var conn: HttpsURLConnection? = null
        try {
            val c = openConnection(info.apk.downloadUrl, json = false)
            conn = c
            // Cancel -> disconnect, so a blocked read() aborts immediately.
            val handle = coroutineContext[kotlinx.coroutines.Job]
                ?.invokeOnCompletion { runCatching { c.disconnect() } }
            try {
                val code = c.responseCode
                if (code != HttpURLConnection.HTTP_OK) throw UpdateException("ดาวน์โหลดไม่สำเร็จ (HTTP $code)")
                val total = c.contentLengthLong.takeIf { it > 0 } ?: info.apk.size
                val digest = MessageDigest.getInstance("SHA-256")
                var done = 0L
                var lastEmit = 0L
                c.inputStream.use { input ->
                    part.outputStream().buffered(BUFFER_SIZE).use { out ->
                        val buf = ByteArray(BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L) {
                                lastEmit = now
                                onProgress(done, total)
                            }
                        }
                    }
                }
                onProgress(done, total)
                coroutineContext.ensureActive()
                onVerifying()

                if (info.apk.size > 0 && done != info.apk.size) {
                    throw UpdateException("ขนาดไฟล์ไม่ตรง (ได้ ${formatMb(done)} / ควรเป็น ${formatMb(info.apk.size)})")
                }
                val actualSha = digest.digest().toHex()
                val expectedSha = info.apk.apiSha256 ?: info.sha256Asset?.let { fetchSha256(it) }
                if (expectedSha != null && !expectedSha.equals(actualSha, ignoreCase = true)) {
                    throw UpdateException("ตรวจสอบ SHA-256 ไม่ผ่าน ไฟล์อาจเสียหายระหว่างดาวน์โหลด")
                }
                Log.i(TAG, "Downloaded ${part.length()} bytes sha256=$actualSha expected=${expectedSha ?: "(none)"}")
                if (!part.renameTo(target)) throw UpdateException("บันทึกไฟล์อัปเดตไม่สำเร็จ")
                verifyArchive(context, target)
                target
            } finally {
                handle?.dispose()
            }
        } catch (t: Throwable) {
            part.delete(); target.delete()
            when (t) {
                is UpdateException, is kotlinx.coroutines.CancellationException -> throw t
                is UnknownHostException -> throw UpdateException("การเชื่อมต่ออินเทอร์เน็ตขาดหาย")
                is SocketTimeoutException -> throw UpdateException("ดาวน์โหลดหยุดชะงัก (หมดเวลา) กรุณาลองใหม่")
                is IOException -> {
                    coroutineContext.ensureActive()
                    throw UpdateException("ดาวน์โหลดล้มเหลว: ${t.message ?: t.javaClass.simpleName}")
                }
                else -> throw UpdateException("เกิดข้อผิดพลาด: ${t.javaClass.simpleName}")
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchSha256(asset: ReleaseAsset): String? {
        var conn: HttpsURLConnection? = null
        return try {
            conn = openConnection(asset.downloadUrl, json = false)
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val text = conn.inputStream.bufferedReader().use { it.readText().take(4096) }
            HEX64.find(text)?.value?.lowercase(Locale.US)
        } catch (e: Exception) {
            Log.w(TAG, "fetchSha256 failed", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ------------------------------------------------------------------ archive checks

    /** packageName, versionCode and (when readable) signing certificate must match this app. */
    @Suppress("DEPRECATION")
    fun verifyArchive(context: Context, apk: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw UpdateException("ไฟล์ APK เสียหาย (อ่านข้อมูลแพ็กเกจไม่ได้)")
        if (archive.packageName != TARGET_PACKAGE) {
            throw UpdateException("ไฟล์นี้ไม่ใช่ LumaPlay (${archive.packageName})")
        }
        val newCode = PackageInfoCompat.getLongVersionCode(archive)
        if (newCode <= BuildConfig.VERSION_CODE.toLong()) {
            throw UpdateException("versionCode ของไฟล์ใหม่ ($newCode) ไม่ได้ใหม่กว่าเครื่องนี้ (${BuildConfig.VERSION_CODE})")
        }
        val newCerts = signerDigests(archive)
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
        val oldCerts = installed?.let { signerDigests(it) }.orEmpty()
        if (newCerts.isNotEmpty() && oldCerts.isNotEmpty() && newCerts != oldCerts) {
            throw UpdateException(
                "ลายเซ็นของไฟล์ใหม่ไม่ตรงกับแอปที่ติดตั้งอยู่ (เช่น ตัว debug กับ release)\n" +
                    "ระบบ Android จะไม่ยอมติดตั้งทับ ต้องติดตั้งตัว release ด้วยมือหนึ่งครั้ง"
            )
        }
        Log.i(TAG, "Archive OK: ${archive.packageName} versionCode=$newCode signer=${newCerts.firstOrNull()?.take(16)}")
    }

    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { si ->
                if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
            }
        } else {
            info.signatures
        }
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.orEmpty().mapNotNull { it?.toByteArray() }.map { md.digest(it).toHex() }.toSet()
    }

    // ------------------------------------------------------------------ http

    private fun openConnection(url: String, json: Boolean): HttpsURLConnection {
        val c = URL(url).openConnection() as? HttpsURLConnection
            ?: throw UpdateException("อนุญาตเฉพาะ HTTPS เท่านั้น")
        c.connectTimeout = CONNECT_TIMEOUT_MS
        c.readTimeout = READ_TIMEOUT_MS
        c.instanceFollowRedirects = true
        c.useCaches = false
        c.setRequestProperty("User-Agent", userAgent)
        c.setRequestProperty("Accept", if (json) "application/vnd.github+json" else "application/octet-stream")
        if (json) c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        return c
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
