package com.cloudsync

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Modern, TV/D-pad-friendly Settings UI for CloudSync (aligned with CloudStream v4.9+).
 *
 * Improvements:
 * - Live status card + 4-tile synced data stats grid (Positions, History, Resume, Prefs)
 * - Inline progress bar & feedback banner inside the dialog
 * - Test Connection button (validates without overwriting saved credentials)
 * - Show/Hide password toggle for GitHub token & PocketBase password
 * - Editable PocketBase collection field
 * - RippleDrawable + D-pad focus highlight states across all controls
 * - Styled dark dialogs for Export, Import, and Reset
 * - Collapsible Advanced / Backup & Transfer section
 */
object CloudSyncSettings {
    private const val TAG = "CloudSync-Settings"
    private val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    // ── Design Tokens ──────────────────────────────────────────────────────────
    private val CLR_BG = Color.parseColor("#0D0F14")
    private val CLR_SURFACE = Color.parseColor("#161922")
    private val CLR_SURFACE2 = Color.parseColor("#1F2330")
    private val CLR_ACCENT = Color.parseColor("#6C63FF")
    private val CLR_ACCENT2 = Color.parseColor("#A79EFF")
    private val CLR_ACCENT_SOFT = Color.parseColor("#246C63FF")
    private val CLR_RIPPLE = Color.parseColor("#33FFFFFF")
    private val CLR_SUCCESS = Color.parseColor("#4ADE80")
    private val CLR_SUCCESS_BG = Color.parseColor("#1A4ADE80")
    private val CLR_DANGER = Color.parseColor("#F87171")
    private val CLR_DANGER_BG = Color.parseColor("#1AF87171")
    private val CLR_WARN = Color.parseColor("#FBBF24")
    private val CLR_TEXT = Color.parseColor("#F3F4F8")
    private val CLR_TEXT_SEC = Color.parseColor("#9BA1B4")
    private val CLR_TEXT_HINT = Color.parseColor("#5A6075")
    private val CLR_DIVIDER = Color.parseColor("#262B3B")

    // ═══════════════════════════════════════════════════════════════════════════
    // SYNC OPERATIONS
    // ═══════════════════════════════════════════════════════════════════════════

    fun testConnection(creds: SyncCredentials, onResult: (SyncResult) -> Unit) {
        settingsScope.launch {
            val result = try {
                if (creds.syncMethod == "pocketbase") {
                    val token = PocketBaseApiClient.authenticate(creds)
                    if (token == null) {
                        SyncResult(false, "PocketBase authentication failed. Check URL, email, and password.")
                    } else {
                        val existing = PocketBaseApiClient.findExistingRecord(creds, token)
                        if (existing != null) {
                            SyncResult(true, "Connected to PocketBase (existing record found).")
                        } else {
                            SyncResult(true, "Authenticated with PocketBase (new record will be created on setup).")
                        }
                    }
                } else {
                    val valid = GitHubApiClient.validateToken(creds.token)
                    if (!valid) {
                        SyncResult(false, "Invalid GitHub token. Ensure it has 'gist' scope.")
                    } else {
                        val existing = GitHubApiClient.findExistingGist(creds.token)
                        if (existing != null) {
                            SyncResult(true, "Connected to GitHub (existing sync gist found).")
                        } else {
                            SyncResult(true, "GitHub token valid (new private gist will be created on setup).")
                        }
                    }
                }
            } catch (e: Exception) {
                SyncResult(false, "Connection error: ${e.message}")
            }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    fun setupAndSync(
        context: Context,
        creds: SyncCredentials,
        onResult: (SyncResult) -> Unit
    ) {
        settingsScope.launch {
            try {
                if (creds.syncMethod == "pocketbase") {
                    withContext(Dispatchers.Main) { showToast("Validating PocketBase credentials...") }

                    val token = PocketBaseApiClient.authenticate(creds)
                    if (token == null) {
                        val result = SyncResult(false, "Invalid PocketBase credentials.")
                        withContext(Dispatchers.Main) { onResult(result) }
                        return@launch
                    }

                    val existingDeviceId = CloudSyncPlugin.getCredentials().deviceId
                        .ifBlank { GitHubSyncManager.generateDeviceId() }

                    var recordId = PocketBaseApiClient.findExistingRecord(creds, token)
                    if (recordId == null) {
                        val initialPayload = SyncPayload(
                            version = 1,
                            lastSync = System.currentTimeMillis(),
                            deviceId = existingDeviceId,
                            deviceName = creds.deviceName
                        )
                        recordId = PocketBaseApiClient.createRecord(creds, token, initialPayload)
                    }

                    if (recordId == null) {
                        val result = SyncResult(false, "Failed to create/find sync record.")
                        withContext(Dispatchers.Main) { onResult(result) }
                        return@launch
                    }

                    val newCreds = creds.copy(
                        pbRecordId = recordId,
                        deviceId = existingDeviceId,
                        autoSync = true,
                        syncOnOpen = true,
                        syncOnPlaybackEnd = true
                    )
                    CloudSyncPlugin.saveCredentials(newCreds)

                    val syncResult = PocketBaseSyncManager.fullSync(context, newCreds)
                    CloudSyncPlugin.saveLastSyncResult(syncResult)
                    CloudSyncPlugin.ensureSyncListenersStarted(context)
                    withContext(Dispatchers.Main) {
                        if (syncResult.success) CloudSyncPlugin.triggerUIRefresh()
                        onResult(syncResult)
                    }
                } else {
                    withContext(Dispatchers.Main) { showToast("Validating GitHub token...") }
                    val isValid = GitHubApiClient.validateToken(creds.token)
                    if (!isValid) {
                        val result = SyncResult(false, "Invalid GitHub token. Make sure it has 'gist' scope.")
                        withContext(Dispatchers.Main) { onResult(result) }
                        return@launch
                    }

                    val existingDeviceId = CloudSyncPlugin.getCredentials().deviceId
                        .ifBlank { GitHubSyncManager.generateDeviceId() }

                    var gistId = GitHubApiClient.findExistingGist(creds.token)
                    if (gistId == null) {
                        val initialPayload = SyncPayload(
                            version = 1,
                            lastSync = System.currentTimeMillis(),
                            deviceId = existingDeviceId,
                            deviceName = creds.deviceName
                        )
                        gistId = GitHubApiClient.createGist(creds.token, initialPayload)
                    }

                    if (gistId == null) {
                        val result = SyncResult(false, "Failed to create/find sync gist.")
                        withContext(Dispatchers.Main) { onResult(result) }
                        return@launch
                    }

                    val newCreds = creds.copy(
                        gistId = gistId,
                        deviceId = existingDeviceId,
                        autoSync = true,
                        syncOnOpen = true,
                        syncOnPlaybackEnd = true
                    )
                    CloudSyncPlugin.saveCredentials(newCreds)

                    val syncResult = GitHubSyncManager.fullSync(context, newCreds)
                    CloudSyncPlugin.saveLastSyncResult(syncResult)
                    CloudSyncPlugin.ensureSyncListenersStarted(context)
                    withContext(Dispatchers.Main) {
                        if (syncResult.success) CloudSyncPlugin.triggerUIRefresh()
                        onResult(syncResult)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Setup error: ${e.message}")
                val result = SyncResult(false, "Setup failed: ${e.message}")
                withContext(Dispatchers.Main) { onResult(result) }
            }
        }
    }

    fun manualSync(context: Context, onResult: (SyncResult) -> Unit) {
        settingsScope.launch {
            try {
                val creds = CloudSyncPlugin.getCredentials()
                if (!creds.isConfigured()) {
                    val result = SyncResult(false, "Not configured. Set up credentials first.")
                    withContext(Dispatchers.Main) { onResult(result) }
                    return@launch
                }

                val result = if (creds.syncMethod == "pocketbase") {
                    PocketBaseSyncManager.fullSync(context, creds)
                } else {
                    GitHubSyncManager.fullSync(context, creds)
                }

                CloudSyncPlugin.saveLastSyncResult(result)
                withContext(Dispatchers.Main) {
                    if (result.success) {
                        CloudSyncPlugin.triggerUIRefresh()
                        if (creds.showSyncToasts) showToast("☁️ ${result.message}")
                    } else {
                        showToast("❌ ${result.message}")
                    }
                    onResult(result)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Manual sync error: ${e.message}")
                withContext(Dispatchers.Main) {
                    onResult(SyncResult(false, "Sync failed: ${e.message}"))
                }
            }
        }
    }

    fun forcePull(context: Context, onResult: (SyncResult) -> Unit) {
        settingsScope.launch {
            try {
                val creds = CloudSyncPlugin.getCredentials()
                if (!creds.isConfigured()) {
                    withContext(Dispatchers.Main) { onResult(SyncResult(false, "Not configured")) }
                    return@launch
                }
                val result = if (creds.syncMethod == "pocketbase") {
                    PocketBaseSyncManager.pullOnly(context, creds)
                } else {
                    GitHubSyncManager.pullOnly(context, creds)
                }
                CloudSyncPlugin.saveLastSyncResult(result)
                withContext(Dispatchers.Main) {
                    if (result.success) CloudSyncPlugin.triggerUIRefresh()
                    onResult(result)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onResult(SyncResult(false, "Pull failed: ${e.message}")) }
            }
        }
    }

    fun forcePush(context: Context, onResult: (SyncResult) -> Unit) {
        settingsScope.launch {
            try {
                val creds = CloudSyncPlugin.getCredentials()
                if (!creds.isConfigured()) {
                    withContext(Dispatchers.Main) { onResult(SyncResult(false, "Not configured")) }
                    return@launch
                }
                val result = if (creds.syncMethod == "pocketbase") {
                    PocketBaseSyncManager.pushOnly(context, creds)
                } else {
                    GitHubSyncManager.pushOnly(context, creds)
                }
                CloudSyncPlugin.saveLastSyncResult(result)
                withContext(Dispatchers.Main) { onResult(result) }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onResult(SyncResult(false, "Push failed: ${e.message}")) }
            }
        }
    }

    fun updatePreferences(
        autoSync: Boolean? = null,
        syncOnOpen: Boolean? = null,
        syncOnPlaybackEnd: Boolean? = null,
        showSyncToasts: Boolean? = null,
        autoDismissDonationPopups: Boolean? = null,
        deviceName: String? = null
    ) {
        val current = CloudSyncPlugin.getCredentials()
        val updated = current.copy(
            autoSync = autoSync ?: current.autoSync,
            syncOnOpen = syncOnOpen ?: current.syncOnOpen,
            syncOnPlaybackEnd = syncOnPlaybackEnd ?: current.syncOnPlaybackEnd,
            showSyncToasts = showSyncToasts ?: current.showSyncToasts,
            autoDismissDonationPopups = autoDismissDonationPopups ?: current.autoDismissDonationPopups,
            deviceName = deviceName ?: current.deviceName
        )
        CloudSyncPlugin.saveCredentials(updated)
    }

    fun resetSync(context: Context) {
        val creds = CloudSyncPlugin.getCredentials()
        if (creds.isConfigured() && creds.hasGist()) {
            settingsScope.launch {
                try { GitHubApiClient.deleteGist(creds.token, creds.gistId) }
                catch (e: Exception) { Log.w(TAG, "Failed to delete gist: ${e.message}") }
            }
        }
        DonationPopupDismisser.stop()
        CloudSyncPlugin.saveCredentials(SyncCredentials())
        showToast("CloudSync reset complete")
    }

    fun exportConfigString(): String? {
        val creds = CloudSyncPlugin.getCredentials()
        if (!creds.isConfigured()) return null
        return try {
            val json = mapper.writeValueAsString(creds)
            Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "Export failed: ${e.message}")
            null
        }
    }

    fun importConfigString(
        context: Context,
        encoded: String,
        onResult: (SyncResult) -> Unit
    ) {
        settingsScope.launch {
            try {
                val json = String(Base64.decode(encoded.trim(), Base64.NO_WRAP), Charsets.UTF_8)
                val newCreds = mapper.readValue(json, SyncCredentials::class.java)
                if (!newCreds.isConfigured()) {
                    withContext(Dispatchers.Main) { onResult(SyncResult(false, "Invalid config string")) }
                    return@launch
                }
                val finalCreds = newCreds.copy(
                    deviceId = CloudSyncPlugin.getCredentials().deviceId.ifBlank { GitHubSyncManager.generateDeviceId() }
                )
                CloudSyncPlugin.saveCredentials(finalCreds)
                CloudSyncPlugin.ensureSyncListenersStarted(context)
                val syncResult = if (finalCreds.syncMethod == "pocketbase") {
                    PocketBaseSyncManager.fullSync(context, finalCreds)
                } else {
                    GitHubSyncManager.fullSync(context, finalCreds)
                }
                CloudSyncPlugin.saveLastSyncResult(syncResult)
                withContext(Dispatchers.Main) {
                    if (syncResult.success) CloudSyncPlugin.triggerUIRefresh()
                    onResult(syncResult)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Import failed: ${e.message}")
                withContext(Dispatchers.Main) { onResult(SyncResult(false, "Import failed: ${e.message}")) }
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // MODERN SETTINGS DIALOG
    // ═══════════════════════════════════════════════════════════════════════════

    fun showSettingsDialog(context: Context) {
        val creds = CloudSyncPlugin.getCredentials()

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(CLR_BG, dpF(context, 18))
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        }

        val scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(context, 16)
            setPadding(p, dp(context, 12), p, dp(context, 20))
        }

        // ── Header with close button ──────────────────────────────────────────
        var dialogRef: AlertDialog? = null
        root.addView(buildHeader(context) { dialogRef?.dismiss() })
        root.addView(spacer(context, 14))

        // ── Inline Feedback Banner (hidden until an action runs) ──────────────
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            indeterminateTintList = ColorStateList.valueOf(CLR_ACCENT2)
        }
        val bannerText = TextView(context).apply {
            textSize = 12f
            setTextColor(CLR_TEXT)
            visibility = View.GONE
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        root.addView(progressBar)
        root.addView(bannerText)
        root.addView(spacer(context, 10))

        // ── Live Status Card ──────────────────────────────────────────────────
        val statusDot = View(context)
        val statusLabel = TextView(context)
        val methodBadge = TextView(context)
        val statusDetail = TextView(context)
        val statusDevice = TextView(context)
        root.addView(buildStatusCard(context, statusDot, statusLabel, methodBadge, statusDetail, statusDevice))
        root.addView(spacer(context, 10))

        // ── 4-Tile Synced Data Stats Grid ─────────────────────────────────────
        val posCount = TextView(context)
        val histCount = TextView(context)
        val resumeCount = TextView(context)
        val prefCount = TextView(context)
        root.addView(buildStatsRow(context, posCount, histCount, resumeCount, prefCount))
        root.addView(spacer(context, 18))

        fun refreshStatusUI() {
            val latest = CloudSyncPlugin.getCredentials()
            val configured = latest.isConfigured()
            val lastSync = CloudSyncPlugin.getLastSyncTime()
            val lastMsg = CloudSyncPlugin.getLastSyncMessage()

            statusDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (configured) CLR_SUCCESS else CLR_TEXT_HINT)
            }
            statusLabel.text = if (configured) "Connected" else "Not Configured"
            statusLabel.setTextColor(if (configured) CLR_SUCCESS else CLR_TEXT_SEC)
            methodBadge.visibility = if (configured) View.VISIBLE else View.GONE
            methodBadge.text = if (latest.syncMethod == "pocketbase") "POCKETBASE" else "GITHUB GIST"

            val timeStr = formatTimeAgo(lastSync)
            statusDetail.text = if (lastSync > 0) "Last sync: $timeStr  •  $lastMsg"
            else "Configure a provider below and tap Setup & Sync"

            if (configured && latest.deviceName.isNotBlank()) {
                statusDevice.visibility = View.VISIBLE
                statusDevice.text = "Device: ${latest.deviceName}  •  ID: ${latest.deviceId.ifBlank { "pending" }}"
            } else {
                statusDevice.visibility = View.GONE
            }

            settingsScope.launch {
                val summary = try {
                    LocalDataManager.getSyncSummary(CloudStreamApp.context ?: context)
                } catch (_: Exception) {
                    emptyMap()
                }
                withContext(Dispatchers.Main) {
                    posCount.text = (summary["playbackPositions"] ?: 0).toString()
                    histCount.text = (summary["watchHistory"] ?: 0).toString()
                    resumeCount.text = (summary["resumeWatching"] ?: 0).toString()
                    prefCount.text = (summary["preferences"] ?: 0).toString()
                }
            }
        }

        fun showBusy(message: String) {
            progressBar.visibility = View.VISIBLE
            bannerText.visibility = View.VISIBLE
            bannerText.text = message
            bannerText.setTextColor(CLR_ACCENT2)
            bannerText.background = roundedBorderDrawable(context, CLR_ACCENT_SOFT, CLR_ACCENT, dpF(context, 10))
        }

        fun showBannerResult(success: Boolean, message: String) {
            progressBar.visibility = View.GONE
            bannerText.visibility = View.VISIBLE
            bannerText.text = if (success) "✓  $message" else "✕  $message"
            bannerText.setTextColor(if (success) CLR_SUCCESS else CLR_DANGER)
            bannerText.background = roundedBorderDrawable(
                context,
                if (success) CLR_SUCCESS_BG else CLR_DANGER_BG,
                if (success) CLR_SUCCESS else CLR_DANGER,
                dpF(context, 10)
            )
        }

        // ── Quick Actions (top-level when configured) ─────────────────────────
        val syncBtn = buildPrimaryButton(context, "⚡  Sync Now").apply {
            isEnabled = creds.isConfigured()
            alpha = if (creds.isConfigured()) 1f else 0.45f
        }
        val refreshUiBtn = buildSecondaryButton(context, "↻  Refresh Home")
        val quickRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(syncBtn, LinearLayout.LayoutParams(0, dp(context, 46), 1f).apply { rightMargin = dp(context, 8) })
            addView(refreshUiBtn, LinearLayout.LayoutParams(0, dp(context, 46), 1f))
        }
        root.addView(quickRow)
        root.addView(spacer(context, 20))

        // ── Sync Provider Section ─────────────────────────────────────────────
        root.addView(sectionLabel(context, "SYNC PROVIDER"))
        root.addView(spacer(context, 8))

        val rbGithub = buildRadioPill(context, "GitHub Gist", creds.syncMethod != "pocketbase")
        val rbPocketbase = buildRadioPill(context, "PocketBase", creds.syncMethod == "pocketbase")
        val providerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(rbGithub, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(context, 8) })
            addView(rbPocketbase, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(providerRow)
        root.addView(spacer(context, 12))

        // ── Credentials Card ──────────────────────────────────────────────────
        val credsCard = buildCard(context)

        credsCard.addView(fieldLabel(context, "Device Name"))
        val deviceInput = buildInput(context, creds.deviceName.ifBlank { Build.MODEL }, "Living Room TV / Phone")
        credsCard.addView(deviceInput)
        credsCard.addView(spacer(context, 12))

        // GitHub fields
        val ghContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        ghContainer.addView(fieldLabel(context, "GitHub Personal Access Token ('gist' scope)"))
        val (tokenRow, tokenInput) = buildSecretInput(context, creds.token, "ghp_xxxxxxxxxxxxxxxx")
        ghContainer.addView(tokenRow)
        credsCard.addView(ghContainer)

        // PocketBase fields
        val pbContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        pbContainer.addView(fieldLabel(context, "PocketBase Server URL"))
        val pbUrlInput = buildInput(
            context, creds.pbUrl, "https://pb.example.com",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        pbContainer.addView(pbUrlInput)
        pbContainer.addView(spacer(context, 10))

        pbContainer.addView(fieldLabel(context, "Collection Name"))
        val pbCollectionInput = buildInput(context, creds.pbCollection.ifBlank { "cloudsync" }, "cloudsync")
        pbContainer.addView(pbCollectionInput)
        pbContainer.addView(spacer(context, 10))

        pbContainer.addView(fieldLabel(context, "Email / Identity"))
        val pbEmailInput = buildInput(
            context, creds.pbEmail, "user@example.com",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        )
        pbContainer.addView(pbEmailInput)
        pbContainer.addView(spacer(context, 10))

        pbContainer.addView(fieldLabel(context, "Password"))
        val (pbPassRow, pbPasswordInput) = buildSecretInput(context, creds.pbPassword, "••••••••")
        pbContainer.addView(pbPassRow)
        credsCard.addView(pbContainer)

        credsCard.addView(spacer(context, 14))
        val testBtn = buildOutlineButton(context, "Test Connection")
        val saveBtn = buildPrimaryButton(context, "Save & Sync")
        val credBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(testBtn, LinearLayout.LayoutParams(0, dp(context, 44), 1f).apply { rightMargin = dp(context, 8) })
            addView(saveBtn, LinearLayout.LayoutParams(0, dp(context, 44), 1f))
        }
        credsCard.addView(credBtnRow)

        root.addView(credsCard)
        root.addView(spacer(context, 20))

        fun syncProviderVisibility() {
            val isPb = rbPocketbase.isChecked
            ghContainer.visibility = if (!isPb) View.VISIBLE else View.GONE
            pbContainer.visibility = if (isPb) View.VISIBLE else View.GONE
            updatePillStyle(context, rbGithub, !isPb)
            updatePillStyle(context, rbPocketbase, isPb)
        }
        syncProviderVisibility()
        rbGithub.setOnClickListener { rbPocketbase.isChecked = false; rbGithub.isChecked = true; syncProviderVisibility() }
        rbPocketbase.setOnClickListener { rbGithub.isChecked = false; rbPocketbase.isChecked = true; syncProviderVisibility() }

        // ── Sync Behaviour Section ────────────────────────────────────────────
        root.addView(sectionLabel(context, "SYNC BEHAVIOUR"))
        root.addView(spacer(context, 8))

        val behavCard = buildCard(context)
        val autoSyncSwitch = buildModernSwitch(context, "Real-time Auto-Sync",
            "Dirty-checked sync every 20s during playback", creds.autoSync)
        val syncOnOpenSwitch = buildModernSwitch(context, "Sync on App Open",
            "Pull latest progress & refresh Continue Watching on launch", creds.syncOnOpen)
        val syncOnPauseSwitch = buildModernSwitch(context, "Sync on Pause / Exit",
            "Push exact position when pausing or leaving player", creds.syncOnPlaybackEnd)
        val toastsSwitch = buildModernSwitch(context, "Show Sync Toasts",
            "Brief on-screen notification after background syncs", creds.showSyncToasts)

        behavCard.addView(autoSyncSwitch)
        behavCard.addView(divider(context))
        behavCard.addView(syncOnOpenSwitch)
        behavCard.addView(divider(context))
        behavCard.addView(syncOnPauseSwitch)
        behavCard.addView(divider(context))
        behavCard.addView(toastsSwitch)
        root.addView(behavCard)
        root.addView(spacer(context, 18))

        // ── Startup Extras ────────────────────────────────────────────────────
        root.addView(sectionLabel(context, "EXTRAS"))
        root.addView(spacer(context, 8))

        val extrasCard = buildCard(context)
        val dismissPopupsSwitch = buildModernSwitch(
            context,
            "Auto-Dismiss Donation Popups",
            "Best-effort dismisses startup donation dialogs (e.g. StreamPlay)",
            creds.autoDismissDonationPopups
        )
        extrasCard.addView(dismissPopupsSwitch)
        root.addView(extrasCard)
        root.addView(spacer(context, 18))

        // ── Collapsible Backup, Transfer & Reset Section ──────────────────────
        val advancedToggle = TextView(context).apply {
            text = "▸  BACKUP, TRANSFER & RESET"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CLR_ACCENT2)
            letterSpacing = 0.10f
            isFocusable = true
            isClickable = true
            background = focusableSurface(context, Color.TRANSPARENT, CLR_ACCENT, dpF(context, 10))
            setPadding(dp(context, 8), dp(context, 10), dp(context, 8), dp(context, 10))
        }
        val advancedContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val pushBtn = buildOutlineButton(context, "Backup (Push)").apply {
            isEnabled = creds.isConfigured()
            alpha = if (creds.isConfigured()) 1f else 0.45f
        }
        val pullBtn = buildOutlineButton(context, "Restore (Pull)").apply {
            isEnabled = creds.isConfigured()
            alpha = if (creds.isConfigured()) 1f else 0.45f
        }
        val backupRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pushBtn, LinearLayout.LayoutParams(0, dp(context, 44), 1f).apply { rightMargin = dp(context, 8) })
            addView(pullBtn, LinearLayout.LayoutParams(0, dp(context, 44), 1f))
        }

        val exportBtn = buildOutlineButton(context, "Export Config").apply {
            isEnabled = creds.isConfigured()
            alpha = if (creds.isConfigured()) 1f else 0.45f
        }
        val importBtn = buildOutlineButton(context, "Import Config")
        val transferRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(exportBtn, LinearLayout.LayoutParams(0, dp(context, 44), 1f).apply { rightMargin = dp(context, 8) })
            addView(importBtn, LinearLayout.LayoutParams(0, dp(context, 44), 1f))
        }

        val resetBtn = buildDangerButton(context, "Reset & Clear Credentials")

        advancedContainer.addView(spacer(context, 8))
        advancedContainer.addView(backupRow)
        advancedContainer.addView(spacer(context, 8))
        advancedContainer.addView(transferRow)
        advancedContainer.addView(spacer(context, 14))
        advancedContainer.addView(resetBtn)

        advancedToggle.setOnClickListener {
            val expanding = advancedContainer.visibility != View.VISIBLE
            advancedContainer.visibility = if (expanding) View.VISIBLE else View.GONE
            advancedToggle.text = if (expanding) "▾  BACKUP, TRANSFER & RESET" else "▸  BACKUP, TRANSFER & RESET"
        }

        root.addView(advancedToggle)
        root.addView(advancedContainer)

        scrollView.addView(root)
        outer.addView(scrollView)

        val dialog = AlertDialog.Builder(context)
            .setView(outer)
            .create()
        dialogRef = dialog
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setDimAmount(0.75f)
        dialog.show()
        dialog.window?.setLayout(
            (context.resources.displayMetrics.widthPixels * 0.94f).toInt()
                .coerceAtMost(dp(context, 560)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        refreshStatusUI()

        // ── Wire Listeners ────────────────────────────────────────────────────
        fun getSwitch(row: View) = row.tag as? Switch

        getSwitch(autoSyncSwitch)?.setOnCheckedChangeListener { _, c -> updatePreferences(autoSync = c) }
        getSwitch(syncOnOpenSwitch)?.setOnCheckedChangeListener { _, c -> updatePreferences(syncOnOpen = c) }
        getSwitch(syncOnPauseSwitch)?.setOnCheckedChangeListener { _, c -> updatePreferences(syncOnPlaybackEnd = c) }
        getSwitch(toastsSwitch)?.setOnCheckedChangeListener { _, c -> updatePreferences(showSyncToasts = c) }
        getSwitch(dismissPopupsSwitch)?.setOnCheckedChangeListener { _, c ->
            updatePreferences(autoDismissDonationPopups = c)
            if (c && context is android.app.Activity) {
                DonationPopupDismisser.startStartupScan(context)
            } else if (!c) {
                DonationPopupDismisser.stop()
            }
        }

        fun buildDraftCreds(): SyncCredentials {
            val current = CloudSyncPlugin.getCredentials()
            val syncMethod = if (rbPocketbase.isChecked) "pocketbase" else "github"
            return current.copy(
                deviceName = deviceInput.text.toString().trim().ifBlank { Build.MODEL },
                syncMethod = syncMethod,
                token = tokenInput.text.toString().trim(),
                pbUrl = pbUrlInput.text.toString().trim(),
                pbCollection = pbCollectionInput.text.toString().trim().ifBlank { "cloudsync" },
                pbEmail = pbEmailInput.text.toString().trim(),
                pbPassword = pbPasswordInput.text.toString().trim()
            )
        }

        fun validateDraft(draft: SyncCredentials): String? {
            return if (draft.syncMethod == "pocketbase") {
                when {
                    draft.pbUrl.isEmpty() -> "Please enter your PocketBase URL"
                    draft.pbEmail.isEmpty() -> "Please enter your PocketBase email"
                    draft.pbPassword.isEmpty() -> "Please enter your PocketBase password"
                    else -> null
                }
            } else {
                if (draft.token.isEmpty()) "Please enter a GitHub token" else null
            }
        }

        fun enableConfiguredActions(enabled: Boolean) {
            val a = if (enabled) 1f else 0.45f
            listOf(syncBtn, pushBtn, pullBtn, exportBtn).forEach {
                it.isEnabled = enabled
                it.alpha = a
            }
        }

        refreshUiBtn.setOnClickListener {
            CloudSyncPlugin.triggerUIRefresh()
            refreshStatusUI()
            showBannerResult(true, "Triggered Continue Watching & Library refresh")
        }

        testBtn.setOnClickListener {
            val draft = buildDraftCreds()
            val err = validateDraft(draft)
            if (err != null) {
                showBannerResult(false, err)
                return@setOnClickListener
            }
            testBtn.isEnabled = false
            showBusy("Testing connection…")
            testConnection(draft) { result ->
                testBtn.isEnabled = true
                showBannerResult(result.success, result.message)
            }
        }

        saveBtn.setOnClickListener {
            val draft = buildDraftCreds()
            val err = validateDraft(draft)
            if (err != null) {
                showBannerResult(false, err)
                return@setOnClickListener
            }
            saveBtn.isEnabled = false
            showBusy("Validating & running initial sync…")
            setupAndSync(context, draft) { result ->
                saveBtn.isEnabled = true
                showBannerResult(result.success, result.message)
                enableConfiguredActions(CloudSyncPlugin.getCredentials().isConfigured())
                refreshStatusUI()
            }
        }

        syncBtn.setOnClickListener {
            syncBtn.isEnabled = false
            showBusy("Syncing with cloud…")
            manualSync(context) { result ->
                syncBtn.isEnabled = true
                showBannerResult(result.success, result.message)
                refreshStatusUI()
            }
        }

        pushBtn.setOnClickListener {
            pushBtn.isEnabled = false
            showBusy("Backing up to cloud…")
            forcePush(context) { result ->
                pushBtn.isEnabled = true
                showBannerResult(result.success, result.message)
                refreshStatusUI()
            }
        }

        pullBtn.setOnClickListener {
            pullBtn.isEnabled = false
            showBusy("Restoring from cloud…")
            forcePull(context) { result ->
                pullBtn.isEnabled = true
                showBannerResult(result.success, result.message)
                refreshStatusUI()
            }
        }

        exportBtn.setOnClickListener {
            val configStr = exportConfigString()
            if (configStr == null) {
                showBannerResult(false, "Nothing to export — configure sync first")
                return@setOnClickListener
            }
            showStyledInputDialog(
                context = context,
                title = "Export Config",
                message = "Copy this string and paste it into Import Config on another device.",
                initialText = configStr,
                hint = "",
                positiveLabel = "Copy to Clipboard",
                onConfirm = { value ->
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("CloudSync Config", value))
                    showBannerResult(true, "Config copied to clipboard")
                }
            )
        }

        importBtn.setOnClickListener {
            showStyledInputDialog(
                context = context,
                title = "Import Config",
                message = "Paste the config string exported from your other device.",
                initialText = "",
                hint = "Paste Base64 config string here…",
                positiveLabel = "Import & Sync",
                onConfirm = { encoded ->
                    if (encoded.isBlank()) {
                        showBannerResult(false, "Please paste a config string")
                        return@showStyledInputDialog
                    }
                    showBusy("Importing config & syncing…")
                    importConfigString(context, encoded) { result ->
                        showBannerResult(result.success, result.message)
                        enableConfiguredActions(CloudSyncPlugin.getCredentials().isConfigured())
                        refreshStatusUI()
                    }
                }
            )
        }

        resetBtn.setOnClickListener {
            showStyledConfirmDialog(
                context = context,
                title = "Reset CloudSync?",
                message = "This clears saved credentials on this device. Your local CloudStream watch history stays intact.",
                confirmLabel = "Reset",
                destructive = true,
                onConfirm = {
                    resetSync(context)
                    enableConfiguredActions(false)
                    refreshStatusUI()
                    showBannerResult(true, "CloudSync reset complete")
                }
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // COMPONENT BUILDERS
    // ═══════════════════════════════════════════════════════════════════════════

    private fun buildHeader(context: Context, onClose: () -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#2B2163"), Color.parseColor("#161529"))
            ).apply {
                cornerRadius = dpF(context, 16)
                setStroke(dp(context, 1), Color.parseColor("#386C63FF"))
            }
            setPadding(dp(context, 16), dp(context, 14), dp(context, 12), dp(context, 14))
        }

        val icon = TextView(context).apply {
            text = "☁️"
            textSize = 28f
            setPadding(0, 0, dp(context, 12), 0)
        }

        val titles = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = "CloudSync"
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(CLR_TEXT)
            })
            addView(TextView(context).apply {
                text = "Cross-device sync  •  v12"
                textSize = 11.5f
                setTextColor(CLR_TEXT_SEC)
            })
        }

        val closeBtn = TextView(context).apply {
            text = "✕"
            textSize = 16f
            setTextColor(CLR_TEXT_SEC)
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            background = focusableSurface(context, Color.parseColor("#22FFFFFF"), CLR_ACCENT, dpF(context, 18))
            layoutParams = LinearLayout.LayoutParams(dp(context, 34), dp(context, 34))
            setOnClickListener { onClose() }
        }

        row.addView(icon)
        row.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(closeBtn)
        return row
    }

    private fun buildStatusCard(
        context: Context,
        dot: View,
        statusLbl: TextView,
        methodBadge: TextView,
        detail: TextView,
        device: TextView
    ): View {
        val card = buildCard(context)

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        dot.layoutParams = LinearLayout.LayoutParams(dp(context, 9), dp(context, 9)).apply {
            rightMargin = dp(context, 8)
        }
        statusLbl.textSize = 13.5f
        statusLbl.setTypeface(statusLbl.typeface, Typeface.BOLD)

        methodBadge.apply {
            textSize = 9.5f
            setTextColor(CLR_ACCENT2)
            setTypeface(typeface, Typeface.BOLD)
            background = roundedDrawable(CLR_ACCENT_SOFT, dpF(context, 20))
            setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(context, 8) }
        }

        top.addView(dot)
        top.addView(statusLbl)
        top.addView(methodBadge)

        detail.apply {
            textSize = 12f
            setTextColor(CLR_TEXT_SEC)
        }
        device.apply {
            textSize = 11f
            setTextColor(CLR_TEXT_HINT)
        }

        card.addView(top)
        card.addView(spacer(context, 6))
        card.addView(detail)
        card.addView(spacer(context, 3))
        card.addView(device)
        return card
    }

    private fun buildStatsRow(
        context: Context,
        posTv: TextView,
        histTv: TextView,
        resumeTv: TextView,
        prefTv: TextView
    ): View {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val items = listOf(
            posTv to "Positions",
            histTv to "History",
            resumeTv to "Resume",
            prefTv to "Prefs"
        )
        items.forEachIndexed { idx, (valueView, label) ->
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundedBorderDrawable(context, CLR_SURFACE, CLR_DIVIDER, dpF(context, 12))
                setPadding(dp(context, 6), dp(context, 10), dp(context, 6), dp(context, 10))
                addView(valueView.apply {
                    text = "–"
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(CLR_TEXT)
                    gravity = Gravity.CENTER
                })
                addView(TextView(context).apply {
                    text = label
                    textSize = 10f
                    setTextColor(CLR_TEXT_SEC)
                    gravity = Gravity.CENTER
                })
            }
            row.addView(
                tile,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < items.lastIndex) rightMargin = dp(context, 6)
                }
            )
        }
        return row
    }

    private fun buildSecretInput(
        context: Context,
        value: String,
        hintVal: String
    ): Pair<View, EditText> {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = buildInput(
            context, value, hintVal,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        var visible = false
        val toggle = TextView(context).apply {
            text = "Show"
            textSize = 11.5f
            setTextColor(CLR_ACCENT2)
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            background = focusableSurface(context, CLR_SURFACE2, CLR_ACCENT, dpF(context, 10))
            setPadding(dp(context, 10), dp(context, 10), dp(context, 10), dp(context, 10))
            setOnClickListener {
                visible = !visible
                val sel = input.selectionEnd.coerceAtLeast(0)
                input.inputType = if (visible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                input.setSelection(sel.coerceAtMost(input.text?.length ?: 0))
                text = if (visible) "Hide" else "Show"
            }
        }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(context, 6)
        })
        row.addView(toggle)
        return row to input
    }

    private fun showStyledInputDialog(
        context: Context,
        title: String,
        message: String,
        initialText: String,
        hint: String,
        positiveLabel: String,
        onConfirm: (String) -> Unit
    ) {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBorderDrawable(context, CLR_SURFACE, CLR_DIVIDER, dpF(context, 16))
            setPadding(dp(context, 18), dp(context, 18), dp(context, 18), dp(context, 14))
        }
        box.addView(TextView(context).apply {
            text = title
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CLR_TEXT)
        })
        box.addView(spacer(context, 6))
        box.addView(TextView(context).apply {
            text = message
            textSize = 12.5f
            setTextColor(CLR_TEXT_SEC)
        })
        box.addView(spacer(context, 12))
        val edit = EditText(context).apply {
            setText(initialText)
            this.hint = hint
            setTextColor(CLR_TEXT)
            setHintTextColor(CLR_TEXT_HINT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = false
            maxLines = 6
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            background = roundedBorderDrawable(context, CLR_SURFACE2, CLR_DIVIDER, dpF(context, 10))
        }
        box.addView(edit)
        box.addView(spacer(context, 14))

        val dlg = AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val cancelBtn = buildOutlineButton(context, "Cancel").apply {
            setOnClickListener { dlg.dismiss() }
        }
        val okBtn = buildPrimaryButton(context, positiveLabel).apply {
            setOnClickListener {
                onConfirm(edit.text.toString())
                dlg.dismiss()
            }
        }
        box.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelBtn, LinearLayout.LayoutParams(0, dp(context, 42), 1f).apply { rightMargin = dp(context, 8) })
            addView(okBtn, LinearLayout.LayoutParams(0, dp(context, 42), 1f))
        })
        dlg.show()
    }

    private fun showStyledConfirmDialog(
        context: Context,
        title: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean,
        onConfirm: () -> Unit
    ) {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBorderDrawable(context, CLR_SURFACE, CLR_DIVIDER, dpF(context, 16))
            setPadding(dp(context, 18), dp(context, 18), dp(context, 18), dp(context, 14))
        }
        box.addView(TextView(context).apply {
            text = title
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CLR_TEXT)
        })
        box.addView(spacer(context, 8))
        box.addView(TextView(context).apply {
            text = message
            textSize = 13f
            setTextColor(CLR_TEXT_SEC)
        })
        box.addView(spacer(context, 16))

        val dlg = AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val cancelBtn = buildOutlineButton(context, "Cancel").apply {
            setOnClickListener { dlg.dismiss() }
        }
        val okBtn = (if (destructive) buildDangerButton(context, confirmLabel) else buildPrimaryButton(context, confirmLabel)).apply {
            setOnClickListener {
                onConfirm()
                dlg.dismiss()
            }
        }
        box.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelBtn, LinearLayout.LayoutParams(0, dp(context, 42), 1f).apply { rightMargin = dp(context, 8) })
            addView(okBtn, LinearLayout.LayoutParams(0, dp(context, 42), 1f))
        })
        dlg.show()
    }

    private fun sectionLabel(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CLR_ACCENT2)
            letterSpacing = 0.12f
        }
    }

    private fun fieldLabel(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 11.5f
            setTextColor(CLR_TEXT_SEC)
            setPadding(0, 0, 0, dp(context, 4))
        }
    }

    private fun buildCard(context: Context): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(context, 14)
            setPadding(p, p, p, p)
            background = roundedBorderDrawable(context, CLR_SURFACE, CLR_DIVIDER, dpF(context, 14))
        }
    }

    private fun buildInput(
        context: Context,
        value: String,
        hintVal: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT
    ): EditText {
        return EditText(context).apply {
            this.inputType = inputType
            setText(value)
            hint = hintVal
            textSize = 13.5f
            setTextColor(CLR_TEXT)
            setHintTextColor(CLR_TEXT_HINT)
            isSingleLine = true
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    roundedBorderDrawable(context, CLR_SURFACE2, CLR_ACCENT, dpF(context, 10), dp(context, 2))
                )
                addState(
                    intArrayOf(),
                    roundedBorderDrawable(context, CLR_SURFACE2, CLR_DIVIDER, dpF(context, 10))
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun buildRadioPill(context: Context, label: String, selected: Boolean): RadioButton {
        return RadioButton(context).apply {
            text = label
            isChecked = selected
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            buttonDrawable = null
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(dp(context, 10), dp(context, 11), dp(context, 10), dp(context, 11))
            updatePillStyle(context, this, selected)
        }
    }

    private fun updatePillStyle(context: Context, btn: RadioButton, selected: Boolean) {
        btn.setTextColor(if (selected) Color.WHITE else CLR_TEXT_SEC)
        btn.background = focusableSurface(
            context,
            if (selected) CLR_ACCENT else CLR_SURFACE,
            if (selected) Color.WHITE else CLR_ACCENT,
            dpF(context, 11),
            if (selected) CLR_ACCENT else CLR_DIVIDER
        )
    }

    private fun buildModernSwitch(context: Context, title: String, subtitle: String, checked: Boolean): LinearLayout {
        val sw = Switch(context).apply {
            isChecked = checked
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(CLR_ACCENT2, CLR_TEXT_HINT)
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#666C63FF"), CLR_SURFACE2)
            )
        }

        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = title
                textSize = 13.5f
                setTextColor(CLR_TEXT)
            })
            addView(TextView(context).apply {
                text = subtitle
                textSize = 11f
                setTextColor(CLR_TEXT_SEC)
                setPadding(0, dp(context, 2), 0, 0)
            })
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            background = focusableSurface(context, Color.TRANSPARENT, CLR_ACCENT, dpF(context, 10))
            setPadding(dp(context, 6), dp(context, 8), dp(context, 4), dp(context, 8))
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(context, 8)
            })
            addView(sw)
            tag = sw
            setOnClickListener { sw.isChecked = !sw.isChecked }
        }
    }

    private fun buildPrimaryButton(context: Context, label: String): Button {
        return Button(context).apply {
            text = label
            textSize = 12.5f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = focusableSurface(context, CLR_ACCENT, Color.WHITE, dpF(context, 11), CLR_ACCENT)
            setPadding(dp(context, 10), 0, dp(context, 10), 0)
        }
    }

    private fun buildSecondaryButton(context: Context, label: String): Button {
        return Button(context).apply {
            text = label
            textSize = 12.5f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CLR_ACCENT2)
            background = focusableSurface(context, CLR_SURFACE2, CLR_ACCENT, dpF(context, 11), CLR_DIVIDER)
            setPadding(dp(context, 10), 0, dp(context, 10), 0)
        }
    }

    private fun buildOutlineButton(context: Context, label: String): Button {
        return Button(context).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(CLR_TEXT)
            background = focusableSurface(context, CLR_SURFACE, CLR_ACCENT, dpF(context, 10), CLR_DIVIDER)
            setPadding(dp(context, 10), 0, dp(context, 10), 0)
        }
    }

    private fun buildDangerButton(context: Context, label: String): Button {
        return Button(context).apply {
            text = label
            textSize = 12.5f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(CLR_DANGER)
            background = focusableSurface(context, CLR_DANGER_BG, CLR_DANGER, dpF(context, 11), Color.parseColor("#55F87171"))
            setPadding(dp(context, 10), 0, dp(context, 10), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 44)
            )
        }
    }

    private fun divider(context: Context): View {
        return View(context).apply {
            setBackgroundColor(CLR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1
            ).apply { topMargin = dp(context, 2); bottomMargin = dp(context, 2) }
        }
    }

    private fun spacer(context: Context, heightDp: Int): View {
        return View(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(context, heightDp)
            )
        }
    }

    // ── Drawable Helpers ──────────────────────────────────────────────────────

    private fun roundedDrawable(color: Int, radiusPx: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusPx
        }
    }

    private fun roundedBorderDrawable(
        context: Context,
        fillColor: Int,
        strokeColor: Int,
        radiusPx: Float,
        strokeWidthPx: Int = dp(context, 1)
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = radiusPx
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun focusableSurface(
        context: Context,
        fillColor: Int,
        focusStrokeColor: Int,
        radiusPx: Float,
        defaultStrokeColor: Int = Color.TRANSPARENT
    ): RippleDrawable {
        val stateList = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                roundedBorderDrawable(context, fillColor, focusStrokeColor, radiusPx, dp(context, 2))
            )
            addState(
                intArrayOf(android.R.attr.state_pressed),
                roundedBorderDrawable(context, fillColor, focusStrokeColor, radiusPx, dp(context, 1))
            )
            addState(
                intArrayOf(),
                roundedBorderDrawable(context, fillColor, defaultStrokeColor, radiusPx, dp(context, 1))
            )
        }
        val mask = roundedDrawable(Color.WHITE, radiusPx)
        return RippleDrawable(ColorStateList.valueOf(CLR_RIPPLE), stateList, mask)
    }

    // ── Utility ───────────────────────────────────────────────────────────────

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

    private fun dp(context: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    private fun dpF(context: Context, value: Int): Float = dp(context, value).toFloat()

    private fun showToast(message: String) {
        val ctx = CloudStreamApp.context ?: return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        }
    }
}
