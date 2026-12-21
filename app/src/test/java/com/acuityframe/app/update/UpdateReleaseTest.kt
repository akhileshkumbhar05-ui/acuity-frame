package com.acuityframe.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateReleaseTest {
    private val hash = "a".repeat(64)

    @Test
    fun updateRequiresStrictlyNewerVersion() {
        val release = UpdateRelease(101, 1024, hash)
        assertTrue(release.isNewerThan(100))
        assertFalse(release.isNewerThan(101))
        assertFalse(release.isNewerThan(102))
        assertTrue(release.apkUrl.endsWith("/android-101/acuity-frame.apk"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedHash() {
        UpdateRelease(101, 1024, "not-a-sha256")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnboundedDownload() {
        UpdateRelease(101, 101L * 1024 * 1024, hash)
    }
}
