package com.bartchez.store.data

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import com.bartchez.store.BuildConfig
import com.bartchez.store.model.InstallStatus
import com.bartchez.store.model.RepoAppItem
import java.time.Instant

class AppMatcher(
    private val context: Context,
    private val prefs: StorePrefs
) {

    private data class InstalledAppInfo(
        val packageName: String,
        val label: String,
        val versionName: String,
        val versionCode: Long,
        val lastUpdateTime: Long,
        val icon: Drawable?
    )

    fun enrichWithLocalState(items: List<RepoAppItem>): List<RepoAppItem> {
        val installedApps = loadInstalledApps()
        val byPackage = installedApps.associateBy { it.packageName }

        return items.map { item ->
            if (item.apkAssets.isEmpty()) {
                return@map item.copy(installStatus = InstallStatus.NO_APK)
            }

            val savedMapping = prefs.getInstalledMapping(item.repoFullName)
            val matched = findMatchedInstalledApp(item, savedMapping, byPackage, installedApps)

            if (matched == null) {
                item.copy(
                    installedPackageName = null,
                    installedVersionName = null,
                    installedVersionCode = 0L,
                    installStatus = InstallStatus.NOT_INSTALLED,
                    appIcon = null
                )
            } else {
                val hasUpdate = isUpdateAvailable(item, matched, savedMapping)
                item.copy(
                    installedPackageName = matched.packageName,
                    installedVersionName = matched.versionName,
                    installedVersionCode = matched.versionCode,
                    installStatus = if (hasUpdate) InstallStatus.UPDATE_AVAILABLE else InstallStatus.INSTALLED,
                    appIcon = matched.icon
                )
            }
        }
    }

    private fun findMatchedInstalledApp(
        item: RepoAppItem,
        savedMapping: StorePrefs.InstalledMapping?,
        byPackage: Map<String, InstalledAppInfo>,
        allInstalled: List<InstalledAppInfo>
    ): InstalledAppInfo? {
        // 1. Exact saved mapping from previous install through Bartchez Store
        if (savedMapping != null) {
            byPackage[savedMapping.packageName]?.let { return it }
        }

        // 2. Check package names explicitly mentioned in release body (e.g., `com.smartdom.ytaauto`)
        val pkgRegex = Regex("\\b([a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*){2,})\\b")
        for (match in pkgRegex.findAll(item.releaseBody)) {
            val candidatePkg = match.groupValues[1]
            byPackage[candidatePkg]?.let { return it }
        }

        // 3. Self-update match
        val normRepo = normalize(item.repoName)
        val normDisplay = normalize(item.displayName)
        if (normRepo in setOf("store", "bartchezstore", "carstore", "repozytorium", "radiostore") ||
            normDisplay in setOf("store", "bartchezstore")
        ) {
            byPackage[BuildConfig.APPLICATION_ID]?.let { return it }
        }

        // 4. Heuristic match against installed app labels & package suffixes
        val apkBaseName = item.primaryApk?.name
            ?.removeSuffix(".apk")
            ?.replace(Regex("[-_]?v?\\d+(\\.\\d+)*.*$", RegexOption.IGNORE_CASE), "")
            .orEmpty()
        val normApk = normalize(apkBaseName)
        val candidates = setOf(normRepo, normDisplay, normApk).filter { it.length >= 3 }.toSet()

        for (app in allInstalled) {
            val normLabel = normalize(app.label)
            val normPkgSuffix = normalize(app.packageName.substringAfterLast('.'))
            if (normLabel in candidates || normPkgSuffix in candidates) {
                return app
            }
        }

        return null
    }

    private fun isUpdateAvailable(
        item: RepoAppItem,
        installed: InstalledAppInfo,
        savedMapping: StorePrefs.InstalledMapping?
    ): Boolean {
        val primaryApk = item.primaryApk ?: return false

        // If previously installed via this store, compare exact GitHub asset ID and updatedAt timestamp
        if (savedMapping != null &&
            savedMapping.packageName == installed.packageName &&
            savedMapping.assetId > 0L
        ) {
            if (primaryApk.id != savedMapping.assetId) return true
            if (primaryApk.updatedAt.isNotBlank() &&
                savedMapping.assetUpdatedAt.isNotBlank() &&
                primaryApk.updatedAt != savedMapping.assetUpdatedAt
            ) {
                return true
            }
            return false
        }

        // Compare semantic versions when tag looks like a version (e.g. v1.2.0)
        val remoteVersion = extractVersion(item.releaseTag) ?: extractVersion(primaryApk.name)
        val localVersion = extractVersion(installed.versionName)
        if (remoteVersion != null && localVersion != null) {
            val cmp = compareVersions(remoteVersion, localVersion)
            if (cmp > 0) return true
            if (cmp <= 0) return false
        }

        // Fallback for floating tags like "latest": compare asset updatedAt / release publishedAt vs install time
        val remoteTimestamp = parseIsoMillis(primaryApk.updatedAt.ifBlank { item.releasePublishedAt })
        if (remoteTimestamp != null && installed.lastUpdateTime > 0L) {
            return remoteTimestamp > (installed.lastUpdateTime + 60_000L)
        }

        return false
    }

    private fun loadInstalledApps(): List<InstalledAppInfo> {
        val pm = context.packageManager
        val packages: List<PackageInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        } catch (_: Exception) {
            emptyList()
        }

        return packages.mapNotNull { pkg ->
            val appInfo = pkg.applicationInfo ?: return@mapNotNull null
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkg.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkg.versionCode.toLong()
            }
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkg.packageName)
            val icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
            InstalledAppInfo(
                packageName = pkg.packageName,
                label = label,
                versionName = pkg.versionName.orEmpty(),
                versionCode = versionCode,
                lastUpdateTime = pkg.lastUpdateTime,
                icon = icon
            )
        }
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun extractVersion(raw: String): String? {
        val match = Regex("(\\d+(?:\\.\\d+)+)").find(raw)
        return match?.groupValues?.get(1)
    }

    private fun compareVersions(a: String, b: String): Int {
        val partsA = a.split('.').map { it.toIntOrNull() ?: 0 }
        val partsB = b.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseIsoMillis(iso: String): Long? {
        if (iso.isBlank()) return null
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
    }
}
