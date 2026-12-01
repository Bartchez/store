package com.bartchez.store.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bartchez.store.R
import com.bartchez.store.model.InstallStatus
import com.bartchez.store.model.RepoAppItem
import com.google.android.material.button.MaterialButton
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

class AppAdapter(
    private val onPrimaryAction: (RepoAppItem) -> Unit,
    private val onSecondaryAction: (RepoAppItem) -> Unit,
    private val onCardClick: (RepoAppItem) -> Unit
) : RecyclerView.Adapter<AppAdapter.AppViewHolder>() {

    private var items: List<RepoAppItem> = emptyList()

    fun submitList(newItems: List<RepoAppItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun updateItem(repoFullName: String, transform: (RepoAppItem) -> RepoAppItem) {
        val index = items.indexOfFirst { it.repoFullName == repoFullName }
        if (index == -1) return
        val mutable = items.toMutableList()
        mutable[index] = transform(mutable[index])
        items = mutable
        notifyItemChanged(index, PAYLOAD_PROGRESS)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_app_card, parent, false)
        return AppViewHolder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_PROGRESS)) {
            holder.bindProgressAndButtons(items[position])
        } else {
            holder.bind(items[position])
        }
    }

    inner class AppViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivAppIcon: ImageView = itemView.findViewById(R.id.ivAppIcon)
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvAvatar)
        private val tvAppName: TextView = itemView.findViewById(R.id.tvAppName)
        private val tvMeta: TextView = itemView.findViewById(R.id.tvMeta)
        private val tvStatusBadge: TextView = itemView.findViewById(R.id.tvStatusBadge)
        private val tvDescription: TextView = itemView.findViewById(R.id.tvDescription)
        private val layoutProgress: LinearLayout = itemView.findViewById(R.id.layoutProgress)
        private val tvProgressText: TextView = itemView.findViewById(R.id.tvProgressText)
        private val progressDownload: ProgressBar = itemView.findViewById(R.id.progressDownload)
        private val btnPrimary: MaterialButton = itemView.findViewById(R.id.btnPrimary)
        private val btnSecondary: MaterialButton = itemView.findViewById(R.id.btnSecondary)

        fun bind(item: RepoAppItem) {
            val ctx = itemView.context

            tvAppName.text = item.displayName
            tvDescription.text = item.summaryText

            // Icon or initials avatar
            if (item.appIcon != null) {
                ivAppIcon.setImageDrawable(item.appIcon)
                ivAppIcon.visibility = View.VISIBLE
                tvAvatar.visibility = View.GONE
            } else {
                ivAppIcon.visibility = View.GONE
                tvAvatar.visibility = View.VISIBLE
                tvAvatar.text = buildInitials(item.displayName)
                tvAvatar.backgroundTintList = ColorStateList.valueOf(pickAvatarColor(item.repoName))
            }

            // Metadata line: version • size • date
            val metaParts = mutableListOf<String>()
            if (item.releaseTag.isNotBlank()) metaParts.add(item.releaseTag)
            item.primaryApk?.let { apk ->
                if (apk.sizeBytes > 0L) metaParts.add(formatSize(apk.sizeBytes))
            }
            val dateStr = formatDate(item.releasePublishedAt.ifBlank { item.pushedAt })
            if (dateStr.isNotBlank()) metaParts.add(dateStr)
            if (item.installedVersionName?.isNotBlank() == true) {
                metaParts.add("lokalnie: ${item.installedVersionName}")
            }
            tvMeta.text = metaParts.joinToString(" • ").ifBlank { item.repoName }

            // Status badge
            when (item.installStatus) {
                InstallStatus.INSTALLED -> {
                    tvStatusBadge.setText(R.string.status_installed)
                    tvStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_green))
                    tvStatusBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_green_bg)
                    )
                }
                InstallStatus.UPDATE_AVAILABLE -> {
                    tvStatusBadge.setText(R.string.status_update)
                    tvStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_amber))
                    tvStatusBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_amber_bg)
                    )
                }
                InstallStatus.NOT_INSTALLED -> {
                    tvStatusBadge.setText(R.string.status_not_installed)
                    tvStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                    tvStatusBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_neutral_bg)
                    )
                }
                InstallStatus.NO_APK -> {
                    tvStatusBadge.setText(R.string.status_no_apk)
                    tvStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                    tvStatusBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_neutral_bg)
                    )
                }
            }

            itemView.setOnClickListener { onCardClick(item) }
            bindProgressAndButtons(item)
        }

        fun bindProgressAndButtons(item: RepoAppItem) {
            val ctx = itemView.context

            if (item.isDownloading) {
                layoutProgress.visibility = View.VISIBLE
                progressDownload.progress = item.downloadProgress
                tvProgressText.text = item.downloadStatusText ?: "Pobieranie... ${item.downloadProgress}%"

                btnPrimary.isEnabled = true
                btnPrimary.setText(R.string.action_cancel)
                btnPrimary.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.accent_red)
                )
                btnSecondary.visibility = View.GONE
                btnPrimary.setOnClickListener { onPrimaryAction(item) }
                return
            }

            layoutProgress.visibility = View.GONE

            when (item.installStatus) {
                InstallStatus.NOT_INSTALLED -> {
                    btnPrimary.isEnabled = true
                    btnPrimary.setText(R.string.action_install)
                    btnPrimary.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_blue)
                    )
                    btnSecondary.visibility = View.GONE
                }
                InstallStatus.UPDATE_AVAILABLE -> {
                    btnPrimary.isEnabled = true
                    btnPrimary.setText(R.string.action_update)
                    btnPrimary.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_amber)
                    )
                    btnSecondary.visibility = View.VISIBLE
                    btnSecondary.setText(R.string.action_open)
                }
                InstallStatus.INSTALLED -> {
                    btnPrimary.isEnabled = true
                    btnPrimary.setText(R.string.action_open)
                    btnPrimary.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_green)
                    )
                    btnSecondary.visibility = View.VISIBLE
                    btnSecondary.setText(R.string.action_reinstall)
                }
                InstallStatus.NO_APK -> {
                    btnPrimary.isEnabled = false
                    btnPrimary.setText(R.string.status_no_apk)
                    btnPrimary.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.accent_neutral_bg)
                    )
                    btnSecondary.visibility = View.GONE
                }
            }

            btnPrimary.setOnClickListener { onPrimaryAction(item) }
            btnSecondary.setOnClickListener { onSecondaryAction(item) }
        }
    }

    companion object {
        private const val PAYLOAD_PROGRESS = "progress"

        private val AVATAR_COLORS = intArrayOf(
            Color.parseColor("#2563EB"),
            Color.parseColor("#0D9488"),
            Color.parseColor("#7C3AED"),
            Color.parseColor("#D97706"),
            Color.parseColor("#DB2777"),
            Color.parseColor("#0284C7"),
            Color.parseColor("#059669")
        )

        private val DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.getDefault())
                .withZone(ZoneId.systemDefault())

        fun buildInitials(name: String): String {
            val words = name.trim().split(Regex("[\\s_-]+")).filter { it.isNotBlank() }
            return when {
                words.size >= 2 -> "${words[0].first().uppercaseChar()}${words[1].first().uppercaseChar()}"
                words.size == 1 && words[0].length >= 2 -> words[0].substring(0, 2).uppercase(Locale.getDefault())
                words.size == 1 -> words[0].uppercase(Locale.getDefault())
                else -> "AP"
            }
        }

        fun pickAvatarColor(seed: String): Int {
            return AVATAR_COLORS[abs(seed.hashCode()) % AVATAR_COLORS.size]
        }

        fun formatSize(bytes: Long): String {
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1.0) {
                String.format(Locale.US, "%.1f MB", mb)
            } else {
                val kb = bytes / 1024.0
                String.format(Locale.US, "%.0f KB", kb)
            }
        }

        fun formatDate(iso: String): String {
            if (iso.isBlank()) return ""
            return runCatching {
                DATE_FORMATTER.format(Instant.parse(iso))
            }.getOrDefault("")
        }
    }
}
