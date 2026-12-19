package com.neostream.app.runtime

import android.content.Context
import java.io.File

/**
 * 100% Dynamic Path Resolver for NeoStream Micro-Runtime.
 *
 * Strictly forbids hardcoding Android user data directories so that the same APK
 * executes seamlessly across:
 *   - Primary user (User 0)
 *   - Work Profile (User 10)
 *   - Geely EX5 automotive profile (User 11)
 */
class RuntimePathResolver(
    val filesDir: File,
    val nativeLibraryDir: File,
    private val guest: Boolean = false
) {
    companion object {
        const val UNIX_PATH_MAX_BYTES = 107
        const val DISPLAY_NUMBER = 99
        const val EXTENSION_ID = "neostream-enhancer@neostream.app"
        /**
         * Set only in the Xvfb environment: libneostream_shim.so turns the -fbdir "Xvfb_screen0"
         * file into a RAM-only memfd (no 30 fps framebuffer writes to /data flash).
         */
        const val ENV_XWD_MEMFD = "NEOSTREAM_XWD_MEMFD"
        private val USER_ID_REGEX = Regex("""[/\\]user[/\\](\d+)[/\\]""")

        private fun toPosixPath(file: File): String {
            val raw = if (File.separatorChar == '/') {
                file.absolutePath
            } else {
                file.path.replace('\\', '/')
            }
            return raw
        }

        fun fromContext(context: Context): RuntimePathResolver {
            return RuntimePathResolver(
                filesDir = context.filesDir,
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
                guest = Sessions.guest(context)
            )
        }
    }

    val runtimeRoot: File = File(filesDir, "micro_runtime")

    /**
     * SELinux/W^X-safe dynamic linker: prefers libneostream_ld.so in nativeLibraryDir
     * (apk_data_file, executable on Android 11-14+ Non-Root), with fallback to extracted ld.so.
     */
    val nativeLdSoFile: File = File(nativeLibraryDir, "libneostream_ld.so")
    val extractedLdSoFile: File = File(runtimeRoot, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1")
    val ldSoFile: File
        get() = if (nativeLdSoFile.isFile) nativeLdSoFile else extractedLdSoFile

    val shimSoFile: File = File(nativeLibraryDir, "libneostream_shim.so")
    /** Freestanding seccomp-compat interposer (setuid family -> no SIGSYS, keeps shim SIGSYS handler). */
    val secSoFile: File = File(nativeLibraryDir, "libneostream_sec.so")
    val x11BridgeFile: File = File(nativeLibraryDir, "libneostream_x11bridge.so")

    val firefoxBinaryFile: File = File(runtimeRoot, "usr/lib/firefox-esr/firefox-esr")
    val xvfbBinaryFile: File = File(runtimeRoot, "usr/bin/Xvfb")
    val pulseAudioBinaryFile: File = File(runtimeRoot, "usr/bin/pulseaudio")
    val pulseModulesDir: File = File(runtimeRoot, "usr/lib/pulse-16.1+dfsg1/modules")
    val dbusDaemonBinaryFile: File = File(runtimeRoot, "usr/bin/dbus-daemon")

    val widevineDir: File = File(runtimeRoot, "usr/lib/firefox-esr/gmp-widevinecdm/4.10.3112.0")
    val widevineCdmFile: File = File(widevineDir, "libwidevinecdm.so")

    val etcDir: File = File(runtimeRoot, "etc")
    val resolvConfFile: File = File(etcDir, "resolv.conf")
    val hostsFile: File = File(etcDir, "hosts")
    val procFakesDir: File = File(etcDir, "proc_fakes")
    val pulseConfigFile: File = File(etcDir, "pulse/neostream.pa")
    val fontsConfigDir: File = File(etcDir, "fonts")
    val fontsConfigFile: File = File(fontsConfigDir, "fonts.conf")
    val sslCertDir: File = File(etcDir, "ssl/certs")
    val sslCertFile: File = File(sslCertDir, "ca-certificates.crt")

    val tmpDir: File = File(runtimeRoot, "tmp")
    val x11UnixDir: File = File(tmpDir, ".X11-unix")
    val x11SocketFile: File = File(x11UnixDir, "X$DISPLAY_NUMBER")
    val xdgRuntimeDir: File = File(tmpDir, "xdg-runtime")
    val xdgCacheDir: File = File(tmpDir, if (guest) "visitor-cache" else "cache")
    val pulseRuntimeDir: File = File(tmpDir, "pulse-runtime")
    val pulseNativeSocketFile: File = File(pulseRuntimeDir, "native")
    val inputSocketFile: File = File(tmpDir, "neostream_input.sock")
    /** Served by the shim inside Xvfb: hands the RAM Xvfb_screen0 memfd to the bridge (SCM_RIGHTS). */
    val xwdFdSocketFile: File = File(tmpDir, "neostream_xwd.sock")
    val engineLogFile: File = File(tmpDir, "engine.log")

    val shmDir: File = File(runtimeRoot, "dev/shm")
    /** Legacy flash file only: the framebuffer now lives in the bridge's memfd "neostream_fb0" (RAM). */
    val shmFramebufferFile: File = File(shmDir, "neostream_fb0.shm")
    /** Legacy flash file only: Xvfb's screen is redirected to a memfd by the shim ([ENV_XWD_MEMFD]). */
    val xwdFramebufferFile: File = File(shmDir, "Xvfb_screen0")

    /** Framebuffer files older builds left on /data: removed at every engine start / stop. */
    val staleFlashFramebufferFiles: List<File>
        get() = listOf(shmFramebufferFile, xwdFramebufferFile)
    val shmAudioFile: File = File(shmDir, "neostream_audio.pcm")

    val homeDir: File = File(runtimeRoot, if (guest) "home/visitor" else "home/neostream")
    val profileDir: File = File(homeDir, "profile")
    val extensionsDir: File = File(profileDir, "extensions")
    val extensionXpiFile: File = File(extensionsDir, "$EXTENSION_ID.xpi")
    val installedMarkerFile: File = File(runtimeRoot, ".installed_manifest.json")

    val detectedUserId: Int
        get() {
            val match = USER_ID_REGEX.find(filesDir.path) ?: USER_ID_REGEX.find(filesDir.absolutePath)
            return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        }

    val userProfileLabel: String
        get() = when (detectedUserId) {
            11 -> "User 11 (Geely EX5)"
            10 -> "User 10 (Work Profile)"
            0 -> "User 0 (Primary)"
            else -> "User $detectedUserId"
        }

    val librarySearchPath: String
        get() = listOf(
            File(runtimeRoot, "usr/lib/aarch64-linux-gnu").absolutePath,
            File(runtimeRoot, "usr/lib/firefox-esr").absolutePath,
            File(runtimeRoot, "usr/lib/aarch64-linux-gnu/pulseaudio").absolutePath,
            pulseModulesDir.absolutePath,
            File(runtimeRoot, "usr/lib/aarch64-linux-gnu/nss").absolutePath,
            File(runtimeRoot, "lib/aarch64-linux-gnu").absolutePath
        ).joinToString(":")

    fun remapLinuxPath(linuxPath: String): String {
        if (!linuxPath.startsWith("/")) return linuxPath
        val rootAbs = toPosixPath(runtimeRoot).trimEnd('/')
        if (linuxPath == rootAbs || linuxPath.startsWith("$rootAbs/")) {
            return linuxPath
        }
        val remappable = listOf(
            "/etc/resolv.conf",
            "/etc/hosts",
            "/etc/fonts",
            "/etc/ssl",
            "/etc/ca-certificates",
            "/etc/nsswitch.conf",
            "/etc/localtime",
            "/etc/firefox",
            "/etc/firefox-esr",
            "/etc/X11",
            "/etc/pulse",
            "/etc/alsa",
            "/etc/gtk-3.0",
            "/etc/pango",
            "/etc/xdg",
            "/etc/machine-id",
            "/usr",
            "/lib64",
            "/lib",
            "/bin",
            "/sbin",
            "/tmp",
            "/dev/shm",
            "/var/cache",
            "/var/tmp",
            "/var/lib/dbus",
            "/run"
        )
        val shouldRemap = remappable.any { prefix ->
            linuxPath == prefix || linuxPath.startsWith("$prefix/")
        }
        return if (shouldRemap) "$rootAbs$linuxPath" else linuxPath
    }

    fun isInputSocketPathWithinUnixLimit(): Boolean {
        return inputSocketFile.absolutePath.toByteArray(Charsets.UTF_8).size <= UNIX_PATH_MAX_BYTES &&
            shmAudioFile.absolutePath.toByteArray(Charsets.UTF_8).size <= UNIX_PATH_MAX_BYTES &&
            x11SocketFile.absolutePath.toByteArray(Charsets.UTF_8).size <= UNIX_PATH_MAX_BYTES
    }

    fun buildProcessEnvironment(
        viewportWidth: Int,
        viewportHeight: Int,
        uiScalePercent: Int,
        selfExeOverride: File = firefoxBinaryFile
    ): Map<String, String> {
        val rootAbs = toPosixPath(runtimeRoot)
        val gdkPixbufCache = File(runtimeRoot, "usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/2.10.0/loaders.cache")
        val gtkImCache = File(runtimeRoot, "usr/lib/aarch64-linux-gnu/gtk-3.0/3.0.0/immodules.cache")
        return linkedMapOf(
            "NEOSTREAM_ROOT" to rootAbs,
            "NEOSTREAM_LD_SO" to toPosixPath(ldSoFile),
            "NEOSTREAM_LIB_PATH" to librarySearchPath,
            "NEOSTREAM_SHIM_SO" to toPosixPath(shimSoFile),
            "NEOSTREAM_SELF_EXE" to toPosixPath(selfExeOverride),
            "LD_PRELOAD" to (if (secSoFile.isFile) "${toPosixPath(secSoFile)}:${toPosixPath(shimSoFile)}" else toPosixPath(shimSoFile)),
            "GLIBC_TUNABLES" to "glibc.pthread.rseq=0",
            "PATH" to "${File(runtimeRoot, "usr/bin").absolutePath}:${File(runtimeRoot, "bin").absolutePath}",
            "DISPLAY" to ":$DISPLAY_NUMBER",
            "GDK_BACKEND" to "x11",
            "MOZ_ENABLE_WAYLAND" to "0",
            "MOZ_X11_EGL" to "0",
            "LIBGL_ALWAYS_SOFTWARE" to "1",
            "NO_AT_BRIDGE" to "1",
            "MOZ_DBUS_REMOTE" to "0",
            "MOZ_DISABLE_CONTENT_SANDBOX" to "1",
            "MOZ_DISABLE_GMP_SANDBOX" to "1",
            "MOZ_DISABLE_RDD_SANDBOX" to "1",
            "MOZ_DISABLE_UTILITY_SANDBOX" to "1",
            "MOZ_GMP_PATH" to widevineDir.absolutePath,
            "HOME" to homeDir.absolutePath,
            "USER" to "neostream",
            "TMPDIR" to tmpDir.absolutePath,
            "XDG_RUNTIME_DIR" to xdgRuntimeDir.absolutePath,
            "XDG_CACHE_HOME" to xdgCacheDir.absolutePath,
            "XDG_DATA_DIRS" to File(runtimeRoot, "usr/share").absolutePath,
            "XDG_CONFIG_DIRS" to File(runtimeRoot, "etc/xdg").absolutePath,
            "FONTCONFIG_PATH" to fontsConfigDir.absolutePath,
            "FONTCONFIG_FILE" to fontsConfigFile.absolutePath,
            "SSL_CERT_FILE" to sslCertFile.absolutePath,
            "SSL_CERT_DIR" to sslCertDir.absolutePath,
            "GDK_PIXBUF_MODULE_FILE" to gdkPixbufCache.absolutePath,
            "GTK_IM_MODULE_FILE" to gtkImCache.absolutePath,
            "GTK_DATA_PREFIX" to File(runtimeRoot, "usr").absolutePath,
            "GTK_EXE_PREFIX" to File(runtimeRoot, "usr").absolutePath,
            "GIO_MODULE_DIR" to File(runtimeRoot, "usr/lib/aarch64-linux-gnu/gio/modules").absolutePath,
            "XLOCALEDIR" to File(runtimeRoot, "usr/share/X11/locale").absolutePath,
            "XKB_CONFIG_ROOT" to File(runtimeRoot, "usr/share/X11/xkb").absolutePath,
            "PULSE_RUNTIME_PATH" to pulseRuntimeDir.absolutePath,
            "PULSE_SERVER" to "unix:${pulseNativeSocketFile.absolutePath}",
            "PULSE_DLPATH" to pulseModulesDir.absolutePath,
            "NEOSTREAM_SHM_FB" to shmFramebufferFile.absolutePath,
            "NEOSTREAM_XWD_FB" to xwdFramebufferFile.absolutePath,
            "NEOSTREAM_SHM_AUDIO" to shmAudioFile.absolutePath,
            "NEOSTREAM_INPUT_SOCK" to inputSocketFile.absolutePath,
            "NEOSTREAM_VIEWPORT" to "${viewportWidth}x${viewportHeight}",
            "NEOSTREAM_UI_SCALE" to uiScalePercent.toString()
        )
    }

    fun buildXvfbCommand(viewportWidth: Int, viewportHeight: Int): List<String> {
        return listOf(
            ldSoFile.absolutePath,
            "--argv0", "Xvfb",
            "--library-path", librarySearchPath,
            xvfbBinaryFile.absolutePath,
            ":$DISPLAY_NUMBER",
            "-screen", "0", "${viewportWidth}x${viewportHeight}x24",
            "-fbdir", shmDir.absolutePath,
            "-xkbdir", File(runtimeRoot, "usr/share/X11/xkb").absolutePath,
            "-nolisten", "tcp",
            "-noreset",
            "-dpi", "96",
            "-extension", "GLX"
        )
    }

    fun buildPulseAudioCommand(): List<String> {
        return listOf(
            ldSoFile.absolutePath,
            "--argv0", "pulseaudio",
            "--library-path", librarySearchPath,
            pulseAudioBinaryFile.absolutePath,
            "-n",
            "-F", pulseConfigFile.absolutePath,
            "-p", pulseModulesDir.absolutePath,
            "--exit-idle-time=-1",
            "--disallow-exit",
            "--no-cpu-limit",
            "--disable-shm=yes",
            "--log-target=stderr"
        )
    }

    fun buildX11BridgeCommand(): List<String> {
        return listOf(
            ldSoFile.absolutePath,
            "--argv0", "neostream_x11bridge",
            "--library-path", librarySearchPath,
            x11BridgeFile.absolutePath
        )
    }

    fun buildLaunchCommand(
        targetUrl: String,
        viewportWidth: Int = 1280,
        viewportHeight: Int = 720
    ): List<String> {
        return listOf(
            ldSoFile.absolutePath,
            "--argv0", "firefox-esr",
            "--library-path", librarySearchPath,
            firefoxBinaryFile.absolutePath,
            "--no-remote",
            "--profile",
            profileDir.absolutePath,
            "--kiosk",
            "--width", viewportWidth.toString(),
            "--height", viewportHeight.toString(),
            targetUrl
        )
    }

    fun ensureRuntimeDirectories() {
        listOf(
            runtimeRoot,
            etcDir,
            sslCertDir,
            fontsConfigDir,
            procFakesDir,
            File(etcDir, "pulse"),
            File(etcDir, "firefox/policies"),
            tmpDir,
            x11UnixDir,
            xdgRuntimeDir,
            xdgCacheDir,
            pulseRuntimeDir,
            shmDir,
            homeDir,
            profileDir,
            extensionsDir,
            File(runtimeRoot, "var/cache/fontconfig"),
            File(runtimeRoot, "var/tmp"),
            File(runtimeRoot, "run")
        ).forEach { dir ->
            if (!dir.exists()) dir.mkdirs()
        }
    }
}
