package com.neostream.app.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemVerTest {

    @Test
    fun parsesWithAndWithoutPrefix() {
        assertEquals(SemVer(1, 0, 1), SemVer.parse("v1.0.1"))
        assertEquals(SemVer(1, 0, 0), SemVer.parse("1.0.0"))
        assertEquals(SemVer(1, 2, 0), SemVer.parse("V1.2"))
        assertEquals(SemVer(2, 3, 4), SemVer.parse("NeoStream-v2.3.4.apk"))
        assertNull(SemVer.parse("latest"))
        assertNull(SemVer.parse(null))
    }

    @Test
    fun comparesNumericallyNotLexically() {
        assertTrue(SemVer.isNewer("v1.0.1", "1.0.0"))
        assertTrue(SemVer.isNewer("v1.0.10", "v1.0.9"))
        assertTrue(SemVer.isNewer("v2.0.0", "1.99.99"))
        assertFalse(SemVer.isNewer("v1.0.0", "1.0.0"))
        assertFalse(SemVer.isNewer("v0.9.9", "1.0.0"))
        assertFalse(SemVer.isNewer("garbage", "1.0.0"))
    }
}
