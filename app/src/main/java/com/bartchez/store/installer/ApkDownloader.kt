package com.bartchez.store.installer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import com.bartchez.store.BuildConfig
import com.bartchez.store.data.StorePrefs
import com.bartchez.store.model.ApkAsset
import com.bartchez.store.model.RepoAppItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

class ApkDownloader(
    private val context: Context,
    private val prefs: StorePrefs
) {

    data class DownloadResult(
        val file: File,
        val parsedPackageName: String?
    )

    fun canRequestPackageInstalls(): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun buildUnknownSourcesSettingsIntent(): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun downloadApk(
        item: RepoAppItem,
        asset: ApkAsset,
        token: String,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadResult = withContext(Dispatchers.IO) {
        val downloadDir = getDownloadDir()
        downloadDir.mkdirs()

        val safeName = "${item.repoName}_${asset.name}".replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(downloadDir, safeName)
        val tempFile = File(downloadDir, "$safeName.part")
        if (tempFile.exists()) tempFile.delete()

        val useApiAsset = token.isNotBlank() && asset.apiUrl.isNotBlank()
        val initialUrl = if (useApiAsset) asset.apiUrl else asset.browserDownloadUrl

        val conn = openConnectionFollowingRedirects(initialUrl, token, useApiAsset)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Błąd pobierania APK (HTTP $code)")
            }

            val totalBytes = if (conn.contentLengthLong > 0L) conn.contentLengthLong else asset.sizeBytes
            var downloaded = 0L
            var lastReportedPercent = -1

            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (!coroutineContext.isActive) {
                            tempFile.delete()
                            throw kotlinx.coroutines.CancellationException("Pobieranie anulowane")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        val percent = if (totalBytes > 0L) {
                            ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        if (percent != lastReportedPercent) {
                            lastReportedPercent = percent
                            onProgress(percent, downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }

            val parsedPkg = readPackageNameFromApk(targetFile)
            if (!parsedPkg.isNullOrBlank()) {
                prefs.saveInstalledMapping(
                    repoFullName = item.repoFullName,
                    packageName = parsedPkg,
                    assetId = asset.id,
                    assetUpdatedAt = asset.updatedAt,
                    tagName = item.releaseTag
                )
            }

            onProgress(100, targetFile.length(), targetFile.length())
            DownloadResult(targetFile, parsedPkg)
        } finally {
            conn.disconnect()
        }
    }

    fun clearDownloadedApks(): Int {
        val dir = getDownloadDir()
        if (!dir.exists()) return 0
        var count = 0
        dir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".apk", true) || file.name.endsWith(".part", true))) {
                if (file.delete()) count++
            }
        }
        return count
    }

    private fun getDownloadDir(): File {
        return context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.cacheDir, "apks")
    }

    private fun openConnectionFollowingRedirects(
        startUrl: String,
        token: String,
        useApiAsset: Boolean
    ): HttpURLConnection {
        var currentUrl = startUrl
        var redirects = 0
        while (redirects < 6) {
            val isGitHubApi = currentUrl.startsWith("https://api.github.com/")
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "BartchezStore-Android")
                if (isGitHubApi && useApiAsset) {
                    val acceptHeader = if (currentUrl.contains("/contents/")) {
                        "application/vnd.github.raw"
                    } else {
                        "application/octet-stream"
                    }
                    setRequestProperty("Accept", acceptHeader)
                    if (token.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                }
            }

            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Brak adresu przekierowania podczas pobierania APK")
                }
                currentUrl = location
                redirects++
            } else {
                return conn
            }
        }
        throw IllegalStateException("Zbyt wiele przekierowań podczas pobierania APK")
    }

    private fun readPackageNameFromApk(apkFile: File): String? {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
            info?.packageName
        }.getOrNull()
    }
}
