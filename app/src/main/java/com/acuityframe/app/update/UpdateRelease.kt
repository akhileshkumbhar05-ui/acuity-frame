package com.acuityframe.app.update

internal data class UpdateRelease(val versionCode: Long, val bytes: Long, val sha256: String) {
    init {
        require(versionCode in 1L..2_100_000_000L)
        require(bytes in 1L..100L * 1024 * 1024)
        require(HASH.matches(sha256))
    }

    fun isNewerThan(installedVersion: Long): Boolean = versionCode > installedVersion

    val apkUrl: String
        get() = "$FEED_URL/android-$versionCode/acuity-frame.apk"

    companion object {
        private val HASH = Regex("[0-9a-f]{64}")
        private const val FEED_URL = "https://raw.githubusercontent.com/akhileshkumbhar05-ui/acuity-frame"
        const val MANIFEST_URL = "$FEED_URL/android-updates/acuity-frame-update.json"
    }
}
