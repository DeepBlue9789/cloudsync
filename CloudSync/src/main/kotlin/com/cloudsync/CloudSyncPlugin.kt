package com.cloudsync

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import kotlinx.coroutines.*
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

@CloudstreamPlugin
class CloudSyncPlugin : Plugin() {
    var activity: AppCompatActivity? = null

    private var pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var syncJob: Job? = null
    private var periodicSyncJob: Job? = null
    private var pauseDebounceJob: Job? = null
    private var lifecycleCallbacks: android.app.Application.ActivityLifecycleCallbacks? = null
    private var registeredApp: android.app.Application? = null
    private val listenersInitialized = AtomicBoolean(false)

    /** Unique instance ID to prevent leaks when plugin is hot-reloaded */
    private val instanceId = System.identityHashCode(this).toString()

    private fun isCurrentInstance(): Boolean {
        return System.getProperty("CloudSync_Active_Instance") == instanceId
    }

    // ── Sync State ────────────────────────────────────────────────────────────

    /** True when a sync is currently in-flight */
    private val isSyncing = AtomicBoolean(false)

    /** True when another sync has been requested while one is in-flight */
    @Volatile
    private var syncQueued = false

    /** Dirty flag — set when SharedPreferences data changes, cleared after sync */
    @Volatile
    private var isDirty = false

    /** Timestamp of last completed sync (success or not) */
    @Volatile
    private var lastSyncTimestamp = 0L

    /** Minimum interval between syncs in ms. Starts at 15s, increases on rate limit */
    @Volatile
    private var syncMinIntervalMs = 15_000L

    /** Default minimum interval (reset target after successful sync) */
    private val DEFAULT_MIN_INTERVAL_MS = 15_000L

    /** Maximum backoff interval (5 minutes) */
    private val MAX_BACKOFF_INTERVAL_MS = 300_000L

    /** Periodic sync tick interval */
    private val PERIODIC_TICK_MS = 20_000L

    /**
     * Debounce time for detecting player pause (silence in position updates).
     * Increased to 5s to avoid false-positives during source-switching, where the
     * player releases and reloads (stopping position updates momentarily).
     */
    private val PAUSE_DEBOUNCE_MS = 5_000L

    /** Count of started activities — when this drops to 0, app went to background */
    @Volatile
    private var startedActivityCount = 0

    /** Last known episode/season key for episode-change detection */
    @Volatile
    private var lastKnownEpisodeKey = ""

    /** Whether position keys are actively being updated (playback in progress) */
    @Volatile
    private var isPlaybackActive = false

    /**
     * Timestamp of the last position-reset-to-zero event. When a video source is
     * switched, the player releases and reloads, briefly writing position=0 to prefs
     * before resuming. If a pause-debounce fires and the last position reset was
     * recent (within 6s), it is a source switch, NOT a user pause — skip the sync.
     */
    @Volatile
    private var lastPositionResetMs = 0L

    /** The last observed playback position in ms (for detecting resets to 0) */
    @Volatile
    private var lastObservedPositionMs = -1L

    companion object {
        private const val TAG = "CloudSync"
        internal const val CREDS_KEY = "CLOUDSYNC_CREDENTIALS"
        internal const val LAST_SYNC_KEY = "CLOUDSYNC_LAST_SYNC"
        internal const val LAST_SYNC_RESULT_KEY = "CLOUDSYNC_LAST_RESULT"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingUIRefresh = AtomicBoolean(false)
        private var activeInstanceRef: WeakReference<CloudSyncPlugin>? = null

        /**
         * Ensure sync listeners are started after first-time configuration or import.
         */
        fun ensureSyncListenersStarted(context: Context) {
            activeInstanceRef?.get()?.ensureSyncListeners(context)
        }

        /**
         * Get current sync credentials.
         */
        fun getCredentials(): SyncCredentials {
            return getKey<SyncCredentials>(CREDS_KEY) ?: SyncCredentials()
        }

        /**
         * Save sync credentials.
         */
        fun saveCredentials(creds: SyncCredentials) {
            setKey(CREDS_KEY, creds)
        }

        /**
         * Get last sync timestamp.
         */
        fun getLastSyncTime(): Long {
            return getKey<Long>(LAST_SYNC_KEY) ?: 0L
        }

        /**
         * Save last sync result for display.
         */
        fun saveLastSyncResult(result: SyncResult) {
            setKey(LAST_SYNC_KEY, result.timestamp)
            setKey(LAST_SYNC_RESULT_KEY, result.message)
        }

        fun getLastSyncMessage(): String {
            return getKey<String>(LAST_SYNC_RESULT_KEY) ?: "Never synced"
        }

        /**
         * Trigger CloudStream's UI reload events on the main thread so that
         * freshly synced Continue Watching and Bookmarks appear immediately
         * without requiring a tab switch or app restart.
         *
         * We intentionally fire bookmarksUpdatedEvent (which calls
         * HomeViewModel.reloadStored() -> loadResumeWatching() + loadStoredData())
         * and reloadLibraryEvent instead of reloadHomeEvent (which forces a slow,
         * unnecessary full network reload of the homepage provider).
         *
         * If no observers are registered yet (cold-start race where HomeViewModel
         * hasn't initialized), pendingUIRefresh is set so MainActivity.onResume
         * retries automatically.
         */
        fun triggerUIRefresh(retryIfNoObserver: Boolean = true) {
            val fire = Runnable {
                var delivered = false
                try {
                    val bookmarksObservers = MainActivity.bookmarksUpdatedEvent.size
                    if (bookmarksObservers > 0) {
                        MainActivity.bookmarksUpdatedEvent.invoke(true)
                        delivered = true
                        Log.d(TAG, "Triggered bookmarksUpdatedEvent ($bookmarksObservers observers)")
                    } else {
                        Log.d(TAG, "bookmarksUpdatedEvent has 0 observers yet — deferring refresh")
                    }
                    if (MainActivity.reloadLibraryEvent.size > 0) {
                        MainActivity.reloadLibraryEvent.invoke(true)
                        Log.d(TAG, "Triggered reloadLibraryEvent")
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Direct UI event invoke failed, trying reflection: ${e.message}")
                    delivered = triggerUIRefreshViaReflection()
                }

                if (delivered) {
                    pendingUIRefresh.set(false)
                } else if (retryIfNoObserver) {
                    pendingUIRefresh.set(true)
                    // Retry shortly in case HomeViewModel finishes init right after plugin load
                    mainHandler.postDelayed({
                        if (pendingUIRefresh.get()) {
                            triggerUIRefresh(retryIfNoObserver = false)
                        }
                    }, 1500L)
                }
            }

            if (Looper.myLooper() == Looper.getMainLooper()) {
                fire.run()
            } else {
                mainHandler.post(fire)
            }
        }

        private fun triggerUIRefreshViaReflection(): Boolean {
            return try {
                val mainActivityClass = Class.forName("com.lagradost.cloudstream3.MainActivity")
                val companionField = mainActivityClass.getDeclaredField("Companion")
                companionField.isAccessible = true
                val companion = companionField.get(null) ?: return false

                var anyInvoked = false
                for (eventName in listOf("bookmarksUpdatedEvent", "reloadLibraryEvent")) {
                    var eventObj: Any? = null
                    try {
                        val getterName = "get" + eventName.replaceFirstChar { it.uppercase() }
                        eventObj = companion.javaClass.getMethod(getterName).invoke(companion)
                    } catch (_: Exception) {
                        try {
                            val eventField = mainActivityClass.getDeclaredField(eventName)
                            eventField.isAccessible = true
                            eventObj = eventField.get(null)
                        } catch (_: Exception) {
                            try {
                                val eventField = companion.javaClass.getDeclaredField(eventName)
                                eventField.isAccessible = true
                                eventObj = eventField.get(companion)
                            } catch (_: Exception) {}
                        }
                    }

                    if (eventObj != null) {
                        try {
                            val invokeMethod = eventObj.javaClass.getMethod("invoke", Any::class.java)
                            invokeMethod.invoke(eventObj, true)
                            anyInvoked = true
                            Log.d(TAG, "Triggered $eventName via reflection")
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not invoke $eventName: ${e.message}")
                        }
                    }
                }
                anyInvoked
            } catch (e: Exception) {
                Log.e(TAG, "Failed reflection UI refresh: ${e.message}")
                false
            }
        }
    }

    override fun load(context: Context) {
        // Register this instance as the single active instance
        System.setProperty("CloudSync_Active_Instance", instanceId)
        activeInstanceRef = WeakReference(this)

        activity = context as? AppCompatActivity

        // Register the CloudSync MainAPI provider
        registerMainAPI(CloudSync(this))

        // Bind the settings panel launcher
        this.openSettings = { ctx ->
            CloudSyncSettings.showSettingsDialog(ctx)
        }

        Log.d(TAG, "CloudSync v12 plugin loaded")

        // Always register lifecycle callbacks so deferred UI refresh and optional
        // donation popup dismissal work even before sync is configured.
        setupLifecycleCallbacks(context)

        // Start optional startup donation popup scan immediately if we have an Activity
        activity?.let { act ->
            DonationPopupDismisser.startStartupScan(act)
        }

        // Auto-sync on plugin load (app open) via unified dispatcher so UI refresh
        // and rate-limit/coalescing logic always run consistently.
        val creds = getCredentials()
        if (creds.isConfigured()) {
            ensureSyncListeners(context)
            if (creds.syncOnOpen) {
                pluginScope.launch {
                    delay(1500) // Allow app UI and HomeViewModel to settle
                    if (!isCurrentInstance()) return@launch
                    val ctx = CloudStreamApp.context ?: activity ?: return@launch
                    Log.d(TAG, "Auto-sync on app open...")
                    requestSync(ctx, "app_open", force = true)
                }
            }
        }
    }

    /**
     * Lazily start SharedPreferences and periodic sync listeners if configured.
     * Safe to call multiple times (guarded by listenersInitialized).
     */
    private fun ensureSyncListeners(context: Context) {
        if (!getCredentials().isConfigured()) return
        if (listenersInitialized.compareAndSet(false, true)) {
            setupSharedPrefsListener(context)    // Triggers 1, 5 (pause + episode change)
            startPeriodicSync(context)           // Trigger 4 (every 20s, dirty-flag gated)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // TRIGGER 1 & 5: SharedPreferences Listener
    // Detects player pause (debounce on position silence) and episode changes.
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Listen for SharedPreferences changes. Handles two sync triggers:
     *
     * Trigger 1 (Player Pause): When video_pos_dur keys update, we start a 5-second
     * debounce timer. Each new position update resets the timer. When updates stop
     * (player paused), the timer fires and triggers a sync. A source-switch guard
     * suppresses false-positive syncs caused by player releases during source changes.
     *
     * Trigger 5 (Episode Change): When result_episode or result_season keys change,
     * trigger an immediate sync — the user switched episodes.
     */
    private fun setupSharedPrefsListener(context: Context) {
        val creds = getCredentials()
        if (!creds.autoSync) return

        try {
            val prefs = context.getSharedPrefs()

            prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPrefs, key ->
                if (!isCurrentInstance()) {
                    sharedPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
                    pluginScope.cancel()
                    return@OnSharedPreferenceChangeListener
                }
                if (key == null) return@OnSharedPreferenceChangeListener

                when {
                    // ── Playback position changed (video_pos_dur) ──
                    key.contains("video_pos_dur") -> {
                        isDirty = true
                        isPlaybackActive = true

                        // Detect position resets to 0 (source switch / player reload).
                        // video_pos_dur is stored as "positionMs/durationMs" or just a long.
                        // We read the raw value to check if position reset to 0.
                        try {
                            val rawValue = sharedPrefs.all[key]
                            val posMs: Long? = when (rawValue) {
                                is Long -> rawValue
                                is Int -> rawValue.toLong()
                                is String -> rawValue.toLongOrNull() ?: rawValue.substringBefore('/').toLongOrNull()
                                else -> null
                            }
                            if (posMs != null && posMs <= 0L && lastObservedPositionMs > 3000L) {
                                // Position jumped to 0 from a non-zero value → source switch
                                lastPositionResetMs = System.currentTimeMillis()
                                Log.d(TAG, "Position reset to 0 detected (source switch guard set)")
                            }
                            if (posMs != null && posMs > 0L) {
                                lastObservedPositionMs = posMs
                            }
                        } catch (_: Exception) {}

                        // Trigger 1: Debounce — sync when position stops updating (pause)
                        // Using 5s debounce to avoid false-positives during source-switching.
                        pauseDebounceJob?.cancel()
                        pauseDebounceJob = pluginScope.launch {
                            delay(PAUSE_DEBOUNCE_MS)
                            // If we get here, position hasn't updated for 5s.
                            // Check whether a recent position-reset suggests a source switch.
                            val timeSinceReset = System.currentTimeMillis() - lastPositionResetMs
                            if (timeSinceReset < (PAUSE_DEBOUNCE_MS + 3_000L)) {
                                // Position reset recently → this is a source switch, not a user pause.
                                Log.d(TAG, "[Trigger 1] Skipping pause sync — source switch detected (reset ${timeSinceReset}ms ago)")
                                isPlaybackActive = false
                                return@launch
                            }
                            isPlaybackActive = false
                            Log.d(TAG, "[Trigger 1] Player pause detected (position silence for ${PAUSE_DEBOUNCE_MS / 1000}s)")
                            requestSync(context, "player_pause", force = true)
                        }
                    }

                    // ── Episode or season changed ──
                    key.contains("result_episode") || key.contains("result_season") -> {
                        val newKey = key
                        if (newKey != lastKnownEpisodeKey) {
                            lastKnownEpisodeKey = newKey
                            isDirty = true
                            Log.d(TAG, "[Trigger 5] Episode/season changed: $key")
                            requestSync(context, "episode_change", force = true)
                        }
                    }

                    // ── Resume watching / watch state changes ──
                    key.contains("result_resume_watching") ||
                    key.contains("result_watch_state") -> {
                        isDirty = true
                        Log.d(TAG, "Data changed (will sync on next trigger): $key")
                    }
                }
            }

            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            Log.d(TAG, "SharedPreferences listener registered (Triggers 1 & 5)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set up SharedPreferences listener: ${e.message}")
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // TRIGGER 2 & 3: Lifecycle Callbacks
    // Detects app going to background (which covers player close + app exit).
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Register ActivityLifecycleCallbacks to detect app going to background.
     *
     * IMPORTANT: In Cloudstream, the player (GeneratorPlayer) is a Fragment
     * embedded inside MainActivity — NOT a separate Activity. There is no
     * dedicated "player Activity" that gets started/stopped during streaming.
     * The only separate player Activity is DownloadedPlayerActivity (offline).
     *
     * Therefore, we cannot detect "player closed" by watching for an activity
     * whose name contains "player" — that never fires during streaming.
     *
     * Instead, we:
     *   - Trigger 2 (Player/app close): sync whenever ANY activity count drops
     *     to 0 (app fully backgrounded), because that always means the player
     *     has stopped. We set isDirty=true to ensure a sync fires.
     *   - Trigger 3 (DownloadedPlayerActivity): detect offline player stopping
     *     by its exact class name for completeness.
     *   - Trigger 4 (onActivityPaused): when MainActivity is paused with dirty
     *     data (e.g., user pressed home), sync immediately.
     */
    private fun setupLifecycleCallbacks(context: Context) {
        try {
            val app = (context as? android.app.Activity)?.application
                ?: (context.applicationContext as? android.app.Application)
                ?: return

            lifecycleCallbacks = object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: android.app.Activity) {
                    if (!isCurrentInstance()) return
                    startedActivityCount++
                }

                override fun onActivityStopped(activity: android.app.Activity) {
                    if (!isCurrentInstance()) {
                        registeredApp?.unregisterActivityLifecycleCallbacks(this)
                        return
                    }
                    startedActivityCount--

                    val creds = getCredentials()
                    if (!creds.isConfigured() || !creds.syncOnPlaybackEnd) {
                        if (startedActivityCount <= 0) startedActivityCount = 0
                        return
                    }

                    val activityName = activity.javaClass.simpleName

                    // Trigger 2a: DownloadedPlayerActivity stopped (offline player)
                    if (activityName == "DownloadedPlayerActivity") {
                        isDirty = true
                        Log.d(TAG, "[Trigger 2] DownloadedPlayerActivity stopped")
                        requestSync(activity.applicationContext, "offline_player_close", force = true)
                    }

                    // Trigger 2b / 3: Entire app went to background
                    if (startedActivityCount <= 0) {
                        startedActivityCount = 0
                        // Always mark dirty when app backgrounds — player was likely active
                        isDirty = true
                        Log.d(TAG, "[Trigger 3] App fully backgrounded via ${activityName}")
                        requestSync(activity.applicationContext, "app_background", force = true)
                    }
                }

                override fun onActivityPaused(activity: android.app.Activity) {
                    if (!isCurrentInstance()) return
                    val creds = getCredentials()
                    if (!creds.isConfigured() || !creds.syncOnPlaybackEnd) return
                    // Sync when MainActivity is paused with dirty data
                    // (covers: user pressed Home while watching, or system killed app)
                    val activityName = activity.javaClass.simpleName
                    if (activityName == "MainActivity" && isDirty) {
                        Log.d(TAG, "[Trigger 3] MainActivity paused with dirty data")
                        requestSync(activity.applicationContext, "main_pause", force = true)
                    }
                }

                override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}

                override fun onActivityResumed(activity: android.app.Activity) {
                    if (!isCurrentInstance()) {
                        registeredApp?.unregisterActivityLifecycleCallbacks(this)
                        return
                    }
                    val activityName = activity.javaClass.simpleName
                    if (activityName == "MainActivity") {
                        // Replay any UI refresh that fired before HomeViewModel was ready
                        if (pendingUIRefresh.get()) {
                            Log.d(TAG, "MainActivity resumed with pending UI refresh — triggering now")
                            triggerUIRefresh(retryIfNoObserver = false)
                        }
                        // Opt-in startup scan to dismiss donation popups (no-op when disabled)
                        DonationPopupDismisser.startStartupScan(activity)
                    }
                }

                override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
                override fun onActivityDestroyed(activity: android.app.Activity) {}
            }

            app.registerActivityLifecycleCallbacks(lifecycleCallbacks)
            registeredApp = app
            Log.d(TAG, "Lifecycle callbacks registered (Triggers 2 & 3 + UI refresh + popup guard)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set up lifecycle callbacks: ${e.message}")
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // TRIGGER 4: Periodic Sync (every ~20 seconds, dirty-flag gated)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Start a coroutine that ticks every 20 seconds. On each tick:
     * - If dirty flag is set AND enough time has passed since last sync → sync.
     * - If not dirty → skip (no API call).
     *
     * This avoids burning through the GitHub rate limit (5000/hr authenticated)
     * while still ensuring progress is saved regularly during active use.
     */
    private fun startPeriodicSync(context: Context) {
        val creds = getCredentials()
        if (!creds.autoSync) return

        periodicSyncJob?.cancel()
        periodicSyncJob = pluginScope.launch {
            // Initial delay to let app settle
            delay(10_000)
            Log.d(TAG, "Periodic sync timer started (${PERIODIC_TICK_MS / 1000}s interval)")

            while (isActive) {
                if (!isCurrentInstance()) {
                    pluginScope.cancel()
                    break
                }
                delay(PERIODIC_TICK_MS)

                if (!isDirty) {
                    continue  // Nothing changed, skip
                }

                val elapsed = System.currentTimeMillis() - lastSyncTimestamp
                if (elapsed < syncMinIntervalMs) {
                    Log.d(TAG, "[Trigger 4] Periodic tick: dirty but throttled (${elapsed/1000}s < ${syncMinIntervalMs/1000}s)")
                    continue
                }

                Log.d(TAG, "[Trigger 4] Periodic sync — dirty data, ${elapsed/1000}s since last sync")
                requestSync(context, "periodic")
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // UNIFIED SYNC DISPATCHER
    // All 5 triggers funnel through here.
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Central sync request handler. Enforces:
     * 1. Minimum interval between syncs (adjustable for backoff).
     * 2. Coalescing — if a sync is in-flight, queue exactly one follow-up.
     * 3. Dirty flag — cleared on successful sync.
     *
     * @param context Android context
     * @param trigger Name of the trigger for logging
     */
    private fun requestSync(context: Context, trigger: String, force: Boolean = false) {
        // Check minimum interval
        if (!force) {
            val elapsed = System.currentTimeMillis() - lastSyncTimestamp
            if (elapsed < syncMinIntervalMs) {
                Log.d(TAG, "Sync request ($trigger) throttled: ${elapsed/1000}s < ${syncMinIntervalMs/1000}s minimum")
                // Don't clear dirty flag — it will be picked up on next opportunity
                return
            }
        }

        // If already syncing, queue one follow-up
        if (isSyncing.get()) {
            syncQueued = true
            Log.d(TAG, "Sync request ($trigger) queued — sync already in-flight")
            return
        }

        // Cancel any pending scheduled sync to avoid double-fire
        syncJob?.cancel()
        syncJob = pluginScope.launch {
            executeSync(context, trigger)
        }
    }

    /**
     * Execute a sync with rate-limit awareness and exponential backoff.
     * Uses fullSyncWithRateInfo to detect 429/403 responses and adjust intervals.
     */
    private suspend fun executeSync(context: Context, trigger: String) {
        if (!isSyncing.compareAndSet(false, true)) {
            syncQueued = true
            return
        }

        var keepGoing: Boolean
        do {
            syncQueued = false
            try {
                val creds = getCredentials()
                if (!creds.isConfigured()) {
                    syncQueued = false
                    return
                }

                val ctx = CloudStreamApp.context ?: context
                Log.d(TAG, "Executing sync (trigger: $trigger)...")

                val (result, backoffSeconds) = if (creds.syncMethod == "pocketbase") {
                    PocketBaseSyncManager.fullSyncWithRateInfo(ctx, creds)
                } else {
                    GitHubSyncManager.fullSyncWithRateInfo(ctx, creds)
                }
                lastSyncTimestamp = System.currentTimeMillis()
                saveLastSyncResult(result)

                if (backoffSeconds > 0) {
                    // Rate limited — apply exponential backoff
                    val newInterval = (backoffSeconds * 1000L).coerceAtMost(MAX_BACKOFF_INTERVAL_MS)
                    syncMinIntervalMs = newInterval
                    Log.w(TAG, "Rate limited! Backoff interval set to ${newInterval/1000}s")
                    // Keep dirty flag so we retry on next opportunity
                } else if (result.success) {
                    // Success — clear dirty flag and reset backoff
                    isDirty = false
                    syncMinIntervalMs = DEFAULT_MIN_INTERVAL_MS
                    Log.d(TAG, "Sync ($trigger) success: ${result.message}")

                    if (result.itemsPulled > 0 || trigger == "app_open") {
                        triggerUIRefresh()
                    }

                    if (creds.showSyncToasts) {
                        withContext(Dispatchers.Main) {
                            showToast("☁️ Auto-Sync: ${result.message}")
                        }
                    }
                } else {
                    // Non-rate-limit error
                    Log.e(TAG, "Sync ($trigger) failed: ${result.message}")
                }
            } catch (e: Exception) {
                if (e is CancellationException) {
                    syncQueued = false
                    throw e
                }
                Log.e(TAG, "Sync ($trigger) error: ${e.message}")
            } finally {
                keepGoing = syncQueued
                if (!keepGoing) {
                    isSyncing.set(false)
                }
            }
        } while (keepGoing)
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // CLEANUP
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Called automatically by CloudStream when the plugin is unloaded,
     * reloaded, or updated.
     */
    override fun beforeUnload() {
        super.beforeUnload()
        cleanup()
    }

    /**
     * Clean up when plugin is unloaded.
     */
    fun cleanup() {
        try {
            DonationPopupDismisser.stop()
            syncJob?.cancel()
            periodicSyncJob?.cancel()
            pauseDebounceJob?.cancel()
            pluginScope.cancel()

            // Unregister prefs listener
            prefsListener?.let { listener ->
                try {
                    val ctx = CloudStreamApp.context ?: activity
                    ctx?.getSharedPrefs()?.unregisterOnSharedPreferenceChangeListener(listener)
                } catch (_: Exception) {}
            }
            prefsListener = null

            // Unregister lifecycle callbacks
            lifecycleCallbacks?.let { callbacks ->
                registeredApp?.unregisterActivityLifecycleCallbacks(callbacks)
            }
            lifecycleCallbacks = null
            registeredApp = null

            Log.d(TAG, "CloudSync plugin cleaned up")
        } catch (e: Exception) {
            Log.e(TAG, "Cleanup error: ${e.message}")
        }
    }

    private fun showToast(message: String) {
        val ctx = CloudStreamApp.context ?: activity ?: return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        }
    }
}
