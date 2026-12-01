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
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class GitHubRepository {

    private data class HttpResponse(
        val code: Int,
        val body: String,
        val location: String?,
        val rateLimitRemaining: Int?,
        val rateLimitLimit: Int?
    )

    private data class WebRepoStub(
        val name: String,
        val fullName: String,
        val htmlUrl: String,
        val updatedAt: String
    )

    suspend fun fetchCatalog(owner: String, token: String): CatalogFetchResult = withContext(Dispatchers.IO) {
        // When a GitHub token is configured, use the REST API (5000 req/h + private repos).
        // Without a token, use GitHub Web discovery directly (NO 60 req/h API rate limit!).
        if (token.isNotBlank()) {
            val apiResult = fetchViaRestApi(owner, token)
            if (apiResult.errorMessage == null) {
                return@withContext apiResult
            }
            // If API failed due to rate limit, fall back to web scanner for public repos
            val webFallback = fetchViaWeb(owner)
            if (webFallback.errorMessage == null && webFallback.items.isNotEmpty()) {
                return@withContext webFallback
            }
            return@withContext apiResult
        }

        fetchViaWeb(owner)
    }

    // =========================================================================
    // ENGINE 1: GitHub Web Discovery (ZERO REST API rate limit!)
    // =========================================================================
    private suspend fun fetchViaWeb(owner: String): CatalogFetchResult {
        val encodedOwner = URLEncoder.encode(owner, "UTF-8")
        val stubs = mutableListOf<WebRepoStub>()
        var page = 1

        while (page <= 4) {
            val url = "https://github.com/$encodedOwner?tab=repositories&page=$page"
            val resp = runCatching { httpGet(url, token = "", isApi = false) }.getOrNull()
                ?: return CatalogFetchResult(
                    items = emptyList(),
                    rateLimitRemaining = null,
                    rateLimitLimit = null,
                    fromCache = false,
                    errorMessage = "Brak połączenia z GitHubem. Sprawdź internet w radiu."
                )

            if (resp.code == 404) {
                return CatalogFetchResult(
                    items = emptyList(),
                    rateLimitRemaining = null,
                    rateLimitLimit = null,
                    fromCache = false,
                    errorMessage = "Nie znaleziono konta GitHub: $owner"
                )
            }
            if (resp.code !in 200..299) {
                return CatalogFetchResult(
                    items = emptyList(),
                    rateLimitRemaining = null,
                    rateLimitLimit = null,
                    fromCache = false,
                    errorMessage = "Błąd połączenia z GitHub (HTTP ${resp.code})."
                )
            }

            val pageRepos = parseReposFromProfileHtml(resp.body, owner)
            if (pageRepos.isEmpty()) break
            stubs.addAll(pageRepos)

            if (!resp.body.contains("next_page")) break
            page++
        }

        val uniqueStubs = stubs.distinctBy { it.fullName.lowercase() }
        val semaphore = Semaphore(4)

        val items = coroutineScope {
            uniqueStubs.map { stub ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        inspectWebRepo(stub)
                    }
                }
            }.awaitAll()
        }

        val sorted = items.sortedWith(
            compareByDescending<RepoAppItem> { it.apkAssets.isNotEmpty() }
                .thenByDescending { it.releasePublishedAt.ifBlank { it.pushedAt } }
        )

        return CatalogFetchResult(
            items = sorted,
            rateLimitRemaining = null,
            rateLimitLimit = null,
            fromCache = false,
            errorMessage = null
        )
    }

    private fun parseReposFromProfileHtml(html: String, owner: String): List<WebRepoStub> {
        val result = mutableListOf<WebRepoStub>()
        val repoRegex = Regex(
            """<a\s+href="/([^/"]+)/([^/"]+)"\s+itemprop="name codeRepository"[^>]*>""",
            RegexOption.IGNORE_CASE
        )
        val timeRegex = Regex("""datetime="([^"]+)"""")

        val matches = repoRegex.findAll(html).toList()
        for (idx in matches.indices) {
            val match = matches[idx]
            val foundOwner = match.groupValues[1]
            val repoName = match.groupValues[2]
            if (!foundOwner.equals(owner, ignoreCase = true)) continue

            val sliceEnd = if (idx + 1 < matches.size) matches[idx + 1].range.first else minOf(html.length, match.range.last + 2500)
            val block = html.substring(match.range.first, sliceEnd)
            val updatedAt = timeRegex.find(block)?.groupValues?.get(1).orEmpty()

            result.add(
                WebRepoStub(
                    name = repoName,
                    fullName = "$foundOwner/$repoName",
                    htmlUrl = "https://github.com/$foundOwner/$repoName",
                    updatedAt = updatedAt
                )
            )
        }
        return result
    }

    private fun inspectWebRepo(stub: WebRepoStub): RepoAppItem {
        // 1. Check latest GitHub Release via 302 redirect (no API quota!)
        val latestResp = runCatching {
            httpGet(
                urlString = "https://github.com/${stub.fullName}/releases/latest",
                token = "",
                isApi = false,
                followRedirects = false
            )
        }.getOrNull()

        val tagName = latestResp?.location
            ?.substringAfter("/releases/tag/", "")
            ?.substringBefore("?")
            ?.takeIf { it.isNotBlank() }

        if (tagName != null) {
            val expandedResp = runCatching {
                httpGet(
                    urlString = "https://github.com/${stub.fullName}/releases/expanded_assets/$tagName",
                    token = "",
                    isApi = false
                )
            }.getOrNull()

            if (expandedResp != null && expandedResp.code == 200) {
                val releaseApks = parseApksFromExpandedAssets(expandedResp.body, stub.fullName, tagName, stub.updatedAt)
                if (releaseApks.isNotEmpty()) {
                    val decodedTag = runCatching { URLDecoder.decode(tagName, "UTF-8") }.getOrDefault(tagName)
                    return RepoAppItem(
                        repoName = stub.name,
                        repoFullName = stub.fullName,
                        repoDescription = "",
                        repoHtmlUrl = stub.htmlUrl,
                        isPrivate = false,
                        pushedAt = stub.updatedAt,
                        releaseName = stub.name.replace('_', ' ').replace('-', ' '),
                        releaseTag = decodedTag,
                        releaseBody = "Wydanie GitHub Releases ($decodedTag)",
                        releasePublishedAt = stub.updatedAt,
                        apkAssets = releaseApks
                    )
                }
            }
        }

        // 2. Fallback: check repo homepage for committed .apk files (e.g. YT-Car/SmartDom20_Tube_JeepWL.apk)
        val homeResp = runCatching {
            httpGet(stub.htmlUrl, token = "", isApi = false)
        }.getOrNull()

        if (homeResp != null && homeResp.code == 200) {
            val committedApks = parseCommittedApksFromRepoHtml(homeResp.body, stub.fullName, stub.updatedAt)
            if (committedApks.isNotEmpty()) {
                return RepoAppItem(
                    repoName = stub.name,
                    repoFullName = stub.fullName,
                    repoDescription = "",
                    repoHtmlUrl = stub.htmlUrl,
                    isPrivate = false,
                    pushedAt = stub.updatedAt,
                    releaseName = stub.name.replace('_', ' ').replace('-', ' '),
                    releaseTag = "repo",
                    releaseBody = "Plik APK bezpośrednio w repozytorium GitHub.",
                    releasePublishedAt = stub.updatedAt,
                    apkAssets = committedApks
                )
            }
        }

        return RepoAppItem(
            repoName = stub.name,
            repoFullName = stub.fullName,
            repoDescription = "",
            repoHtmlUrl = stub.htmlUrl,
            isPrivate = false,
            pushedAt = stub.updatedAt,
            releaseName = "",
            releaseTag = "",
            releaseBody = "",
            releasePublishedAt = "",
            apkAssets = emptyList()
        )
    }

    private fun parseApksFromExpandedAssets(
        html: String,
        repoFullName: String,
        tagName: String,
        fallbackDate: String
    ): List<ApkAsset> {
        val apkLinkRegex = Regex(
            """href="(/[^"]+/releases/download/[^"]+\.apk)"""",
            RegexOption.IGNORE_CASE
        )
        val shaRegex = Regex("""sha256:([a-f0-9]{16,64})""", RegexOption.IGNORE_CASE)
        val sizeRegex = Regex("""(\d+(?:\.\d+)?)\s*(MB|KB|Bytes)""", RegexOption.IGNORE_CASE)
        val dateRegex = Regex("""datetime="([^"]+)"""")

        val matches = apkLinkRegex.findAll(html).toList()
        val assets = mutableListOf<ApkAsset>()
        val seenUrls = mutableSetOf<String>()

        for (i in matches.indices) {
            val relPath = matches[i].groupValues[1]
            val downloadUrl = "https://github.com$relPath"
            if (!seenUrls.add(downloadUrl)) continue

            val sliceEnd = if (i + 1 < matches.size) matches[i + 1].range.first else minOf(html.length, matches[i].range.last + 1800)
            val block = html.substring(matches[i].range.first, sliceEnd)

            val rawFileName = relPath.substringAfterLast('/')
            val fileName = runCatching { URLDecoder.decode(rawFileName, "UTF-8") }.getOrDefault(rawFileName)
            val sha = shaRegex.find(block)?.groupValues?.get(1).orEmpty()
            val updatedAt = dateRegex.find(block)?.groupValues?.get(1)?.ifBlank { fallbackDate } ?: fallbackDate
            val sizeBytes = parseHumanSize(sizeRegex.find(block))

            val fingerprint = sha.ifBlank { "$repoFullName:$tagName:$fileName:$updatedAt" }
            val stableId = (abs(fingerprint.hashCode()).toLong()) + 1L

            assets.add(
                ApkAsset(
                    id = stableId,
                    name = fileName,
                    sizeBytes = sizeBytes,
                    browserDownloadUrl = downloadUrl,
                    apiUrl = "",
                    updatedAt = updatedAt
                )
            )
        }
        return assets
    }

    private fun parseCommittedApksFromRepoHtml(
        html: String,
        repoFullName: String,
        fallbackDate: String
    ): List<ApkAsset> {
        val blobRegex = Regex(
            """href="/${Regex.escape(repoFullName)}/blob/([^/"]+)/([^"]+\.apk)"""",
            RegexOption.IGNORE_CASE
        )
        val oidRegex = Regex(""""currentOid":"([a-f0-9]{7,40})"""")
        val commitOid = oidRegex.find(html)?.groupValues?.get(1).orEmpty()

        val assets = mutableListOf<ApkAsset>()
        val seen = mutableSetOf<String>()

        for (match in blobRegex.findAll(html)) {
            val branch = match.groupValues[1]
            val path = match.groupValues[2]
            val rawUrl = "https://raw.githubusercontent.com/$repoFullName/$branch/$path"
            if (!seen.add(rawUrl)) continue

            val fileName = runCatching { URLDecoder.decode(path.substringAfterLast('/'), "UTF-8") }
                .getOrDefault(path.substringAfterLast('/'))
            val fingerprint = "$repoFullName:$branch:$path:$commitOid"
            val stableId = (abs(fingerprint.hashCode()).toLong()) + 1L

            assets.add(
                ApkAsset(
                    id = stableId,
                    name = fileName,
                    sizeBytes = 0L,
                    browserDownloadUrl = rawUrl,
                    apiUrl = "",
                    updatedAt = fallbackDate
                )
            )
        }
        return assets
    }

    private fun parseHumanSize(match: MatchResult?): Long {
        if (match == null) return 0L
        val num = match.groupValues[1].toDoubleOrNull() ?: return 0L
        return when (match.groupValues[2].uppercase()) {
            "MB" -> (num * 1024.0 * 1024.0).toLong()
            "KB" -> (num * 1024.0).toLong()
            else -> num.toLong()
        }
    }

    // =========================================================================
    // ENGINE 2: GitHub REST API (used when GitHub Token is provided)
    // =========================================================================
    private suspend fun fetchViaRestApi(owner: String, token: String): CatalogFetchResult {
        val encodedOwner = URLEncoder.encode(owner, "UTF-8")
        val authResp = httpGet(
            "https://api.github.com/user/repos?per_page=100&sort=updated&affiliation=owner",
            token,
            isApi = true
        )
        val reposResponse = if (authResp.code == 200) {
            authResp
        } else {
            httpGet(
                "https://api.github.com/users/$encodedOwner/repos?per_page=100&sort=updated&type=owner",
                token,
                isApi = true
            )
        }

        if (reposResponse.code == 403 && reposResponse.rateLimitRemaining == 0) {
            return CatalogFetchResult(
                items = emptyList(),
                rateLimitRemaining = 0,
                rateLimitLimit = reposResponse.rateLimitLimit,
                fromCache = false,
                errorMessage = "Przekroczono limit zapytań GitHub API."
            )
        }
        if (reposResponse.code !in 200..299) {
            return CatalogFetchResult(
                items = emptyList(),
                rateLimitRemaining = reposResponse.rateLimitRemaining,
                rateLimitLimit = reposResponse.rateLimitLimit,
                fromCache = false,
                errorMessage = "Błąd GitHub API (HTTP ${reposResponse.code})."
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
        val rateLimited = AtomicBoolean(false)
        val semaphore = Semaphore(4)

        val items = coroutineScope {
            rawRepos.map { repo ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        fetchRepoWithApi(repo, token, remainingRef, limitRef, rateLimited)
                    }
                }
            }.awaitAll()
        }

        if (rateLimited.get()) {
            return CatalogFetchResult(
                items = emptyList(),
                rateLimitRemaining = 0,
                rateLimitLimit = limitRef.get(),
                fromCache = false,
                errorMessage = "Przekroczono limit GitHub API — zachowano poprzednią listę."
            )
        }

        val sorted = items.sortedWith(
            compareByDescending<RepoAppItem> { it.apkAssets.isNotEmpty() }
                .thenByDescending { it.releasePublishedAt.ifBlank { it.pushedAt } }
        )

        return CatalogFetchResult(
            items = sorted,
            rateLimitRemaining = remainingRef.get(),
            rateLimitLimit = limitRef.get(),
            fromCache = false,
            errorMessage = null
        )
    }

    private fun fetchRepoWithApi(
        repo: JSONObject,
        token: String,
        remainingRef: AtomicReference<Int?>,
        limitRef: AtomicReference<Int?>,
        rateLimited: AtomicBoolean
    ): RepoAppItem {
        val repoName = repo.optString("name", "")
        val repoFullName = repo.optString("full_name", repoName)
        val description = if (repo.isNull("description")) "" else repo.optString("description", "")
        val htmlUrl = repo.optString("html_url", "")
        val isPrivate = repo.optBoolean("private", false)
        val pushedAt = repo.optString("pushed_at", "")
        val defaultBranch = repo.optString("default_branch", "main").ifBlank { "main" }

        val releasesResp = runCatching {
            httpGet("https://api.github.com/repos/$repoFullName/releases?per_page=5", token, isApi = true)
        }.getOrNull()

        if (releasesResp != null) {
            releasesResp.rateLimitRemaining?.let { remainingRef.set(it) }
            releasesResp.rateLimitLimit?.let { limitRef.set(it) }
            if (releasesResp.code == 403 && releasesResp.rateLimitRemaining == 0) {
                rateLimited.set(true)
            }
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

        // Fallback to git tree for committed APKs
        val treeResp = runCatching {
            httpGet(
                "https://api.github.com/repos/$repoFullName/git/trees/$defaultBranch?recursive=1",
                token,
                isApi = true
            )
        }.getOrNull()

        if (treeResp != null) {
            treeResp.rateLimitRemaining?.let { remainingRef.set(it) }
            treeResp.rateLimitLimit?.let { limitRef.set(it) }
            if (treeResp.code == 403 && treeResp.rateLimitRemaining == 0) {
                rateLimited.set(true)
            } else if (treeResp.code == 200) {
                val treeJson = runCatching { JSONObject(treeResp.body).optJSONArray("tree") }.getOrNull()
                if (treeJson != null) {
                    val treeApks = mutableListOf<ApkAsset>()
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
                        treeApks.add(
                            ApkAsset(
                                id = (abs(sha.hashCode()).toLong()) + 1L,
                                name = fileName,
                                sizeBytes = entry.optLong("size", 0L),
                                browserDownloadUrl = "https://raw.githubusercontent.com/$repoFullName/$defaultBranch/$encodedPath",
                                apiUrl = "https://api.github.com/repos/$repoFullName/contents/$encodedPath?ref=$defaultBranch",
                                updatedAt = pushedAt
                            )
                        )
                    }
                    if (treeApks.isNotEmpty()) {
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
                            apkAssets = treeApks
                        )
                    }
                }
            }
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

    private fun httpGet(
        urlString: String,
        token: String,
        isApi: Boolean,
        followRedirects: Boolean = true
    ): HttpResponse {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = followRedirects
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) BartchezStore/1.0")
            if (isApi) {
                setRequestProperty("Accept", "application/vnd.github+json")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            } else {
                setRequestProperty("Accept", "text/html,application/xhtml+xml")
            }
        }

        return try {
            val code = conn.responseCode
            val location = conn.getHeaderField("Location")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { input ->
                BufferedReader(InputStreamReader(input)).readText()
            }.orEmpty()

            val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull()
            val limit = conn.getHeaderField("X-RateLimit-Limit")?.toIntOrNull()
            HttpResponse(code, body, location, remaining, limit)
        } finally {
            conn.disconnect()
        }
    }
}
