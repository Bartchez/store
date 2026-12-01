package com.bartchez.store.data

import com.bartchez.store.model.ApkAsset
import com.bartchez.store.model.CatalogFetchResult
import com.bartchez.store.model.RepoAppItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicReference

class GitHubRepository {

    private data class HttpResponse(
        val code: Int,
        val body: String,
        val rateLimitRemaining: Int?,
        val rateLimitLimit: Int?
    )

    suspend fun fetchCatalog(owner: String, token: String): CatalogFetchResult = withContext(Dispatchers.IO) {
        val encodedOwner = URLEncoder.encode(owner, "UTF-8")
        val reposResponse = if (token.isNotBlank()) {
            val authResp = httpGet(
                "https://api.github.com/user/repos?per_page=100&sort=updated&affiliation=owner",
                token
            )
            if (authResp.code == 200) {
                authResp
            } else {
                httpGet(
                    "https://api.github.com/users/$encodedOwner/repos?per_page=100&sort=updated&type=owner",
                    token
                )
            }
        } else {
            httpGet(
                "https://api.github.com/users/$encodedOwner/repos?per_page=100&sort=updated&type=owner",
                ""
            )
        }

        if (reposResponse.code == 403 && reposResponse.rateLimitRemaining == 0) {
            return@withContext CatalogFetchResult(
                items = emptyList(),
                rateLimitRemaining = 0,
                rateLimitLimit = reposResponse.rateLimitLimit,
                fromCache = false,
                errorMessage = "Przekroczono limit zapytań GitHub API (60/godz.). Poczekaj chwilę lub dodaj GitHub Token w Ustawieniach."
            )
        }

        if (reposResponse.code == 404) {
            return@withContext CatalogFetchResult(
                items = emptyList(),
                rateLimitRemaining = reposResponse.rateLimitRemaining,
                rateLimitLimit = reposResponse.rateLimitLimit,
                fromCache = false,
                errorMessage = "Nie znaleziono konta GitHub: $owner"
            )
        }

        if (reposResponse.code !in 200..299) {
            return@withContext CatalogFetchResult(
                items = emptyList(),
                rateLimitRemaining = reposResponse.rateLimitRemaining,
                rateLimitLimit = reposResponse.rateLimitLimit,
                fromCache = false,
                errorMessage = "Błąd GitHub API (HTTP ${reposResponse.code}). Sprawdź połączenie z internetem."
            )
        }

        val reposArray = JSONArray(reposResponse.body)
        val rawRepos = mutableListOf<JSONObject>()
        for (i in 0 until reposArray.length()) {
            val repo = reposArray.getJSONObject(i)
            val repoOwnerLogin = repo.optJSONObject("owner")?.optString("login", "") ?: ""
            if (repoOwnerLogin.isNotBlank() && !repoOwnerLogin.equals(owner, ignoreCase = true)) {
                continue
            }
            if (repo.optBoolean("archived", false) || repo.optBoolean("disabled", false)) {
                continue
            }
            rawRepos.add(repo)
        }

        val remainingRef = AtomicReference(reposResponse.rateLimitRemaining)
        val limitRef = AtomicReference(reposResponse.rateLimitLimit)
        val semaphore = Semaphore(4)

        val items = coroutineScope {
            rawRepos.map { repo ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        fetchRepoWithRelease(repo, token, remainingRef, limitRef)
                    }
                }
            }.awaitAll()
        }

        val sorted = items.sortedWith(
            compareByDescending<RepoAppItem> { it.apkAssets.isNotEmpty() }
                .thenByDescending { it.releasePublishedAt.ifBlank { it.pushedAt } }
        )

        CatalogFetchResult(
            items = sorted,
            rateLimitRemaining = remainingRef.get(),
            rateLimitLimit = limitRef.get(),
            fromCache = false,
            errorMessage = null
        )
    }

    private fun fetchRepoWithRelease(
        repo: JSONObject,
        token: String,
        remainingRef: AtomicReference<Int?>,
        limitRef: AtomicReference<Int?>
    ): RepoAppItem {
        val repoName = repo.optString("name", "")
        val repoFullName = repo.optString("full_name", repoName)
        val description = if (repo.isNull("description")) "" else repo.optString("description", "")
        val htmlUrl = repo.optString("html_url", "")
        val isPrivate = repo.optBoolean("private", false)
        val pushedAt = repo.optString("pushed_at", "")
        val defaultBranch = repo.optString("default_branch", "main").ifBlank { "main" }

        val releasesResp = runCatching {
            httpGet("https://api.github.com/repos/$repoFullName/releases?per_page=5", token)
        }.getOrNull()

        if (releasesResp != null) {
            releasesResp.rateLimitRemaining?.let { remainingRef.set(it) }
            releasesResp.rateLimitLimit?.let { limitRef.set(it) }
        }

        if (releasesResp != null && releasesResp.code == 200) {
            val releasesArray = runCatching { JSONArray(releasesResp.body) }.getOrNull()
            if (releasesArray != null) {
                for (i in 0 until releasesArray.length()) {
                    val release = releasesArray.getJSONObject(i)
                    if (release.optBoolean("draft", false)) continue

                    val assetsJson = release.optJSONArray("assets") ?: continue
                    val apkAssets = mutableListOf<ApkAsset>()
                    for (j in 0 until assetsJson.length()) {
                        val asset = assetsJson.getJSONObject(j)
                        val assetName = asset.optString("name", "")
                        if (assetName.endsWith(".apk", ignoreCase = true)) {
                            apkAssets.add(
                                ApkAsset(
                                    id = asset.optLong("id", 0L),
                                    name = assetName,
                                    sizeBytes = asset.optLong("size", 0L),
                                    browserDownloadUrl = asset.optString("browser_download_url", ""),
                                    apiUrl = asset.optString("url", ""),
                                    updatedAt = asset.optString("updated_at", "")
                                )
                            )
                        }
                    }

                    if (apkAssets.isNotEmpty()) {
                        val relName = if (release.isNull("name")) "" else release.optString("name", "")
                        val relBody = if (release.isNull("body")) "" else release.optString("body", "")
                        val publishedAt = release.optString("published_at", "")
                            .ifBlank { release.optString("updated_at", "") }
                        return RepoAppItem(
                            repoName = repoName,
                            repoFullName = repoFullName,
                            repoDescription = description,
                            repoHtmlUrl = htmlUrl,
                            isPrivate = isPrivate,
                            pushedAt = pushedAt,
                            releaseName = relName,
                            releaseTag = release.optString("tag_name", ""),
                            releaseBody = relBody,
                            releasePublishedAt = publishedAt,
                            apkAssets = apkAssets
                        )
                    }
                }
            }
        }

        // Fallback: check if any .apk file is committed directly in the repository tree
        val treeApkAssets = findCommittedApksInTree(
            repoFullName = repoFullName,
            defaultBranch = defaultBranch,
            pushedAt = pushedAt,
            token = token,
            remainingRef = remainingRef,
            limitRef = limitRef
        )
        if (treeApkAssets.isNotEmpty()) {
            return RepoAppItem(
                repoName = repoName,
                repoFullName = repoFullName,
                repoDescription = description,
                repoHtmlUrl = htmlUrl,
                isPrivate = isPrivate,
                pushedAt = pushedAt,
                releaseName = repoName.replace('_', ' ').replace('-', ' '),
                releaseTag = defaultBranch,
                releaseBody = "Plik APK bezpośrednio w repozytorium ($defaultBranch).",
                releasePublishedAt = pushedAt,
                apkAssets = treeApkAssets
            )
        }

        return RepoAppItem(
            repoName = repoName,
            repoFullName = repoFullName,
            repoDescription = description,
            repoHtmlUrl = htmlUrl,
            isPrivate = isPrivate,
            pushedAt = pushedAt,
            releaseName = "",
            releaseTag = "",
            releaseBody = "",
            releasePublishedAt = "",
            apkAssets = emptyList()
        )
    }

    private fun findCommittedApksInTree(
        repoFullName: String,
        defaultBranch: String,
        pushedAt: String,
        token: String,
        remainingRef: AtomicReference<Int?>,
        limitRef: AtomicReference<Int?>
    ): List<ApkAsset> {
        val treeResp = runCatching {
            httpGet(
                "https://api.github.com/repos/$repoFullName/git/trees/$defaultBranch?recursive=1",
                token
            )
        }.getOrNull() ?: return emptyList()

        treeResp.rateLimitRemaining?.let { remainingRef.set(it) }
        treeResp.rateLimitLimit?.let { limitRef.set(it) }
        if (treeResp.code != 200) return emptyList()

        val treeJson = runCatching { JSONObject(treeResp.body).optJSONArray("tree") }.getOrNull()
            ?: return emptyList()

        val results = mutableListOf<ApkAsset>()
        for (i in 0 until treeJson.length()) {
            val entry = treeJson.getJSONObject(i)
            if (entry.optString("type", "") != "blob") continue
            val path = entry.optString("path", "")
            if (!path.endsWith(".apk", ignoreCase = true)) continue

            val fileName = path.substringAfterLast('/')
            val sha = entry.optString("sha", "")
            val encodedPath = path.split('/').joinToString("/") { segment ->
                URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            }
            val rawUrl = "https://raw.githubusercontent.com/$repoFullName/$defaultBranch/$encodedPath"
            val apiUrl = "https://api.github.com/repos/$repoFullName/contents/$encodedPath?ref=$defaultBranch"
            val stableId = (sha.hashCode().toLong() and 0x7fffffffL) + 1L

            results.add(
                ApkAsset(
                    id = stableId,
                    name = fileName,
                    sizeBytes = entry.optLong("size", 0L),
                    browserDownloadUrl = rawUrl,
                    apiUrl = apiUrl,
                    updatedAt = pushedAt
                )
            )
        }
        return results
    }

    private fun httpGet(urlString: String, token: String): HttpResponse {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "BartchezStore-Android")
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
        }

        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { input ->
                BufferedReader(InputStreamReader(input)).readText()
            }.orEmpty()

            val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull()
            val limit = conn.getHeaderField("X-RateLimit-Limit")?.toIntOrNull()
            HttpResponse(code, body, remaining, limit)
        } finally {
            conn.disconnect()
        }
    }
}
