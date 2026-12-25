package com.neostream.app.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProductionMicroRuntimeTest {

    @Test fun bundledBrowserFonts() {
        val folder = File(resolveAppMainDir(),"assets/luma_fonts")
        for (name in listOf("notosansthai","inter")) {
            assertTrue(File(folder,"$name.ttf").length() > 100000)
            assertTrue(File(folder,"$name-OFL.txt").readText().contains("SIL OPEN FONT LICENSE"))
        }
        val css = FirefoxProfileConfigBuilder.buildUserContentCss()
        assertTrue(css.contains("Noto Sans Thai"))
        assertTrue(css.contains("Inter"))
        assertFalse(css.contains("::cue"))
        assertTrue(css.contains("icon"))
        assertTrue(FirefoxProfileConfigBuilder.buildUserJs().contains("font.name.sans-serif.th"))
    }

    private fun resolveAppMainDir(): File {
        return listOf(File("src/main"), File("app/src/main")).firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main")
    }

    @Test
    fun productionManifestAndMicroRuntimeArchiveAreValidAndZeroPlaceholder() {
        val mainDir = resolveAppMainDir()
        val manifestFile = File(mainDir, "assets/micro_runtime/runtime_manifest.json")
        assertTrue("runtime_manifest.json must exist", manifestFile.isFile)

        val manifest = JSONObject(manifestFile.readText())
        assertEquals("production", manifest.getString("mode"))
        assertEquals("4.10.3112.0", manifest.getString("widevineVersion"))
        assertEquals("2.36", manifest.getString("glibcVersion"))
        assertEquals("neostream_micro_runtime_arm64.tar.xz", manifest.getString("archiveName"))
        assertEquals("neostream_micro_runtime_arm64.tar.xz", manifest.getString("archiveAssetPath"))
        assertTrue(manifest.getBoolean("zeroDebian"))
        assertTrue(manifest.getBoolean("zeroProot"))
        assertTrue(manifest.getBoolean("zeroXvnc"))
        assertTrue(manifest.getBoolean("zeroTcpMedia"))
        assertTrue(manifest.getBoolean("zeroFlagSecure"))

        val archiveFile = File(mainDir, "assets/neostream_micro_runtime_arm64.tar.xz")
        assertTrue("Production tar.xz archive must exist", archiveFile.isFile)
        assertEquals(manifest.getLong("archiveBytes"), archiveFile.length())
        assertTrue("Real archive must be > 50 MB", archiveFile.length() > 50L * 1024L * 1024L)
        assertTrue("Micro-Runtime archive must stay far smaller than DRMview (~311 MB)", archiveFile.length() < 200L * 1024L * 1024L)

        val placeholder = File(mainDir, "assets/micro_runtime/neostream-runtime-placeholder.tar.xz")
        assertFalse("Legacy placeholder archive must be removed", placeholder.exists())
    }

    @Test
    fun nativeArm64BinariesAndFourFullBleedLogosAreBundled() {
        val mainDir = resolveAppMainDir()
        val jniDir = File(mainDir, "jniLibs/arm64-v8a")
        for (soName in listOf("libneostream_shim.so", "libneostream_ld.so", "libneostream_x11bridge.so")) {
            val f = File(jniDir, soName)
            assertTrue("Missing ARM64 native binary: $soName", f.isFile && f.length() > 8_192L)
            val header = f.inputStream().use { ins -> ByteArray(4).also { ins.read(it) } }
            assertEquals(0x7F.toByte(), header[0])
            assertEquals('E'.code.toByte(), header[1])
            assertEquals('L'.code.toByte(), header[2])
            assertEquals('F'.code.toByte(), header[3])
        }

        val nodpiDir = File(mainDir, "res/drawable-nodpi")
        for (logo in listOf(
            "logo_card_netflix.png",
            "logo_card_disneyplus.png",
            "logo_card_hbomax.png",
            "logo_card_primevideo.png"
        )) {
            val f = File(nodpiDir, logo)
            assertTrue("Missing full-bleed logo PNG: $logo", f.isFile && f.length() > 1_024L)
        }
    }

    @Test
    fun launchCommandsAreStrictlyZeroProotAndZeroXvnc() {
        val resolver = RuntimePathResolver(
            filesDir = File("/data/user/11/com.neostream.app/files"),
            nativeLibraryDir = File("/data/app/com.neostream.app/lib/arm64")
        )
        val allCmds = listOf(
            resolver.buildXvfbCommand(1280, 720),
            resolver.buildPulseAudioCommand(),
            resolver.buildX11BridgeCommand(),
            resolver.buildLaunchCommand("https://www.netflix.com/browse", 1280, 720)
        ).flatten()

        assertTrue(allCmds.any { it.contains("Xvfb") })
        assertTrue(allCmds.any { it.contains("firefox-esr") })
        assertTrue(allCmds.any { it.contains("libneostream_x11bridge.so") })
        assertFalse("Must never invoke proot", allCmds.any { it.contains("proot", ignoreCase = true) })
        assertFalse("Must never invoke Xvnc", allCmds.any { it.contains("Xvnc", ignoreCase = true) })
        assertTrue(allCmds.contains("-nolisten") && allCmds.contains("tcp"))
    }

    @Test
    fun firefoxProfileBuilderConfiguresWidevine41031120AndZeroSandbox() {
        val userJs = FirefoxProfileConfigBuilder.buildUserJs()
        assertTrue(userJs.contains("""user_pref("media.eme.enabled", true);"""))
        assertTrue(userJs.contains("""user_pref("media.gmp-widevinecdm.abi", "aarch64-gcc3");"""))
        assertTrue(userJs.contains("""user_pref("media.gmp-widevinecdm.version", "4.10.3112.0");"""))
        assertTrue(userJs.contains("""user_pref("security.sandbox.gmp.sandbox-enabled", false);"""))
        assertTrue(userJs.contains("""user_pref("gfx.webrender.software", true);"""))

        val wvManifest = JSONObject(FirefoxProfileConfigBuilder.buildWidevineManifestJson())
        assertEquals("WidevineCdm", wvManifest.getString("name"))
        assertEquals("4.10.3112.0", wvManifest.getString("version"))
    }
}
