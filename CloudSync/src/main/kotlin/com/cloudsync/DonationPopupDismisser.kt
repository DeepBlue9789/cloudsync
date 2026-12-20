package com.cloudsync

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.lagradost.api.Log
import java.lang.ref.WeakReference

/**
 * Best-effort, opt-in startup watcher that detects and dismisses repetitive
 * donation popups (such as StreamPlay's startup donation dialog) inside
 * CloudStream's process without modifying third-party extensions.
 *
 * Safety measures:
 * - Disabled by default (must be enabled in CloudSync settings).
 * - Only scans for a short window (15s) after MainActivity starts/resumes.
 * - Ignores the main activity window and CloudSync's own dialogs.
 * - Only clicks explicit dismiss/close/later buttons (never donate/pay links).
 * - Falls back to KEYCODE_BACK only when a matched dialog has no clear button.
 */
object DonationPopupDismisser {
    private const val TAG = "CloudSync-Popup"
    private const val SCAN_INTERVAL_MS = 600L
    private const val SCAN_DURATION_MS = 15_000L

    private val handler = Handler(Looper.getMainLooper())
    private var scanRunnable: Runnable? = null
    private var lastDismissAttemptMs = 0L

    private val strongDonationKeywords = listOf(
        "donate",
        "donation",
        "buy me a coffee",
        "buymeacoffee",
        "ko-fi",
        "patreon",
        "paypal",
        "support the developer",
        "support development",
        "support streamplay",
        "keep this project alive",
        "upi id",
        "scan qr to pay",
        "sponsor"
    )

    private val streamPlaySupportKeywords = listOf(
        "support",
        "coffee",
        "tip",
        "upi",
        "fund"
    )

    private val safetyExcludeKeywords = listOf(
        "password",
        "sign in",
        "log in",
        "permission",
        "update available",
        "gist",
        "pocketbase"
    )

    // Ordered by preference — prefer permanent suppress / explicit dismiss actions
    private val dismissButtonLabels = listOf(
        "don't show again",
        "do not show again",
        "don't show",
        "never show",
        "no, thanks",
        "no thanks",
        "not now",
        "maybe later",
        "later",
        "dismiss",
        "close",
        "skip",
        "cancel",
        "got it",
        "ok"
    )

    private val forbiddenButtonKeywords = listOf(
        "donate",
        "pay",
        "support",
        "coffee",
        "ko-fi",
        "patreon",
        "paypal",
        "open",
        "upi",
        "sponsor"
    )

    fun startStartupScan(activity: Activity) {
        if (!CloudSyncPlugin.getCredentials().autoDismissDonationPopups) return

        stop()
        val activityRef = WeakReference(activity)
        val deadline = System.currentTimeMillis() + SCAN_DURATION_MS

        val runnable = object : Runnable {
            override fun run() {
                val act = activityRef.get()
                if (act == null || act.isFinishing || act.isDestroyed) {
                    stop()
                    return
                }
                if (!CloudSyncPlugin.getCredentials().autoDismissDonationPopups) {
                    stop()
                    return
                }

                try {
                    val dismissed = scanAndDismiss(act)
                    if (dismissed) {
                        Log.d(TAG, "Dismissed a donation popup on startup")
                        // Keep scanning briefly in case a second dialog appears
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Popup scan error: ${e.message}")
                }

                if (System.currentTimeMillis() < deadline) {
                    handler.postDelayed(this, SCAN_INTERVAL_MS)
                } else {
                    stop()
                }
            }
        }

        scanRunnable = runnable
        handler.postDelayed(runnable, SCAN_INTERVAL_MS)
    }

    fun stop() {
        scanRunnable?.let { handler.removeCallbacks(it) }
        scanRunnable = null
    }

    @Suppress("UNCHECKED_CAST")
    private fun scanAndDismiss(activity: Activity): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastDismissAttemptMs < 1_000L) return false

        val views = getAllWindowRootViews()
        if (views.isEmpty()) return false

        val mainDecor = activity.window?.decorView

        for (root in views) {
            if (root == null || root === mainDecor || root.visibility != View.VISIBLE) continue

            val texts = mutableListOf<String>()
            val clickableButtons = mutableListOf<Pair<View, String>>()
            collectViews(root, texts, clickableButtons)

            if (texts.isEmpty()) continue
            val combined = texts.joinToString(" ").lowercase()

            // Never touch our own dialogs
            if (combined.contains("cloudsync")) continue

            if (!isDonationPopup(combined)) continue

            // Strategy 1: click an explicit dismiss/close/later button
            val dismissBtn = findBestDismissButton(clickableButtons)
            if (dismissBtn != null) {
                Log.d(TAG, "Clicking dismiss button '${dismissBtn.second}' on donation popup")
                lastDismissAttemptMs = now
                dismissBtn.first.performClick()
                return true
            }

            // Strategy 2: dispatch Back key for cancelable dialogs without a clear dismiss button
            Log.d(TAG, "No explicit dismiss button found; sending KEYCODE_BACK to donation popup")
            lastDismissAttemptMs = now
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
            val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)
            root.dispatchKeyEvent(down)
            root.dispatchKeyEvent(up)
            return true
        }
        return false
    }

    private fun isDonationPopup(combinedLower: String): Boolean {
        val hasStrongMatch = strongDonationKeywords.any { combinedLower.contains(it) }
        val hasStreamPlaySupport = combinedLower.contains("streamplay") &&
            streamPlaySupportKeywords.any { combinedLower.contains(it) }

        if (!hasStrongMatch && !hasStreamPlaySupport) return false

        // Avoid dismissing unrelated auth/settings dialogs unless it's unmistakably a donation popup
        val hasExplicitDonateWord = combinedLower.contains("donate") ||
            combinedLower.contains("donation") ||
            combinedLower.contains("buy me a coffee") ||
            combinedLower.contains("ko-fi") ||
            combinedLower.contains("patreon")
        if (!hasExplicitDonateWord && safetyExcludeKeywords.any { combinedLower.contains(it) }) {
            return false
        }

        return true
    }

    private fun findBestDismissButton(
        buttons: List<Pair<View, String>>
    ): Pair<View, String>? {
        val safeButtons = buttons.filter { (_, label) ->
            val lower = label.trim().lowercase()
            lower.isNotEmpty() && forbiddenButtonKeywords.none { lower.contains(it) }
        }

        // Exact match first, following preference order
        for (preferred in dismissButtonLabels) {
            safeButtons.firstOrNull { (_, label) ->
                label.trim().lowercase() == preferred
            }?.let { return it }
        }

        // Substring match fallback
        for (preferred in dismissButtonLabels) {
            safeButtons.firstOrNull { (_, label) ->
                label.trim().lowercase().contains(preferred)
            }?.let { return it }
        }

        return null
    }

    private fun collectViews(
        view: View,
        texts: MutableList<String>,
        buttons: MutableList<Pair<View, String>>
    ) {
        if (view.visibility != View.VISIBLE) return

        if (view is TextView) {
            val text = view.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                texts.add(text)
                if (view is Button || (view.isClickable && text.length <= 32)) {
                    buttons.add(view to text)
                }
            }
        } else if (view.isClickable) {
            val desc = view.contentDescription?.toString()?.trim().orEmpty()
            if (desc.isNotEmpty()) {
                texts.add(desc)
                buttons.add(view to desc)
            }
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                collectViews(child, texts, buttons)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun getAllWindowRootViews(): List<View?> {
        return try {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val getInstance = wmgClass.getDeclaredMethod("getInstance")
            getInstance.isAccessible = true
            val wmg = getInstance.invoke(null) ?: return emptyList()

            val viewsField = wmgClass.getDeclaredField("mViews")
            viewsField.isAccessible = true
            val viewsObj = viewsField.get(wmg)
            when (viewsObj) {
                is List<*> -> viewsObj.filterIsInstance<View>()
                is Array<*> -> viewsObj.filterIsInstance<View>()
                else -> emptyList()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to inspect WindowManagerGlobal views: ${e.message}")
            emptyList()
        }
    }
}
