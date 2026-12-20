package com.maxrave.simpmusic.cloudsync

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.maxrave.simpmusic.BuildKonfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.time.Instant

data class CloudSettingsSyncResult(
    val uploadedCategories: Int,
    val downloadedCategories: Int,
)

/**
 * V23 settings synchronization against the existing V22 cloud_settings table.
 *
 * Each category is reconciled with a local three-way snapshot. A local-only change
 * is uploaded; a remote-only change is applied locally; conflicting changes to the
 * same key prefer the remote value. Writes are guarded by the observed updated_at
 * value, so a concurrent device update is re-read instead of blindly overwritten.
 *
 * Only the explicit allowlist below is synchronized. Credentials, provider tokens,
 * proxy passwords, and other private settings are deliberately excluded.
 */
class CloudSyncSettingsSync(
    context: Context,
    private val auth: CloudSyncAuth,
    private val dataStore: DataStore<Preferences>,
) {
    private val devicePrefs = context.applicationContext
        .getSharedPreferences("simpcloud_device", Context.MODE_PRIVATE)
    private val statePrefs = context.applicationContext
        .getSharedPreferences("simpcloud_settings_state", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    suspend fun syncNow(): CloudSettingsSyncResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val credentials = auth.cloudCredentials()
                ?: throw IllegalStateException("Connect your Google account before syncing settings.")
            val deviceKey = devicePrefs.getString(KEY_DEVICE, null)
                ?: throw IllegalStateException("SimpCloud device is not registered yet. Sync listening history first.")

            var uploaded = 0
            var downloaded = 0
            for (category in CATEGORIES) {
                val result = syncCategory(
                    category = category,
                    userId = credentials.userId,
                    token = credentials.accessToken,
                    deviceKey = deviceKey,
                )
                if (result.uploaded) uploaded++
                if (result.downloaded) downloaded++
            }
            CloudSettingsSyncResult(uploaded, downloaded)
        }
    }

    private suspend fun syncCategory(
        category: String,
        userId: String,
        token: String,
        deviceKey: String,
    ): CategoryResult {
        val allowed = KEYS_BY_CATEGORY.getValue(category)
        var remote = readCategory(userId, token, category)
        var base = statePrefs.getString(snapshotKey(userId, category), null)?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }

        // First contact with a category: create it only if there is local data.
        // Conflict-ignore ensures another device's simultaneous first upload wins.
        var insertedCategory = false
        if (remote == null) {
            val local = snapshot(category)
            if (local.length() == 0) {
                saveSnapshot(userId, category, local, null)
                return CategoryResult()
            }
            insertedCategory = insertIfAbsent(category, local, userId, token, deviceKey)
            remote = readCategory(userId, token, category)
                ?: throw IOException("Could not initialize SimpCloud settings for $category.")
        }

        repeat(MAX_CONFLICT_RETRIES) {
            val currentRemote = remote
                ?: throw IOException("Could not read SimpCloud settings for $category.")
            val local = snapshot(category)
            val remoteSettings = currentRemote.optJSONObject("settings") ?: JSONObject()
            val remoteTime = currentRemote.optString("updated_at").takeIf { it.isNotBlank() }
            val merged = JSONObject(remoteSettings.toString())
            var shouldUpload = false

            if (base == null) {
                // On a device's first sync, the existing cloud value is authoritative.
                // Local values only fill keys the cloud has never stored.
                for (key in allowed) {
                    val localValue = local.optJSONObject(key)
                    val remoteValue = remoteSettings.optJSONObject(key)
                    if (remoteValue == null && localValue != null) {
                        merged.put(key, JSONObject(localValue.toString()))
                        shouldUpload = true
                    }
                }
            } else {
                for (key in allowed) {
                    val baseValue = base.optJSONObject(key)
                    val localValue = local.optJSONObject(key)
                    val remoteValue = remoteSettings.optJSONObject(key)

                    // The legacy V22 writer does not know these two newer custom keys.
                    // If it replaces the category JSON, treat their disappearance as an
                    // unsupported-field drop, not as a deliberate remote deletion.
                    if (key in V23_ONLY_KEYS && remoteValue == null && localValue != null) {
                        putValue(merged, key, localValue)
                        shouldUpload = true
                        continue
                    }

                    val localChanged = !sameValue(localValue, baseValue)
                    val remoteChanged = !sameValue(remoteValue, baseValue)

                    when {
                        localChanged && !remoteChanged -> {
                            putValue(merged, key, localValue)
                            if (!sameValue(localValue, remoteValue)) shouldUpload = true
                        }
                        localChanged && remoteChanged && sameValue(localValue, remoteValue) -> Unit
                        localChanged && remoteChanged -> {
                            // Both sides changed differently. Keep the remote value so a
                            // stale local copy cannot overwrite another device's newer value.
                            Unit
                        }
                        !localChanged && remoteChanged -> Unit
                    }
                }
            }

            var resultingRemoteTime = remoteTime
            if (shouldUpload) {
                val updated = updateIfUnchanged(
                    category = category,
                    settings = merged,
                    revision = currentRemote.optLong("revision", 0L) + 1L,
                    userId = userId,
                    token = token,
                    deviceKey = deviceKey,
                    expectedUpdatedAt = remoteTime,
                )
                if (updated == null) {
                    // Another device changed the row between our read and write.
                    remote = readCategory(userId, token, category)
                        ?: throw IOException("SimpCloud settings changed during sync; retry the sync.")
                    return@repeat
                }
                resultingRemoteTime = updated
            }

            // Apply only where the local value is still the one we reconciled. If the user
            // changes a setting while the network request is in flight, preserve that edit;
            // saving the merged cloud state as the base makes the next sync upload it.
            val appliedRemoteValues = applySnapshot(merged, allowed, expectedLocal = local)
            saveSnapshot(userId, category, merged, resultingRemoteTime)
            return CategoryResult(
                uploaded = insertedCategory || shouldUpload,
                downloaded = appliedRemoteValues,
            )
        }
        throw IOException("SimpCloud settings kept changing on another device. Please retry.")
    }

    private suspend fun readCategory(userId: String, token: String, category: String): JSONObject? {
        val path =
            "cloud_settings?select=category,settings,revision,updated_at" +
                "&user_id=eq.${encode(userId)}&category=eq.${encode(category)}&limit=1"
        val rows = JSONArray(request("GET", path, token))
        return if (rows.length() == 0) null else rows.getJSONObject(0)
    }

    private suspend fun insertIfAbsent(
        category: String,
        settings: JSONObject,
        userId: String,
        token: String,
        deviceKey: String,
    ): Boolean {
        val now = Instant.now().toString()
        val row = JSONArray().put(
            JSONObject()
                .put("user_id", userId)
                .put("category", category)
                .put("settings", settings)
                .put("revision", 1)
                .put("updated_at", now)
                .put("updated_by_device_key", deviceKey),
        )
        val inserted = JSONArray(
            request(
                "POST",
                "cloud_settings?on_conflict=user_id,category",
                token,
                row.toString(),
                "resolution=ignore-duplicates,return=representation",
            ),
        )
        return inserted.length() > 0
    }

    /**
     * Optimistic concurrency: update only if updated_at still matches the row we read.
     * An empty representation means the predicate no longer matched and must be retried.
     */
    private suspend fun updateIfUnchanged(
        category: String,
        settings: JSONObject,
        revision: Long,
        userId: String,
        token: String,
        deviceKey: String,
        expectedUpdatedAt: String?,
    ): String? {
        if (expectedUpdatedAt.isNullOrBlank()) return null
        val now = Instant.now().toString()
        val body = JSONObject()
            .put("settings", settings)
            .put("revision", revision.coerceAtLeast(1L))
            .put("updated_at", now)
            .put("updated_by_device_key", deviceKey)
        val path =
            "cloud_settings?user_id=eq.${encode(userId)}" +
                "&category=eq.${encode(category)}" +
                "&updated_at=eq.${encode(expectedUpdatedAt)}"
        val rows = JSONArray(request("PATCH", path, token, body.toString(), "return=representation"))
        if (rows.length() == 0) return null
        return rows.getJSONObject(0).optString("updated_at").takeIf { it.isNotBlank() } ?: now
    }

    private suspend fun snapshot(category: String): JSONObject {
        val preferences = dataStore.data.first()
        val allowed = KEYS_BY_CATEGORY.getValue(category)
        val result = JSONObject()
        preferences.asMap().entries
            .filter { it.key.name in allowed }
            .sortedBy { it.key.name }
            .forEach { (key, value) ->
                encode(value)?.let { result.put(key.name, it) }
            }
        return result
    }

    private suspend fun applySnapshot(
        snapshot: JSONObject,
        allowed: Set<String>,
        expectedLocal: JSONObject,
    ): Boolean {
        var appliedAny = false
        dataStore.edit { preferences ->
            for (name in allowed) {
                val current = preferences.asMap().entries
                    .firstOrNull { it.key.name == name }
                    ?.value
                    ?.let(::encode)
                if (!sameValue(current, expectedLocal.optJSONObject(name))) continue
                val item = snapshot.optJSONObject(name)
                if (sameValue(current, item)) continue
                appliedAny = true
                if (item == null) {
                    val existing = preferences.asMap().keys.firstOrNull { it.name == name }
                    if (existing != null) preferences.removeUntyped(existing)
                    continue
                }
                val type = item.optString("type")
                when (type) {
                    "s" -> preferences[stringPreferencesKey(name)] = item.optString("value")
                    "b" -> item.optString("value").toBooleanStrictOrNull()
                        ?.let { preferences[booleanPreferencesKey(name)] = it }
                    "i" -> item.optString("value").toIntOrNull()
                        ?.let { preferences[intPreferencesKey(name)] = it }
                    "l" -> item.optString("value").toLongOrNull()
                        ?.let { preferences[longPreferencesKey(name)] = it }
                    "f" -> item.optString("value").toFloatOrNull()
                        ?.let { preferences[floatPreferencesKey(name)] = it }
                    "d" -> item.optString("value").toDoubleOrNull()
                        ?.let { preferences[doublePreferencesKey(name)] = it }
                    "ss" -> {
                        val values = item.optJSONArray("value") ?: runCatching {
                            JSONArray(item.optString("value"))
                        }.getOrNull()
                        values?.let { array ->
                            preferences[stringSetPreferencesKey(name)] = buildSet {
                                for (index in 0 until array.length()) {
                                    array.optString(index).takeIf(String::isNotBlank)?.let(::add)
                                }
                            }
                        }
                    }
                }
            }
        }
        return appliedAny
    }

    private fun MutablePreferences.removeUntyped(key: Preferences.Key<*>) {
        @Suppress("UNCHECKED_CAST")
        remove(key as Preferences.Key<Any>)
    }

    private fun encode(value: Any): JSONObject? = when (value) {
        is String -> JSONObject().put("type", "s").put("value", value)
        is Boolean -> JSONObject().put("type", "b").put("value", value.toString())
        is Int -> JSONObject().put("type", "i").put("value", value.toString())
        is Long -> JSONObject().put("type", "l").put("value", value.toString())
        is Float -> JSONObject().put("type", "f").put("value", value.toString())
        is Double -> JSONObject().put("type", "d").put("value", value.toString())
        is Set<*> -> JSONObject().put("type", "ss").put(
            "value",
            JSONArray(value.filterIsInstance<String>().sorted()),
        )
        else -> null
    }

    private fun sameValue(left: JSONObject?, right: JSONObject?): Boolean {
        if (left == null || right == null) return left == null && right == null
        return left.optString("type") == right.optString("type") &&
            left.opt("value").toString() == right.opt("value").toString()
    }

    private fun putValue(target: JSONObject, key: String, value: JSONObject?) {
        if (value == null) target.remove(key) else target.put(key, JSONObject(value.toString()))
    }

    private fun saveSnapshot(userId: String, category: String, snapshot: JSONObject, remoteTime: String?) {
        statePrefs.edit()
            .putString(snapshotKey(userId, category), snapshot.toString())
            .apply {
                if (remoteTime == null) remove(remoteKey(userId, category))
                else putString(remoteKey(userId, category), remoteTime)
            }
            .apply()
    }

    // Snapshot bases are account-scoped so another signed-in identity never reuses this baseline.
    private fun snapshotKey(userId: String, category: String) = "snapshot_${userId}_$category"
    private fun remoteKey(userId: String, category: String) = "remote_${userId}_$category"

    private suspend fun request(
        method: String,
        path: String,
        token: String,
        body: String? = null,
        prefer: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val requestBuilder = Request.Builder()
            .url("${BuildKonfig.supabaseUrl.trimEnd('/')}/rest/v1/$path")
            .header("apikey", BuildKonfig.supabasePublishableKey)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
        prefer?.let { requestBuilder.header("Prefer", it) }
        val requestBody = body?.toRequestBody(JSON_MEDIA_TYPE)
        val request = requestBuilder.method(method, requestBody).build()
        httpClient.newCall(request).execute().use { response ->
            val responseText = response.body.string()
            if (!response.isSuccessful) {
                val detail = runCatching { JSONObject(responseText).optString("message") }.getOrNull()
                throw IOException(
                    "Settings sync failed (${response.code}): " +
                        (detail?.takeIf { it.isNotBlank() } ?: responseText.take(180)),
                )
            }
            responseText
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private data class CategoryResult(
        val uploaded: Boolean = false,
        val downloaded: Boolean = false,
    )

    private companion object {
        const val KEY_DEVICE = "device_key"
        const val TIMEOUT_MS = 20_000L
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_CONFLICT_RETRIES = 3
        val V23_ONLY_KEYS = setOf("liquid_glass_tint", "system_font")

        val CATEGORIES = listOf(
            "audio_effects",
            "playback",
            "appearance",
            "general",
            "lyrics",
            "library",
            "notifications",
        )

        // The approved V22 allowlist plus five V21/V22 custom preferences.
        // Do not add new official 2.9 settings or secrets automatically.
        val KEYS_BY_CATEGORY = mapOf(
            "audio_effects" to setOf(
                "quality", "download_quality", "video_download_quality", "video_quality",
                "normalize_volume", "skip_silent", "player_volume", "equalizer_autoeq_profile",
                "equalizer_bands", "equalizer_enabled", "equalizer_type", "equalizer_preamp",
                "delay_enabled", "delay_time_ms", "delay_feedback", "delay_mix",
                "reverb_enabled", "reverb_preset", "reverb_mix", "eight_d_enabled",
                "eight_d_direction", "eight_d_period_seconds",
            ),
            "playback" to setOf(
                "save_state_of_playback", "radio_audio_only", "endless_queue", "playback_speed",
                "pitch", "kill_service_on_exit", "crossfade_enabled", "crossfade_duration",
                "crossfade_dj_mode", "crossfade_skip_album",
            ),
            "appearance" to setOf(
                "theme_mode", "theme_color_source", "custom_theme_color", "now_playing_style",
                "liquid_glass", "title_marquee", "liquid_glass_tint", "system_font",
            ),
            "general" to setOf(
                "location", "auto_check_for_updates", "update_channel", "explicit_content_enabled",
                "home_limit", "chart_key", "send_back_to_google",
            ),
            "lyrics" to setOf(
                "lyrics_provider", "translation_language", "use_translation_language",
                "use_ai_translation", "spotify_lyrics", "lyrics_style", "romanization_languages",
                "youtube_subtitle_language", "preferred_audio_language",
                "animated_lyrics_background", "lyrics_background_pulse",
            ),
            "library" to setOf(
                "sponsor_block_enabled", "spotify_canvas", "am_animated_artwork",
                "keep_youtube_playlist_offline", "combine_local_and_youtube_liked",
                "sync_follow_to_youtube", "local_tracking_enabled", "auto_download_liked_songs",
                "smart_downloads_enabled", "smart_downloads_count", "local_playlist_filter",
            ),
            "notifications" to setOf(
                "blog_notification_enabled", "lastfm_scrobble_enabled",
            ),
        )
    }
}
