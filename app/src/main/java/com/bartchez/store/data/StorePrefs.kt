package com.bartchez.store.data

import android.content.Context
import com.bartchez.store.BuildConfig
import com.bartchez.store.model.ApkAsset
import com.bartchez.store.model.RepoAppItem
import org.json.JSONArray
import org.json.JSONObject

class StorePrefs(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var githubOwner: String
        get() = prefs.getString(KEY_OWNER, BuildConfig.DEFAULT_GITHUB_OWNER)
            ?.trim()
            .takeUnless { it.isNullOrBlank() }
            ?: BuildConfig.DEFAULT_GITHUB_OWNER
        set(value) {
            prefs.edit().putString(KEY_OWNER, value.trim().ifBlank { BuildConfig.DEFAULT_GITHUB_OWNER }).apply()
        }

    var githubToken: String
        get() = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
        set(value) {
            prefs.edit().putString(KEY_TOKEN, value.trim()).apply()
        }

    var showReposWithoutApk: Boolean
        get() = prefs.getBoolean(KEY_SHOW_WITHOUT_APK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_WITHOUT_APK, value).apply()
        }

    var lastRefreshMillis: Long
        get() = prefs.getLong(KEY_LAST_REFRESH, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_REFRESH, value).apply()
        }

    fun saveInstalledMapping(
        repoFullName: String,
        packageName: String,
        assetId: Long,
        assetUpdatedAt: String,
        tagName: String
    ) {
        val map = getMappingsJson()
        val entry = JSONObject().apply {
            put("packageName", packageName)
            put("assetId", assetId)
            put("assetUpdatedAt", assetUpdatedAt)
            put("tagName", tagName)
        }
        map.put(repoFullName.lowercase(), entry)
        prefs.edit().putString(KEY_MAPPINGS, map.toString()).apply()
    }

    fun getInstalledMapping(repoFullName: String): InstalledMapping? {
        val map = getMappingsJson()
        val entry = map.optJSONObject(repoFullName.lowercase()) ?: return null
        val pkg = entry.optString("packageName", "")
        if (pkg.isBlank()) return null
        return InstalledMapping(
            packageName = pkg,
            assetId = entry.optLong("assetId", -1L),
            assetUpdatedAt = entry.optString("assetUpdatedAt", ""),
            tagName = entry.optString("tagName", "")
        )
    }

    private fun getMappingsJson(): JSONObject {
        val raw = prefs.getString(KEY_MAPPINGS, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    fun saveCachedItems(items: List<RepoAppItem>) {
        val arr = JSONArray()
        for (item in items) {
            val assetsArr = JSONArray()
            for (asset in item.apkAssets) {
                assetsArr.put(
                    JSONObject().apply {
                        put("id", asset.id)
                        put("name", asset.name)
                        put("sizeBytes", asset.sizeBytes)
                        put("browserDownloadUrl", asset.browserDownloadUrl)
                        put("apiUrl", asset.apiUrl)
                        put("updatedAt", asset.updatedAt)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("repoName", item.repoName)
                    put("repoFullName", item.repoFullName)
                    put("repoDescription", item.repoDescription)
                    put("repoHtmlUrl", item.repoHtmlUrl)
                    put("isPrivate", item.isPrivate)
                    put("pushedAt", item.pushedAt)
                    put("releaseName", item.releaseName)
                    put("releaseTag", item.releaseTag)
                    put("releaseBody", item.releaseBody)
                    put("releasePublishedAt", item.releasePublishedAt)
                    put("apkAssets", assetsArr)
                }
            )
        }
        prefs.edit().putString(KEY_CACHED_ITEMS, arr.toString()).apply()
    }

    fun loadCachedItems(): List<RepoAppItem> {
        val raw = prefs.getString(KEY_CACHED_ITEMS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val assetsArr = obj.optJSONArray("apkAssets") ?: JSONArray()
                    val assets = buildList {
                        for (j in 0 until assetsArr.length()) {
                            val a = assetsArr.getJSONObject(j)
                            add(
                                ApkAsset(
                                    id = a.optLong("id", 0L),
                                    name = a.optString("name", ""),
                                    sizeBytes = a.optLong("sizeBytes", 0L),
                                    browserDownloadUrl = a.optString("browserDownloadUrl", ""),
                                    apiUrl = a.optString("apiUrl", ""),
                                    updatedAt = a.optString("updatedAt", "")
                                )
                            )
                        }
                    }
                    add(
                        RepoAppItem(
                            repoName = obj.optString("repoName", ""),
                            repoFullName = obj.optString("repoFullName", ""),
                            repoDescription = obj.optString("repoDescription", ""),
                            repoHtmlUrl = obj.optString("repoHtmlUrl", ""),
                            isPrivate = obj.optBoolean("isPrivate", false),
                            pushedAt = obj.optString("pushedAt", ""),
                            releaseName = obj.optString("releaseName", ""),
                            releaseTag = obj.optString("releaseTag", ""),
                            releaseBody = obj.optString("releaseBody", ""),
                            releasePublishedAt = obj.optString("releasePublishedAt", ""),
                            apkAssets = assets
                        )
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    data class InstalledMapping(
        val packageName: String,
        val assetId: Long,
        val assetUpdatedAt: String,
        val tagName: String
    )

    companion object {
        private const val PREFS_NAME = "bartchez_store_prefs"
        private const val KEY_OWNER = "github_owner"
        private const val KEY_TOKEN = "github_token"
        private const val KEY_SHOW_WITHOUT_APK = "show_without_apk"
        private const val KEY_LAST_REFRESH = "last_refresh_ms"
        private const val KEY_MAPPINGS = "installed_mappings"
        private const val KEY_CACHED_ITEMS = "cached_items"
    }
}
