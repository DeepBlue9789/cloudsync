package com.cloudsync

import java.io.File
import android.content.Context
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs

/**
 * Reads and writes CloudStream's local playback data using the app's internal storage APIs.
 *
 * CloudStream stores data in SharedPreferences with key patterns:
 * - Playback position: "{account}/video_pos_dur/{id}" → {"position": ms, "duration": ms}
 * - Watch state: "{account}/result_watch_state/{id}" → int
 * - Watch state data: "{account}/result_watch_state_data/{id}" → JSON
 * - Resume watching: "{account}/result_resume_watching_2/{id}" → JSON
 * - Episode selection: "{account}/result_episode/{id}" → int
 * - Season selection: "{account}/result_season/{id}" → int
 * - Dub status: "{account}/result_dub/{id}" → JSON
 * - Header metadata cache: "download_header_cache/{parentId}" → JSON
 */
object LocalDataManager {
    private const val TAG = "CloudSync-Local"
    private const val POS_CACHE_FILE = "cloudsync_pos_cache.json"
    private const val STATE_CACHE_FILE = "cloudsync_state_cache.json"
    private const val DELETED_RESUME_FILE = "cloudsync_deleted_resume.json"

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    data class CachedPos(
        val position: Long,
        val duration: Long,
        val timestamp: Long
    )

    data class CachedState(
        val hash: Int,
        val timestamp: Long
    )

    private fun getStateCache(context: Context, prefix: String): MutableMap<String, CachedState> {
        val file = File(context.filesDir, "${prefix}_$STATE_CACHE_FILE")
        if (!file.exists()) return mutableMapOf()
        return try {
            mapper.readValue(file.readText())
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun saveStateCache(context: Context, prefix: String, cache: Map<String, CachedState>) {
        try {
            val file = File(context.filesDir, "${prefix}_$STATE_CACHE_FILE")
            file.writeText(mapper.writeValueAsString(cache))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save state cache: ${e.message}")
        }
    }

    private fun getPosCache(context: Context): MutableMap<String, CachedPos> {
        val file = File(context.filesDir, POS_CACHE_FILE)
        if (!file.exists()) return mutableMapOf()
        return try {
            mapper.readValue(file.readText())
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun savePosCache(context: Context, cache: Map<String, CachedPos>) {
        try {
            val file = File(context.filesDir, POS_CACHE_FILE)
            file.writeText(mapper.writeValueAsString(cache))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save pos cache: ${e.message}")
        }
    }

    private fun getDeletedResume(context: Context): MutableMap<String, Long> {
        val file = File(context.filesDir, DELETED_RESUME_FILE)
        if (!file.exists()) return mutableMapOf()
        return try {
            mapper.readValue(file.readText())
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun saveDeletedResume(context: Context, cache: Map<String, Long>) {
        try {
            val file = File(context.filesDir, DELETED_RESUME_FILE)
            file.writeText(mapper.writeValueAsString(cache))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save deleted resume cache: ${e.message}")
        }
    }

    // CloudStream DataStore key prefixes (from DataStoreHelper.kt & DataStore.kt)
    private const val VIDEO_POS_DUR = "video_pos_dur"
    private const val RESULT_WATCH_STATE = "result_watch_state"
    private const val RESULT_WATCH_STATE_DATA = "result_watch_state_data"
    private const val RESULT_RESUME_WATCHING = "result_resume_watching_2"
    private const val RESULT_EPISODE = "result_episode"
    private const val RESULT_SEASON = "result_season"
    private const val DOWNLOAD_HEADER_CACHE = "download_header_cache"
    private const val DOWNLOAD_HEADER_CACHE_BACKUP = "BACKUP_download_header_cache"

    // Account index is typically "0" for the default profile
    private fun getAccountPrefix(): String {
        val accountIndex = getKey<Int>("data_store_helper/account_key_index") ?: 0
        return "$accountIndex"
    }

    /**
     * Read all playback positions from CloudStream's internal storage.
     * Returns a map of media ID → PlaybackPosition.
     */
    fun readAllPlaybackPositions(context: Context): Map<String, PlaybackPosition> {
        val positions = mutableMapOf<String, PlaybackPosition>()

        try {
            val prefs = context.getSharedPrefs()
            val allEntries = prefs.all
            val prefix = "${getAccountPrefix()}/$VIDEO_POS_DUR/"
            
            val cache = getPosCache(context)
            var cacheUpdated = false

            for ((key, value) in allEntries) {
                if (!key.startsWith(prefix)) continue

                val mediaId = key.removePrefix(prefix)
                if (mediaId.isBlank()) continue

                try {
                    val jsonStr = value as? String ?: continue
                    val posDur = mapper.readValue<PosDur>(jsonStr)

                    val percentage = if (posDur.duration > 0) {
                        (posDur.position.toFloat() / posDur.duration.toFloat()) * 100f
                    } else 0f
                    
                    val cached = cache[mediaId]
                    val timestamp = if (cached != null && cached.position == posDur.position) {
                        cached.timestamp
                    } else {
                        cacheUpdated = true
                        val now = System.currentTimeMillis()
                        cache[mediaId] = CachedPos(posDur.position, posDur.duration, now)
                        now
                    }

                    positions[mediaId] = PlaybackPosition(
                        position = posDur.position,
                        duration = posDur.duration,
                        percentage = percentage,
                        lastUpdated = timestamp
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse pos/dur for key $key: ${e.message}")
                }
            }
            
            if (cacheUpdated) {
                savePosCache(context, cache)
            }

            Log.d(TAG, "Read ${positions.size} playback positions")
        } catch (e: Exception) {
            Log.e(TAG, "Error reading playback positions: ${e.message}")
        }

        return positions
    }

    /**
     * Read all watch history entries (bookmarks/watch states).
     * Returns a map of media ID → WatchEntry.
     */
    fun readAllWatchHistory(context: Context): Map<String, WatchEntry> {
        val history = mutableMapOf<String, WatchEntry>()

        try {
            val prefs = context.getSharedPrefs()
            val allEntries = prefs.all
            val prefix = "${getAccountPrefix()}/$RESULT_WATCH_STATE_DATA/"
            
            val cache = getStateCache(context, "history")
            var cacheUpdated = false

            for ((key, value) in allEntries) {
                if (!key.startsWith(prefix)) continue

                val mediaId = key.removePrefix(prefix)
                if (mediaId.isBlank()) continue

                try {
                    val jsonStr = value as? String ?: continue

                    // Parse the raw CloudStream watch state data
                    val data = mapper.readValue<Map<String, Any?>>(jsonStr)

                    var updateTime = (data["latestUpdatedTime"] as? Number)?.toLong() 
                        ?: (data["bookmarkedTime"] as? Number)?.toLong()
                        
                    if (updateTime == null) {
                        val hash = jsonStr.hashCode()
                        val cached = cache[mediaId]
                        if (cached != null && cached.hash == hash) {
                            updateTime = cached.timestamp
                        } else {
                            updateTime = System.currentTimeMillis()
                            cache[mediaId] = CachedState(hash, updateTime)
                            cacheUpdated = true
                        }
                    }

                    history[mediaId] = WatchEntry(
                        name = data["name"] as? String ?: "",
                        url = data["url"] as? String ?: "",
                        apiName = data["apiName"] as? String ?: "",
                        type = data["type"] as? String ?: "",
                        posterUrl = data["posterUrl"] as? String,
                        watchState = (data["watchState"] as? Int)
                            ?: (data["watchState"] as? Number)?.toInt() ?: 0,
                        lastUpdated = updateTime
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse watch state for key $key: ${e.message}")
                }
            }
            
            if (cacheUpdated) {
                saveStateCache(context, "history", cache)
            }

            Log.d(TAG, "Read ${history.size} watch history entries")
        } catch (e: Exception) {
            Log.e(TAG, "Error reading watch history: ${e.message}")
        }

        return history
    }

    /**
     * Read all resume watching entries.
     * Returns a map of media ID → ResumeEntry.
     */
    fun readAllResumeWatching(context: Context): Map<String, ResumeEntry> {
        val resume = mutableMapOf<String, ResumeEntry>()

        try {
            val prefs = context.getSharedPrefs()
            val allEntries = prefs.all
            val prefix = "${getAccountPrefix()}/$RESULT_RESUME_WATCHING/"
            
            val cache = getStateCache(context, "resume")
            var cacheUpdated = false

            val currentIds = mutableSetOf<String>()
            val deletedItems = getDeletedResume(context)
            var deletedUpdated = false

            for ((key, value) in allEntries) {
                if (!key.startsWith(prefix)) continue

                val mediaId = key.removePrefix(prefix)
                if (mediaId.isBlank()) continue

                currentIds.add(mediaId)

                try {
                    val jsonStr = value as? String ?: continue
                    val data = mapper.readValue<Map<String, Any?>>(jsonStr)

                    var updateTime = (data["updateTime"] as? Number)?.toLong()
                    
                    if (updateTime == null) {
                        val hash = jsonStr.hashCode()
                        val cached = cache[mediaId]
                        if (cached != null && cached.hash == hash) {
                            updateTime = cached.timestamp
                        } else {
                            updateTime = System.currentTimeMillis()
                            cache[mediaId] = CachedState(hash, updateTime)
                            cacheUpdated = true
                        }
                    } else {
                        // Even if we have updateTime from JSON, we MUST keep it in cache
                        // so we can detect when it gets deleted from SharedPreferences.
                        val hash = jsonStr.hashCode()
                        val cached = cache[mediaId]
                        if (cached == null || cached.hash != hash) {
                            cache[mediaId] = CachedState(hash, updateTime)
                            cacheUpdated = true
                        }
                    }

                    val parentId = (data["parentId"] as? Number)?.toInt()
                    val headerId = parentId?.toString() ?: mediaId
                    val headerCacheJson = (allEntries["$DOWNLOAD_HEADER_CACHE/$headerId"] as? String)
                        ?: (allEntries["$DOWNLOAD_HEADER_CACHE_BACKUP/$headerId"] as? String)

                    resume[mediaId] = ResumeEntry(
                        name = data["name"] as? String ?: "",
                        url = data["url"] as? String ?: "",
                        apiName = data["apiName"] as? String ?: "",
                        type = data["type"] as? String ?: "",
                        posterUrl = data["posterUrl"] as? String,
                        id = (data["id"] as? Number)?.toInt(),
                        parentId = parentId,
                        episode = (data["episode"] as? Number)?.toInt(),
                        season = (data["season"] as? Number)?.toInt(),
                        isFromDownload = data["isFromDownload"] as? Boolean ?: false,
                        lastUpdated = updateTime,
                        rawJson = jsonStr,
                        headerCacheJson = headerCacheJson
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse resume entry for key $key: ${e.message}")
                }
            }
            
            // Check for deletions
            val cachedIds = cache.keys.toList()
            for (id in cachedIds) {
                if (!currentIds.contains(id)) {
                    // It was in cache, but no longer in preferences. It was deleted!
                    deletedItems[id] = System.currentTimeMillis()
                    cache.remove(id)
                    cacheUpdated = true
                    deletedUpdated = true
                    Log.d(TAG, "Detected local deletion of resume entry: $id")
                }
            }

            if (deletedUpdated) {
                saveDeletedResume(context, deletedItems)
            }

            if (cacheUpdated) {
                saveStateCache(context, "resume", cache)
            }

            Log.d(TAG, "Read ${resume.size} resume watching entries")
        } catch (e: Exception) {
            Log.e(TAG, "Error reading resume watching: ${e.message}")
        }

        return resume
    }

    /**
     * Write a playback position back into CloudStream's storage.
     * Uses commit() for synchronous write to ensure data is persisted
     * before CloudStream's UI reads it.
     */
    fun writePlaybackPosition(context: Context, mediaId: String, position: Long, duration: Long, lastUpdated: Long) {
        try {
            val key = "${getAccountPrefix()}/$VIDEO_POS_DUR/$mediaId"
            val posDur = PosDur(position = position, duration = duration)
            val json = mapper.writeValueAsString(posDur)

            val prefs = context.getSharedPrefs()
            // Use commit() instead of apply() for synchronous write
            prefs.edit().putString(key, json).commit()
            
            // Update cache so the local device knows about the pulled timestamp
            val cache = getPosCache(context)
            cache[mediaId] = CachedPos(position, duration, lastUpdated)
            savePosCache(context, cache)

            Log.d(TAG, "Wrote playback pos for $mediaId: ${position}ms / ${duration}ms")
        } catch (e: Exception) {
            Log.e(TAG, "Error writing playback position for $mediaId: ${e.message}")
        }
    }

    /**
     * Write a watch state entry back into CloudStream's storage.
     * Uses commit() for synchronous write.
     */
    fun writeWatchState(context: Context, mediaId: String, entry: WatchEntry) {
        try {
            val stateKey = "${getAccountPrefix()}/$RESULT_WATCH_STATE/$mediaId"
            val dataKey = "${getAccountPrefix()}/$RESULT_WATCH_STATE_DATA/$mediaId"

            val prefs = context.getSharedPrefs()
            val editor = prefs.edit()

            // Write the watch state integer
            editor.putInt(stateKey, entry.watchState)

            // Write the full watch state data as JSON (preserving latestUpdatedTime to avoid sync loops)
            val data = mapOf(
                "name" to entry.name,
                "url" to entry.url,
                "apiName" to entry.apiName,
                "type" to entry.type,
                "posterUrl" to entry.posterUrl,
                "watchState" to entry.watchState,
                "latestUpdatedTime" to entry.lastUpdated
            )
            val jsonStr = mapper.writeValueAsString(data)
            editor.putString(dataKey, jsonStr)
            // Use commit() for synchronous write
            editor.commit()
            
            val cache = getStateCache(context, "history")
            cache[mediaId] = CachedState(jsonStr.hashCode(), entry.lastUpdated)
            saveStateCache(context, "history", cache)

            Log.d(TAG, "Wrote watch state for $mediaId: state=${entry.watchState}")
        } catch (e: Exception) {
            Log.e(TAG, "Error writing watch state for $mediaId: ${e.message}")
        }
    }

    /**
     * Write a resume watching entry back into CloudStream's storage.
     * Uses commit() for synchronous write.
     */
    fun writeResumeWatching(context: Context, mediaId: String, entry: ResumeEntry) {
        try {
            val key = "${getAccountPrefix()}/$RESULT_RESUME_WATCHING/$mediaId"

            // If we have the raw JSON from the original source, use it for perfect fidelity
            val json = if (entry.rawJson != null) {
                entry.rawJson
            } else {
                val data = mutableMapOf<String, Any?>(
                    "name" to entry.name,
                    "url" to entry.url,
                    "apiName" to entry.apiName,
                    "type" to entry.type,
                    "posterUrl" to entry.posterUrl,
                    "id" to entry.id,
                    "parentId" to entry.parentId,
                    "episode" to entry.episode,
                    "season" to entry.season,
                    "isFromDownload" to entry.isFromDownload
                )
                mapper.writeValueAsString(data)
            }

            val prefs = context.getSharedPrefs()
            val editor = prefs.edit().putString(key, json)

            // Restore download_header_cache/{parentId} so HomeViewModel.getResumeWatching()
            // displays this item even if this device has never opened it before.
            val headerJson = entry.headerCacheJson
            if (!headerJson.isNullOrBlank()) {
                val headerId = entry.parentId?.toString() ?: mediaId
                val headerKey = "$DOWNLOAD_HEADER_CACHE/$headerId"
                editor.putString(headerKey, headerJson)
            }

            // Use commit() for synchronous write
            editor.commit()
            
            val cache = getStateCache(context, "resume")
            cache[mediaId] = CachedState(json.hashCode(), entry.lastUpdated)
            saveStateCache(context, "resume", cache)

            Log.d(TAG, "Wrote resume watching for $mediaId: ${entry.name}")
        } catch (e: Exception) {
            Log.e(TAG, "Error writing resume watching for $mediaId: ${e.message}")
        }
    }

    fun readAllDeletedResume(context: Context): Map<String, Long> {
        return getDeletedResume(context)
    }

    /**
     * Delete a resume watching entry from CloudStream's storage.
     * Uses commit() for synchronous write.
     */
    fun deleteResumeWatching(context: Context, mediaId: String, timestamp: Long) {
        try {
            val key = "${getAccountPrefix()}/$RESULT_RESUME_WATCHING/$mediaId"
            val prefs = context.getSharedPrefs()
            // Use commit() for synchronous write
            prefs.edit().remove(key).commit()
            
            val cache = getStateCache(context, "resume")
            if (cache.containsKey(mediaId)) {
                cache.remove(mediaId)
                saveStateCache(context, "resume", cache)
            }

            val deleted = getDeletedResume(context)
            deleted[mediaId] = timestamp
            saveDeletedResume(context, deleted)
            
            Log.d(TAG, "Deleted resume watching for $mediaId")
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting resume watching for $mediaId: ${e.message}")
        }
    }

    /**
     * Write episode selection state for accurate per-episode resume.
     * Uses commit() for synchronous write.
     */
    fun writeEpisodeState(context: Context, mediaId: String, episode: Int?, season: Int?) {
        try {
            val prefs = context.getSharedPrefs()
            val editor = prefs.edit()

            if (episode != null) {
                val epKey = "${getAccountPrefix()}/$RESULT_EPISODE/$mediaId"
                editor.putInt(epKey, episode)
            }
            if (season != null) {
                val seasonKey = "${getAccountPrefix()}/$RESULT_SEASON/$mediaId"
                editor.putInt(seasonKey, season)
            }

            // Use commit() for synchronous write
            editor.commit()
        } catch (e: Exception) {
            Log.e(TAG, "Error writing episode state for $mediaId: ${e.message}")
        }
    }

    fun getSyncSummary(context: Context): Map<String, Int> {
        val positions = readAllPlaybackPositions(context)
        val history = readAllWatchHistory(context)
        val resume = readAllResumeWatching(context)
        val prefs = readAllPreferences(context)

        return mapOf(
            "playbackPositions" to positions.size,
            "watchHistory" to history.size,
            "resumeWatching" to resume.size,
            "preferences" to prefs.size,
            "total" to (positions.size + history.size + resume.size + prefs.size)
        )
    }

    /**
     * Read relevant profile and source priority preferences from CloudStream.
     *
     * CloudStream stores source priorities in keys like:
     * - "provider_order" or keys containing "priority" (source ordering)
     * - "extension_" prefixed keys (extension/repo settings)
     * - Keys containing "source" + "score" (quality scoring)
     * - Keys containing "profile" (user profile settings)
     * - Keys containing "preferred_media" (preferred quality/language)
     * - Keys containing "quality_pref" (quality preferences)
     * - Keys containing "subtitle_pref" (subtitle preferences)
     * - Keys containing "provider_" (provider-specific settings)
     */
    fun readAllPreferences(context: Context): Map<String, PrefEntry> {
        val prefs = context.getSharedPrefs()
        val allEntries = prefs.all
        val result = mutableMapOf<String, PrefEntry>()
        val cache = getStateCache(context, "prefs")
        var cacheUpdated = false

        for ((key, value) in allEntries) {
            // Skip internal CloudSync keys
            if (key.startsWith("CLOUDSYNC_")) continue
            // Skip account/playback/watch keys (handled by other sync methods)
            if (key.contains("/video_pos_dur/") ||
                key.contains("/result_watch_state") ||
                key.contains("/result_resume_watching") ||
                key.contains("/result_episode/") ||
                key.contains("/result_season/")) continue

            // Check if key is related to source priority, extensions, or general profiles
            val isRelevant = key.contains("priority", ignoreCase = true) ||
                key.contains("profile", ignoreCase = true) ||
                (key.contains("source", ignoreCase = true) && key.contains("score", ignoreCase = true)) ||
                key.startsWith("extension_", ignoreCase = true) ||
                key.contains("provider_order", ignoreCase = true) ||
                key.contains("provider_", ignoreCase = true) ||
                key.contains("preferred_media", ignoreCase = true) ||
                key.contains("quality_pref", ignoreCase = true) ||
                key.contains("subtitle_pref", ignoreCase = true) ||
                key.contains("lang_pref", ignoreCase = true)

            if (!isRelevant) continue

            val type = when (value) {
                is Int -> "Int"
                is Boolean -> "Boolean"
                is Float -> "Float"
                is Long -> "Long"
                is String -> "String"
                else -> continue
            }
                
            val valueStr = value.toString()
            val hash = valueStr.hashCode()
                
            var updateTime = System.currentTimeMillis()
            val cached = cache[key]
            if (cached != null && cached.hash == hash) {
                updateTime = cached.timestamp
            } else {
                cacheUpdated = true
                cache[key] = CachedState(hash, updateTime)
            }
                
            result[key] = PrefEntry(valueStr, type, updateTime)
        }
        
        if (cacheUpdated) {
            saveStateCache(context, "prefs", cache)
        }
        
        Log.d(TAG, "Read ${result.size} preference entries")
        return result
    }

    /**
     * Write profile and source priority preferences back to CloudStream's SharedPreferences.
     * Uses commit() for synchronous write.
     */
    fun writePreferences(context: Context, entries: Map<String, PrefEntry>) {
        val prefs = context.getSharedPrefs()
        val editor = prefs.edit()
        val cache = getStateCache(context, "prefs")
        var cacheUpdated = false
        var count = 0
        
        for ((key, entry) in entries) {
            try {
                when (entry.type) {
                    "Int" -> editor.putInt(key, entry.valueStr.toInt())
                    "Boolean" -> editor.putBoolean(key, entry.valueStr.toBoolean())
                    "Float" -> editor.putFloat(key, entry.valueStr.toFloat())
                    "Long" -> editor.putLong(key, entry.valueStr.toLong())
                    "String" -> editor.putString(key, entry.valueStr)
                }
                
                val hash = entry.valueStr.hashCode()
                cache[key] = CachedState(hash, entry.lastUpdated)
                cacheUpdated = true
                count++
                
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write pref $key: ${e.message}")
            }
        }
        
        // Use commit() for synchronous write
        editor.commit()
        if (cacheUpdated) {
            saveStateCache(context, "prefs", cache)
        }
        Log.d(TAG, "Wrote $count preference entries")
    }
}
