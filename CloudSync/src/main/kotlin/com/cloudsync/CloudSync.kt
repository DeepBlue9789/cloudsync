package com.cloudsync

import android.os.Handler
import android.os.Looper
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink

/**
 * CloudSync MainAPI — a live, multi-section dashboard inside CloudStream.
 *
 * Sections:
 * 1. Sync Status & Quick Actions (triggers sync or opens settings right from the card)
 * 2. Synced Continue Watching preview (shows actual synced items with posters)
 */
class CloudSync(val plugin: CloudSyncPlugin) : MainAPI() {
    override var name = "CloudSync"
    override var supportedTypes = setOf(TvType.Others)
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override var mainUrl = "https://github.com/DeepBlue9789/cloudsync"

    override val mainPage = mainPageOf(
        "dashboard" to "☁️ CloudSync Dashboard"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return null

        val creds = CloudSyncPlugin.getCredentials()
        val ctx = CloudStreamApp.context ?: plugin.activity
        val lists = mutableListOf<HomePageList>()

        if (!creds.isConfigured()) {
            val setupItems = listOf(
                newMovieSearchResponse("⚙️ Tap to Open CloudSync Settings", "$mainUrl/action/settings", TvType.Others),
                newMovieSearchResponse("1️⃣ GitHub Gist: Token with 'gist' scope", "$mainUrl/setup/github", TvType.Others),
                newMovieSearchResponse("2️⃣ Or self-host with PocketBase", "$mainUrl/setup/pocketbase", TvType.Others),
                newMovieSearchResponse("3️⃣ Paste credentials & tap Setup & Sync", "$mainUrl/setup/done", TvType.Others)
            )
            lists.add(HomePageList("🚀 Quick Setup", setupItems, isHorizontalImages = false))
        } else {
            val lastSync = CloudSyncPlugin.getLastSyncTime()
            val lastMessage = CloudSyncPlugin.getLastSyncMessage()
            val timeAgo = formatTimeAgo(lastSync)
            val methodLabel = if (creds.syncMethod == "pocketbase") "PocketBase" else "GitHub Gist"

            val statusItems = mutableListOf<SearchResponse>(
                newMovieSearchResponse(
                    "✅ $methodLabel • $timeAgo",
                    "$mainUrl/status",
                    TvType.Others
                ),
                newMovieSearchResponse(
                    "⚡ Sync Now",
                    "$mainUrl/action/sync",
                    TvType.Others
                ),
                newMovieSearchResponse(
                    "⚙️ Settings",
                    "$mainUrl/action/settings",
                    TvType.Others
                ),
                newMovieSearchResponse(
                    "📊 $lastMessage",
                    "$mainUrl/result",
                    TvType.Others
                ),
                newMovieSearchResponse(
                    "📱 ${creds.deviceName} (${creds.deviceId.ifBlank { "id" }})",
                    "$mainUrl/device",
                    TvType.Others
                )
            )

            if (ctx != null) {
                try {
                    val summary = LocalDataManager.getSyncSummary(ctx)
                    statusItems.add(
                        newMovieSearchResponse(
                            "📦 ${summary["playbackPositions"]} pos • ${summary["watchHistory"]} list • ${summary["resumeWatching"]} resume",
                            "$mainUrl/data",
                            TvType.Others
                        )
                    )
                } catch (e: Exception) {
                    Log.w("CloudSync", "Could not get data summary: ${e.message}")
                }
            }

            lists.add(HomePageList("☁️ Sync Status & Actions", statusItems, isHorizontalImages = false))

            // Show a real preview of synced Continue Watching items (with posters & episode badges)
            if (ctx != null) {
                try {
                    val resumeEntries = LocalDataManager.readAllResumeWatching(ctx)
                        .values
                        .sortedByDescending { it.lastUpdated }
                        .take(20)

                    if (resumeEntries.isNotEmpty()) {
                        val resumeCards = resumeEntries.map { entry ->
                            val epLabel = when {
                                entry.season != null && entry.episode != null -> "S${entry.season} E${entry.episode}"
                                entry.episode != null -> "Ep ${entry.episode}"
                                else -> null
                            }
                            val displayTitle = if (epLabel != null && entry.name.isNotBlank()) {
                                "${entry.name} ($epLabel)"
                            } else {
                                entry.name.ifBlank { entry.apiName.ifBlank { "Synced item" } }
                            }
                            newMovieSearchResponse(
                                displayTitle,
                                "$mainUrl/resume/${entry.parentId ?: entry.id ?: entry.name.hashCode()}",
                                TvType.Others
                            ) {
                                this.posterUrl = entry.posterUrl
                            }
                        }
                        lists.add(
                            HomePageList(
                                "▶️ Synced Continue Watching (${resumeEntries.size})",
                                resumeCards,
                                isHorizontalImages = false
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.w("CloudSync", "Could not load resume preview: ${e.message}")
                }
            }
        }

        return newHomePageResponse(
            list = lists,
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse>? = null

    override suspend fun load(url: String): LoadResponse? {
        val creds = CloudSyncPlugin.getCredentials()
        val ctx = CloudStreamApp.context ?: plugin.activity

        // Handle interactive action cards directly from the dashboard
        if (url.endsWith("/action/settings")) {
            val uiCtx = plugin.activity ?: ctx
            if (uiCtx != null) {
                Handler(Looper.getMainLooper()).post {
                    try {
                        CloudSyncSettings.showSettingsDialog(uiCtx)
                    } catch (e: Exception) {
                        Log.e("CloudSync", "Failed to open settings from dashboard: ${e.message}")
                    }
                }
            }
            return newMovieLoadResponse(
                "Opening CloudSync Settings…",
                url,
                TvType.Others,
                url
            ) {
                this.plot = "CloudSync settings dialog opened. You can also access it anytime from Settings → Extensions → CloudSync."
            }
        }

        if (url.endsWith("/action/sync") && creds.isConfigured() && ctx != null) {
            val result = if (creds.syncMethod == "pocketbase") {
                PocketBaseSyncManager.fullSync(ctx, creds)
            } else {
                GitHubSyncManager.fullSync(ctx, creds)
            }
            CloudSyncPlugin.saveLastSyncResult(result)
            if (result.success) {
                CloudSyncPlugin.triggerUIRefresh()
            }
            return newMovieLoadResponse(
                if (result.success) "✅ Sync Complete" else "❌ Sync Failed",
                url,
                TvType.Others,
                url
            ) {
                this.plot = buildString {
                    appendLine(result.message)
                    appendLine()
                    appendLine("Pulled: ${result.itemsPulled} • Pushed: ${result.itemsPushed}")
                    appendLine("Updated: ${formatTimeAgo(result.timestamp)}")
                }
            }
        }

        val summaryText = if (ctx != null) {
            try {
                val s = LocalDataManager.getSyncSummary(ctx)
                "Positions: ${s["playbackPositions"]} | Watchlist: ${s["watchHistory"]} | Resume: ${s["resumeWatching"]} | Prefs: ${s["preferences"]}"
            } catch (_: Exception) {
                "Unavailable"
            }
        } else "Unavailable"

        return newMovieLoadResponse(
            "CloudSync — Cross-Device Sync",
            url,
            TvType.Others,
            url
        ) {
            this.plot = buildString {
                if (!creds.isConfigured()) {
                    appendLine("CloudSync is not configured yet.")
                    appendLine()
                    appendLine("• GitHub Gist: Create a classic PAT with 'gist' scope.")
                    appendLine("• PocketBase: Enter your server URL, email, password, and collection.")
                    appendLine()
                    appendLine("Open Settings → Extensions → CloudSync (or tap the Settings card) to get started.")
                } else {
                    val provider = if (creds.syncMethod == "pocketbase") "PocketBase" else "GitHub Gist"
                    appendLine("Provider: $provider")
                    appendLine("Device: ${creds.deviceName} (${creds.deviceId})")
                    appendLine("Last sync: ${formatTimeAgo(CloudSyncPlugin.getLastSyncTime())}")
                    appendLine("Result: ${CloudSyncPlugin.getLastSyncMessage()}")
                    appendLine()
                    appendLine("Local data: $summaryText")
                    appendLine()
                    appendLine("Toggles:")
                    appendLine("• Auto-Sync: ${if (creds.autoSync) "ON" else "OFF"}")
                    appendLine("• Sync on Open: ${if (creds.syncOnOpen) "ON" else "OFF"}")
                    appendLine("• Sync on Pause/Exit: ${if (creds.syncOnPlaybackEnd) "ON" else "OFF"}")
                    appendLine("• Auto-Dismiss Donation Popups: ${if (creds.autoDismissDonationPopups) "ON" else "OFF"}")
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = false

    private fun formatTimeAgo(timestamp: Long): String {
        if (timestamp <= 0L) return "Never"
        val diff = System.currentTimeMillis() - timestamp
        return when {
            diff < 60_000 -> "Just now"
            diff < 3_600_000 -> "${diff / 60_000}m ago"
            diff < 86_400_000 -> "${diff / 3_600_000}h ago"
            else -> "${diff / 86_400_000}d ago"
        }
    }
}
