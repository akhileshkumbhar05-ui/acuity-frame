package com.acuityframe.app.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal class ReleaseClient(private val context: Context) {
    @Suppress("DEPRECATION")
    private val signingFlag = if (Build.VERSION.SDK_INT >= 28) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }

    @Suppress("DEPRECATION")
    private fun installedPackage(): PackageInfo =
        context.packageManager.getPackageInfo(context.packageName, signingFlag)

    fun latest(): UpdateRelease? {
        val manifest = get(UpdateRelease.MANIFEST_URL) { input ->
            val data = ByteArrayOutputStream()
            copy(input, limit = 4096) { bytes, count -> data.write(bytes, 0, count) }
            JSONObject(data.toString(Charsets.UTF_8.name()))
        } ?: return null
        val release = UpdateRelease(manifest.getLong("versionCode"), manifest.getLong("bytes"), manifest.getString("sha256"))
        return release.takeIf { it.isNewerThan(PackageInfoCompat.getLongVersionCode(installedPackage())) }
    }

    @Suppress("DEPRECATION")
    fun download(release: UpdateRelease): File {
        val directory = File(context.cacheDir, "updates")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create update cache")
        val apk = File.createTempFile("acuity-update-", ".apk", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = get(release.apkUrl) { input ->
                apk.outputStream().use { output ->
                    copy(input, limit = release.bytes) { data, count ->
                        digest.update(data, 0, count)
                        output.write(data, 0, count)
                    }
                }
            } ?: throw IOException("APK asset is missing")
            require(bytes == release.bytes && digest.digest().joinToString("") { "%02x".format(it) } == release.sha256) {
                "APK size or checksum did not match the release"
            }

            val installed = installedPackage()
            val candidate = requireNotNull(context.packageManager.getPackageArchiveInfo(apk.path, signingFlag))
            val candidateVersion = PackageInfoCompat.getLongVersionCode(candidate)
            require(candidate.packageName == context.packageName && candidateVersion == release.versionCode &&
                release.isNewerThan(PackageInfoCompat.getLongVersionCode(installed))
            ) { "APK package or version did not match the release" }
            val installedSigners = signers(installed)
            require(installedSigners.isNotEmpty() && signers(candidate) == installedSigners) {
                "APK signing certificate does not match the installed app"
            }
            return apk
        } catch (error: Exception) {
            apk.delete()
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo) = (
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        ).orEmpty().map { it.toCharsString() }.toSet()

    private fun <T> get(address: String, read: (InputStream) -> T): T? {
        var url = URL(address)
        repeat(6) {
            require(url.protocol == "https" && url.host in RELEASE_HOSTS && url.userInfo == null &&
                (url.port == -1 || url.port == 443)
            ) { "Unexpected update server" }
            val connection = (url.openConnection() as HttpsURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 20_000
            }
            try {
                when (val response = connection.responseCode) {
                    200 -> return connection.inputStream.use(read)
                    404 -> return null
                    301, 302, 303, 307, 308 -> url = URL(url, requireNotNull(connection.getHeaderField("Location")))
                    else -> throw IOException("Update server returned HTTP $response")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many update redirects")
    }

    private fun copy(input: InputStream, limit: Long, write: (ByteArray, Int) -> Unit): Long {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return total
            total += count
            if (total > limit) throw IOException("Update exceeded its size limit")
            write(buffer, count)
        }
    }

    private companion object {
        val RELEASE_HOSTS = setOf("raw.githubusercontent.com")
    }
}
