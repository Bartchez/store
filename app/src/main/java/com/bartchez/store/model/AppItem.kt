package com.bartchez.store.model

import android.graphics.drawable.Drawable

enum class InstallStatus {
    NOT_INSTALLED,
    UPDATE_AVAILABLE,
    INSTALLED,
    NO_APK
}

data class ApkAsset(
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val browserDownloadUrl: String,
    val apiUrl: String,
    val updatedAt: String
)

data class RepoAppItem(
    val repoName: String,
    val repoFullName: String,
    val repoDescription: String,
    val repoHtmlUrl: String,
    val isPrivate: Boolean,
    val pushedAt: String,
    val releaseName: String,
    val releaseTag: String,
    val releaseBody: String,
    val releasePublishedAt: String,
    val apkAssets: List<ApkAsset>,
    // Runtime state resolved against local device
    val installedPackageName: String? = null,
    val installedVersionName: String? = null,
    val installedVersionCode: Long = 0L,
    val installStatus: InstallStatus = if (apkAssets.isEmpty()) InstallStatus.NO_APK else InstallStatus.NOT_INSTALLED,
    val appIcon: Drawable? = null,
    // Download UI state
    val isDownloading: Boolean = false,
    val downloadProgress: Int = 0,
    val downloadStatusText: String? = null
) {
    val primaryApk: ApkAsset?
        get() = apkAssets.firstOrNull()

    val displayName: String
        get() {
            val cleanedRelease = releaseName
                .replace(Regex("\\s*v?\\d+(\\.\\d+)+.*$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*\\(latest[^)]*\\)", RegexOption.IGNORE_CASE), "")
                .trim()
            return if (cleanedRelease.length >= 2) {
                cleanedRelease
            } else {
                repoName.replace('_', ' ').replace('-', ' ')
            }
        }

    val summaryText: String
        get() {
            if (repoDescription.isNotBlank()) return repoDescription.trim()
            val cleanedBody = releaseBody
                .replace(Regex("\\*\\*Full Changelog\\*\\*:.*"), "")
                .replace(Regex("[*_`#]"), "")
                .lines()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
            return cleanedBody ?: "Repozytorium GitHub: $repoFullName"
        }
}

data class CatalogFetchResult(
    val items: List<RepoAppItem>,
    val rateLimitRemaining: Int?,
    val rateLimitLimit: Int?,
    val fromCache: Boolean,
    val errorMessage: String? = null
)
