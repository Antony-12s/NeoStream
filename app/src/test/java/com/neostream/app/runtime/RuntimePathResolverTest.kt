package com.neostream.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RuntimePathResolverTest {

    @Test
    fun user11GeelyEx5DynamicRemappingWorksWithoutHardcoding() {
        val resolver = RuntimePathResolver(
            filesDir = File("/data/user/11/com.neostream.app/files"),
            nativeLibraryDir = File("/data/app/~~abc==/com.neostream.app-xyz/lib/arm64")
        )

        assertEquals(11, resolver.detectedUserId)
        assertEquals("User 11 (Geely EX5)", resolver.userProfileLabel)
        assertEquals(
            "/data/user/11/com.neostream.app/files/micro_runtime",
            resolver.runtimeRoot.path.replace('\\', '/')
        )
        assertEquals(
            "/data/user/11/com.neostream.app/files/micro_runtime/etc/resolv.conf",
            resolver.remapLinuxPath("/etc/resolv.conf")
        )
        assertEquals(
            "/data/user/11/com.neostream.app/files/micro_runtime/etc/fonts/fonts.conf",
            resolver.remapLinuxPath("/etc/fonts/fonts.conf")
        )
        assertEquals(
            "/data/user/11/com.neostream.app/files/micro_runtime/dev/shm/neostream_fb0.shm",
            resolver.remapLinuxPath("/dev/shm/neostream_fb0.shm")
        )
        assertEquals(
            "/data/user/11/com.neostream.app/files/micro_runtime/tmp/neostream_input.sock",
            resolver.remapLinuxPath("/tmp/neostream_input.sock")
        )

        // Idempotency: already-remapped path must not be double-prefixed
        val alreadyRemapped = "/data/user/11/com.neostream.app/files/micro_runtime/etc/hosts"
        assertEquals(alreadyRemapped, resolver.remapLinuxPath(alreadyRemapped))

        // Kernel paths remain untouched
        assertEquals("/proc/self/exe", resolver.remapLinuxPath("/proc/self/exe"))

        // AF_UNIX sun_path must fit within Linux UNIX_PATH_MAX (107 bytes)
        assertTrue(resolver.isInputSocketPathWithinUnixLimit())
    }

    @Test
    fun user10WorkProfileAndEnvironmentVariablesPropagateSandboxDisable() {
        val resolver = RuntimePathResolver(
            filesDir = File("/data/user/10/com.neostream.app/files"),
            nativeLibraryDir = File("/data/app/com.neostream.app/lib/arm64")
        )

        assertEquals(10, resolver.detectedUserId)
        assertEquals("User 10 (Work Profile)", resolver.userProfileLabel)

        val env = resolver.buildProcessEnvironment(1920, 1080, 125)
        assertEquals("/data/user/10/com.neostream.app/files/micro_runtime", env["NEOSTREAM_ROOT"])
        assertEquals("1", env["MOZ_DISABLE_CONTENT_SANDBOX"])
        assertEquals("1", env["MOZ_DISABLE_GMP_SANDBOX"])
        assertEquals("1", env["MOZ_DISABLE_RDD_SANDBOX"])
        assertTrue(env["LD_PRELOAD"]!!.endsWith("libneostream_shim.so"))
        assertEquals("1920x1080", env["NEOSTREAM_VIEWPORT"])
        assertEquals("125", env["NEOSTREAM_UI_SCALE"])
    }

    @Test
    fun sourceCodeComplianceGuardForbidsBannedApisAndHardcodedUserPaths() {
        val srcRoot = listOf(
            File("src/main/java"),
            File("app/src/main/java")
        ).firstOrNull { it.exists() }
            ?: error("Could not locate app/src/main/java for compliance scan")

        val ktFiles = srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("Expected Kotlin source files", ktFiles.isNotEmpty())

        for (file in ktFiles) {
            val codeWithoutComments = file.readLines()
                .filterNot { line ->
                    val trimmed = line.trim()
                    trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")
                }
                .joinToString("\n")

            assertFalse("Forbidden MediaDrm in ${file.name}", codeWithoutComments.contains("android.media.MediaDrm"))
            assertFalse("Forbidden FLAG_SECURE in ${file.name}", codeWithoutComments.contains("FLAG_SECURE"))
            assertFalse("Forbidden Presentation API in ${file.name}", codeWithoutComments.contains("android.app.Presentation"))
            assertFalse("Forbidden hardcoded /data/data/ in ${file.name}", codeWithoutComments.contains("/data/data/"))
            assertFalse("Forbidden hardcoded /data/user/0/ in ${file.name}", codeWithoutComments.contains("/data/user/0/"))
            assertFalse("Forbidden su invocation in ${file.name}", codeWithoutComments.contains("Runtime.getRuntime().exec(\"su"))
        }
    }
}
