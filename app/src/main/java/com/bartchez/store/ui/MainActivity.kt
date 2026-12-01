package com.bartchez.store.ui

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.bartchez.store.BuildConfig
import com.bartchez.store.R
import com.bartchez.store.data.AppMatcher
import com.bartchez.store.data.GitHubRepository
import com.bartchez.store.data.StorePrefs
import com.bartchez.store.installer.ApkDownloader
import com.bartchez.store.model.ApkAsset
import com.bartchez.store.model.InstallStatus
import com.bartchez.store.model.RepoAppItem
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var prefs: StorePrefs
    private lateinit var githubRepo: GitHubRepository
    private lateinit var appMatcher: AppMatcher
    private lateinit var apkDownloader: ApkDownloader
    private lateinit var adapter: AppAdapter
    private lateinit var gridLayoutManager: GridLayoutManager

    private lateinit var tvSubtitle: TextView
    private lateinit var tvBanner: TextView
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnSettings: MaterialButton
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var recyclerApps: RecyclerView
    private lateinit var emptyState: LinearLayout
    private lateinit var progressLoading: ProgressBar

    private var rawCatalog: List<RepoAppItem> = emptyList()
    private val activeDownloads = mutableMapOf<String, Job>()
    private var pendingInstallFile: File? = null
    private var lastRateLimitRemaining: Int? = null
    private var lastRateLimitLimit: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = StorePrefs(this)
        githubRepo = GitHubRepository()
        appMatcher = AppMatcher(this, prefs)
        apkDownloader = ApkDownloader(this, prefs)

        tvSubtitle = findViewById(R.id.tvSubtitle)
        tvBanner = findViewById(R.id.tvBanner)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnSettings = findViewById(R.id.btnSettings)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        recyclerApps = findViewById(R.id.recyclerApps)
        emptyState = findViewById(R.id.emptyState)
        progressLoading = findViewById(R.id.progressLoading)

        adapter = AppAdapter(
            onPrimaryAction = ::handlePrimaryAction,
            onSecondaryAction = ::handleSecondaryAction,
            onCardClick = ::showAppDetailsDialog
        )

        gridLayoutManager = GridLayoutManager(this, calculateSpanCount())
        recyclerApps.layoutManager = gridLayoutManager
        recyclerApps.adapter = adapter
        recyclerApps.itemAnimator = null

        swipeRefresh.setColorSchemeResources(R.color.accent_blue, R.color.accent_green)
        swipeRefresh.setOnRefreshListener { refreshFromGitHub(showSpinner = false) }
        btnRefresh.setOnClickListener { refreshFromGitHub(showSpinner = false) }
        btnSettings.setOnClickListener { showSettingsDialog() }

        loadCachedCatalog()
        refreshFromGitHub(showSpinner = rawCatalog.isEmpty())
    }

    override fun onResume() {
        super.onResume()
        // If user just granted "Install unknown apps", continue pending install automatically
        val pending = pendingInstallFile
        if (pending != null && pending.exists() && apkDownloader.canRequestPackageInstalls()) {
            pendingInstallFile = null
            launchInstaller(pending)
        }
        // Re-check installed packages after returning from system installer
        if (rawCatalog.isNotEmpty()) {
            reapplyLocalStateAndRender()
        }
        // Auto-check GitHub for new repos if last refresh was over 5 minutes ago
        val elapsedMs = System.currentTimeMillis() - prefs.lastRefreshMillis
        if (elapsedMs > AUTO_REFRESH_INTERVAL_MS && !swipeRefresh.isRefreshing) {
            refreshFromGitHub(showSpinner = false)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        gridLayoutManager.spanCount = calculateSpanCount()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun calculateSpanCount(): Int {
        val dpWidth = resources.configuration.screenWidthDp
        return when {
            dpWidth >= 960 -> 3
            dpWidth >= 560 -> 2
            else -> 1
        }
    }

    private fun loadCachedCatalog() {
        val cached = prefs.loadCachedItems()
        if (cached.isNotEmpty()) {
            rawCatalog = cached
            reapplyLocalStateAndRender()
        } else {
            updateSubtitle(0)
        }
    }

    private fun refreshFromGitHub(showSpinner: Boolean) {
        if (showSpinner) {
            progressLoading.visibility = View.VISIBLE
        } else {
            swipeRefresh.isRefreshing = true
        }
        btnRefresh.isEnabled = false
        tvBanner.visibility = View.GONE

        val owner = prefs.githubOwner
        val token = prefs.githubToken

        uiScope.launch {
            try {
                val result = githubRepo.fetchCatalog(owner, token)
                lastRateLimitRemaining = result.rateLimitRemaining
                lastRateLimitLimit = result.rateLimitLimit

                if (result.errorMessage != null) {
                    showBanner(result.errorMessage)
                } else {
                    rawCatalog = result.items
                    prefs.saveCachedItems(result.items)
                    prefs.lastRefreshMillis = System.currentTimeMillis()
                    reapplyLocalStateAndRender()
                }
            } catch (e: Exception) {
                showBanner("Brak połączenia z GitHubem: ${e.localizedMessage ?: "błąd sieci"}")
            } finally {
                progressLoading.visibility = View.GONE
                swipeRefresh.isRefreshing = false
                btnRefresh.isEnabled = true
            }
        }
    }

    private fun reapplyLocalStateAndRender() {
        uiScope.launch {
            val enriched = withContext(Dispatchers.IO) {
                appMatcher.enrichWithLocalState(rawCatalog)
            }
            val filtered = if (prefs.showReposWithoutApk) {
                enriched
            } else {
                enriched.filter { it.apkAssets.isNotEmpty() }
            }
            // Sort: updates first, then not installed, then installed, then without APK
            val sorted = filtered.sortedWith(
                compareBy<RepoAppItem> {
                    when (it.installStatus) {
                        InstallStatus.UPDATE_AVAILABLE -> 0
                        InstallStatus.NOT_INSTALLED -> 1
                        InstallStatus.INSTALLED -> 2
                        InstallStatus.NO_APK -> 3
                    }
                }.thenByDescending { it.releasePublishedAt.ifBlank { it.pushedAt } }
            )

            adapter.submitList(sorted)
            emptyState.visibility = if (sorted.isEmpty()) View.VISIBLE else View.GONE
            updateSubtitle(sorted.count { it.apkAssets.isNotEmpty() })
        }
    }

    private fun updateSubtitle(apkCount: Int) {
        val owner = prefs.githubOwner
        val lastMs = prefs.lastRefreshMillis
        val timePart = if (lastMs > 0L) {
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            " • odświeżono ${fmt.format(Date(lastMs))}"
        } else {
            ""
        }
        val countPart = if (apkCount > 0) " • $apkCount aplikacji" else ""
        tvSubtitle.text = "github.com/$owner$countPart$timePart"
    }

    private fun showBanner(message: String) {
        tvBanner.text = message
        tvBanner.visibility = View.VISIBLE
    }

    private fun handlePrimaryAction(item: RepoAppItem) {
        if (item.isDownloading) {
            activeDownloads.remove(item.repoFullName)?.cancel()
            adapter.updateItem(item.repoFullName) {
                it.copy(isDownloading = false, downloadProgress = 0, downloadStatusText = null)
            }
            return
        }

        when (item.installStatus) {
            InstallStatus.INSTALLED -> openInstalledApp(item)
            InstallStatus.NOT_INSTALLED, InstallStatus.UPDATE_AVAILABLE -> {
                chooseApkAndInstall(item)
            }
            InstallStatus.NO_APK -> Unit
        }
    }

    private fun handleSecondaryAction(item: RepoAppItem) {
        when (item.installStatus) {
            InstallStatus.UPDATE_AVAILABLE -> openInstalledApp(item)
            InstallStatus.INSTALLED -> {
                chooseApkAndInstall(item)
            }
            else -> Unit
        }
    }

    private fun chooseApkAndInstall(item: RepoAppItem) {
        if (item.apkAssets.size > 1) {
            val names = item.apkAssets.map { "${it.name} (${AppAdapter.formatSize(it.sizeBytes)})" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Wybierz plik APK (${item.displayName})")
                .setItems(names) { _, which ->
                    startDownloadAndInstall(item, item.apkAssets[which])
                }
                .setNegativeButton("Anuluj", null)
                .show()
        } else {
            val asset = item.primaryApk ?: return
            startDownloadAndInstall(item, asset)
        }
    }

    private fun openInstalledApp(item: RepoAppItem) {
        val pkg = item.installedPackageName ?: return
        if (pkg == BuildConfig.APPLICATION_ID) {
            Toast.makeText(this, "Już korzystasz z Bartchez Store", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } else {
            Toast.makeText(this, "Nie można uruchomić aplikacji ($pkg)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startDownloadAndInstall(item: RepoAppItem, asset: ApkAsset) {
        if (activeDownloads.containsKey(item.repoFullName)) return

        adapter.updateItem(item.repoFullName) {
            it.copy(
                isDownloading = true,
                downloadProgress = 0,
                downloadStatusText = "Łączenie z GitHub..."
            )
        }

        val job = uiScope.launch {
            try {
                val result = apkDownloader.downloadApk(
                    item = item,
                    asset = asset,
                    token = prefs.githubToken
                ) { percent, downloaded, total ->
                    uiScope.launch {
                        val sizeInfo = if (total > 0L) {
                            "${AppAdapter.formatSize(downloaded)} / ${AppAdapter.formatSize(total)}"
                        } else {
                            AppAdapter.formatSize(downloaded)
                        }
                        adapter.updateItem(item.repoFullName) {
                            it.copy(
                                isDownloading = true,
                                downloadProgress = percent,
                                downloadStatusText = "Pobieranie $percent% ($sizeInfo)"
                            )
                        }
                    }
                }

                activeDownloads.remove(item.repoFullName)
                adapter.updateItem(item.repoFullName) {
                    it.copy(isDownloading = false, downloadProgress = 0, downloadStatusText = null)
                }

                installDownloadedApk(result.file)
            } catch (_: CancellationException) {
                activeDownloads.remove(item.repoFullName)
                adapter.updateItem(item.repoFullName) {
                    it.copy(isDownloading = false, downloadProgress = 0, downloadStatusText = null)
                }
            } catch (e: Exception) {
                activeDownloads.remove(item.repoFullName)
                adapter.updateItem(item.repoFullName) {
                    it.copy(isDownloading = false, downloadProgress = 0, downloadStatusText = null)
                }
                Toast.makeText(
                    this@MainActivity,
                    "Błąd pobierania: ${e.localizedMessage ?: "nieznany błąd"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        activeDownloads[item.repoFullName] = job
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!apkDownloader.canRequestPackageInstalls()) {
            pendingInstallFile = apkFile
            AlertDialog.Builder(this)
                .setTitle("Wymagane uprawnienie instalacji")
                .setMessage("Aby instalować aplikacje bezpośrednio z Bartchez Store, włącz opcję „Zezwalaj z tego źródła” w ustawieniach Androida.")
                .setPositiveButton("Otwórz ustawienia") { _, _ ->
                    startActivity(apkDownloader.buildUnknownSourcesSettingsIntent())
                }
                .setNegativeButton("Anuluj") { _, _ ->
                    pendingInstallFile = null
                }
                .show()
            return
        }
        launchInstaller(apkFile)
    }

    private fun launchInstaller(apkFile: File) {
        try {
            startActivity(apkDownloader.buildInstallIntent(apkFile))
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Nie udało się uruchomić instalatora: ${e.localizedMessage}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showAppDetailsDialog(item: RepoAppItem) {
        val sb = StringBuilder()
        sb.append("Repozytorium: ${item.repoFullName}\n")
        if (item.releaseTag.isNotBlank()) {
            sb.append("Wersja na GitHubie: ${item.releaseTag}\n")
        }
        if (!item.installedPackageName.isNullOrBlank()) {
            sb.append("Pakiet na radiu: ${item.installedPackageName}")
            if (!item.installedVersionName.isNullOrBlank()) {
                sb.append(" (v${item.installedVersionName})")
            }
            sb.append("\n")
        }
        if (item.apkAssets.isNotEmpty()) {
            sb.append("Plik APK: ${item.apkAssets.joinToString(", ") { "${it.name} (${AppAdapter.formatSize(it.sizeBytes)})" }}\n")
        }
        if (item.releaseBody.isNotBlank()) {
            sb.append("\nOpis wydania:\n").append(item.releaseBody.trim())
        } else if (item.repoDescription.isNotBlank()) {
            sb.append("\nOpis:\n").append(item.repoDescription.trim())
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(item.displayName)
            .setMessage(sb.toString())
            .setNegativeButton("Zamknij", null)

        if (item.apkAssets.size > 1) {
            builder.setPositiveButton("Wybierz plik APK") { _, _ ->
                val names = item.apkAssets.map { "${it.name} (${AppAdapter.formatSize(it.sizeBytes)})" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Wybierz plik do instalacji")
                    .setItems(names) { _, which ->
                        startDownloadAndInstall(item, item.apkAssets[which])
                    }
                    .show()
            }
        } else if (item.primaryApk != null) {
            val actionLabel = when (item.installStatus) {
                InstallStatus.UPDATE_AVAILABLE -> "Aktualizuj"
                InstallStatus.INSTALLED -> "Przeinstaluj"
                else -> "Zainstaluj"
            }
            builder.setPositiveButton(actionLabel) { _, _ ->
                startDownloadAndInstall(item, item.primaryApk!!)
            }
        }

        if (item.repoHtmlUrl.isNotBlank()) {
            builder.setNeutralButton("Otwórz na GitHubie") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.repoHtmlUrl)))
                }
            }
        }

        builder.show()
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etOwner = view.findViewById<EditText>(R.id.etOwner)
        val etToken = view.findViewById<EditText>(R.id.etToken)
        val switchShowWithoutApk = view.findViewById<SwitchCompat>(R.id.switchShowWithoutApk)
        val tvRateLimitInfo = view.findViewById<TextView>(R.id.tvRateLimitInfo)
        val btnClearCache = view.findViewById<MaterialButton>(R.id.btnClearCache)

        etOwner.setText(prefs.githubOwner)
        etToken.setText(prefs.githubToken)
        switchShowWithoutApk.isChecked = prefs.showReposWithoutApk

        val rateText = if (lastRateLimitRemaining != null && lastRateLimitLimit != null) {
            "Limit GitHub API: pozostało $lastRateLimitRemaining / $lastRateLimitLimit zapytań • Wersja sklepu: ${BuildConfig.VERSION_NAME}"
        } else {
            "Wersja sklepu: ${BuildConfig.VERSION_NAME}"
        }
        tvRateLimitInfo.text = rateText

        btnClearCache.setOnClickListener {
            val deleted = apkDownloader.clearDownloadedApks()
            Toast.makeText(
                this,
                if (deleted > 0) "Usunięto $deleted plików APK" else "Brak zapisanych plików APK",
                Toast.LENGTH_SHORT
            ).show()
        }

        AlertDialog.Builder(this)
            .setTitle("Ustawienia Bartchez Store")
            .setView(view)
            .setPositiveButton("Zapisz i odśwież") { _, _ ->
                prefs.githubOwner = etOwner.text.toString()
                prefs.githubToken = etToken.text.toString()
                prefs.showReposWithoutApk = switchShowWithoutApk.isChecked
                refreshFromGitHub(showSpinner = false)
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    companion object {
        private const val AUTO_REFRESH_INTERVAL_MS = 5 * 60 * 1000L
    }
}
