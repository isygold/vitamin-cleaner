package com.isygold.vitamincleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateVersionTest {

    @Test
    fun comparesReleaseTagsAgainstVersionName() {
        assertTrue(isNewerVersion("v1.4.0", "1.3.1"))
        assertFalse(isNewerVersion("v1.3.1", "1.3.1"))
        assertFalse(isNewerVersion("v1.3.0", "1.3.1"))
        assertTrue(isNewerVersion("v1.10.0", "1.9.9"))
        assertTrue(isNewerVersion("v2.0.0", "1.99.99"))
        assertFalse(isNewerVersion("v1.4", "1.4.0"))
        assertTrue(isNewerVersion("1.4.1-beta", "1.4.0"))
    }

    @Test
    fun parsesSha256AssetContents() {
        val hash = "ABCDEF0123456789abcdef0123456789ABCDEF0123456789abcdef0123456789"
        assertEquals(hash.lowercase(), parseSha256("$hash  vitamin-cleaner-1.4.0.apk\n"))
        assertEquals(hash.lowercase(), parseSha256("$hash\n"))
        assertEquals(hash.lowercase(), parseSha256("  $hash\tvitamin-cleaner.apk\r\n"))
    }
}
