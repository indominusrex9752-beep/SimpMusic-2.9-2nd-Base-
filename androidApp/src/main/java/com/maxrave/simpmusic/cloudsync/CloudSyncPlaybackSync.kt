package com.maxrave.simpmusic.cloudsync

import android.content.Context
import android.os.Build
import com.maxrave.data.db.SyncDao
import com.maxrave.domain.data.entities.analytics.PlaybackEventEntity
import com.maxrave.simpmusic.BuildConfig
import com.maxrave.simpmusic.BuildKonfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.time.Instant as JavaInstant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Instant

data class CloudSyncResult(val uploaded: Int, val downloaded: Int)

/**
 * Syncs playback history using the existing V22-compatible Supabase tables.
 *
 * Writes are deliberately non-destructive: device registration uses ignore-on-conflict,
 * playback events use ignore-on-conflict, and only this device's heartbeat/cursor fields
 * are updated. No table or existing playback row is deleted or rewritten.
 */
class CloudSyncPlaybackSync(
    context: Context,
    private val auth: CloudSyncAuth,
    private val dao: SyncDao,
) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("simpcloud_device", Context.MODE_PRIVATE)
    private val syncMutex = Mutex()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    suspend fun syncNow(): CloudSyncResult = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val credentials = auth.cloudCredentials()
                ?: throw IllegalStateException("Connect your Google account before syncing.")
            val deviceKey = deviceKey()
            registerDevice(credentials.userId, credentials.accessToken, deviceKey)
            // A one-time full upload reconciliation repairs older installs whose incremental
            // cursor may have advanced while some local rows were not uploaded. Stable sync IDs
            // plus server-side ignore-duplicates make this safe and non-destructive.
            // Keep the cursor per account so changing the connected Google account cannot skip
            // history merely because another account used this device before.
            val uploadReconcileKey = "${KEY_UPLOAD_RECONCILE_DONE}:${credentials.userId}"
            val uploadCursorTimeKey = "${KEY_UPLOAD_CURSOR_TIME}:${credentials.userId}"
            val uploadCursorEventIdKey = "${KEY_UPLOAD_CURSOR_EVENT_ID}:${credentials.userId}"
            val fullUploadReconcile = !preferences.getBoolean(uploadReconcileKey, false)
            val uploadTime =
                if (fullUploadReconcile) {
                    LocalDateTime(1970, 1, 1, 0, 0)
                } else {
                    preferences.getString(uploadCursorTimeKey, null)
                        ?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
                        ?: LocalDateTime(1970, 1, 1, 0, 0)
                }
            val uploadEventId = if (fullUploadReconcile) 0L else preferences.getLong(uploadCursorEventIdKey, 0L)
            val pendingEvents = dao.ownEventsAfter(uploadTime, uploadEventId).map { event ->
                val syncId = event.syncId ?: UUID.randomUUID().toString().also {
                    dao.setEventSyncId(event.eventId, it)
                }
                event.copy(syncId = syncId)
            }

            var uploaded = 0
            pendingEvents.chunked(BATCH_SIZE).forEach { batch ->
                val eventIds = batch.map { it.eventId }
                val artistLinks = dao.eventArtistsForEvents(eventIds).groupBy { it.eventId }
                val rows = JSONArray()
                batch.forEach { event ->
                    val syncId = event.syncId ?: return@forEach
                    val artists = JSONArray()
                    artistLinks[event.eventId].orEmpty().map { it.channelId }.distinct().forEach { artistId -> artists.put(artistId) }
                    val eventZone = TimeZone.currentSystemDefault()
                    val eventInstant = event.timestamp.toInstant(eventZone)
                    val eventOffsetMinutes = java.time.ZoneId.systemDefault().rules
                        .getOffset(JavaInstant.ofEpochMilli(eventInstant.toEpochMilliseconds()))
                        .totalSeconds / 60
                    rows.put(
                        JSONObject()
                            .put("user_id", credentials.userId)
                            .put("sync_id", syncId)
                            .put("device_key", deviceKey)
                            .put("played_at", eventInstant.toString())
                            .put("played_at_offset_minutes", eventOffsetMinutes)
                            .put("video_id", event.videoId)
                            .put("album_browse_id", event.albumBrowseId ?: JSONObject.NULL)
                            .put("duration_seconds", event.durationSecond)
                            .put("listened_seconds", event.listenedSecond)
                            .put("artist_ids", artists),
                    )
                }
                if (rows.length() > 0) {
                    val response = request(
                        "POST",
                        "cloud_playback_events?on_conflict=user_id,sync_id",
                        credentials.accessToken,
                        rows.toString(),
                        "resolution=ignore-duplicates,return=representation",
                    )
                    uploaded += JSONArray(response).length()
                }
            }
            // Advance only after every upload batch succeeds. A failed batch leaves the cursor
            // untouched, so the next attempt safely retries using ignore-duplicates.
            pendingEvents.lastOrNull()?.let { last ->
                val cursorSaved = preferences.edit()
                    .putString(uploadCursorTimeKey, last.timestamp.toString())
                    .putLong(uploadCursorEventIdKey, last.eventId)
                    .commit()
                if (!cursorSaved) throw IOException("Could not save the SimpCloud upload cursor.")
            }
            if (fullUploadReconcile) {
                val reconcileSaved = preferences.edit().putBoolean(uploadReconcileKey, true).commit()
                if (!reconcileSaved) throw IOException("Could not save the SimpCloud upload reconciliation state.")
            }

            val storedCursor = readOrCreateSyncState(credentials.userId, credentials.accessToken, deviceKey)
            // One full pass per account after upgrading repairs older partial downloads from
            // earlier versions without letting another account's preference suppress it.
            val fullReconcileKey = "${KEY_FULL_RECONCILE_DONE}:${credentials.userId}"
            val fullReconcile = !preferences.getBoolean(fullReconcileKey, false)
            val cursor = if (fullReconcile) null else storedCursor
            var newestCursor = cursor
            var offset = 0
            var downloaded = 0
            while (true) {
                val query =
                    "cloud_playback_events?select=sync_id,device_key,played_at,played_at_offset_minutes,video_id,album_browse_id,duration_seconds,listened_seconds,artist_ids,created_at" +
                        "&user_id=eq.${encode(credentials.userId)}" +
                        (cursor?.let { "&created_at=gte.${encode(it)}" } ?: "") +
                        "&order=created_at.asc,id.asc&limit=$BATCH_SIZE&offset=$offset"
                val page = JSONArray(request("GET", query, credentials.accessToken))
                val pageSyncIds = buildList {
                    for (index in 0 until page.length()) add(page.getJSONObject(index).getString("sync_id"))
                }
                val existingIds = if (pageSyncIds.isEmpty()) emptySet() else dao.existingSyncIds(pageSyncIds).toHashSet()
                val importedEvents = mutableListOf<PlaybackEventEntity>()
                val importedArtists = mutableListOf<List<String>>()
                for (index in 0 until page.length()) {
                    val row = page.getJSONObject(index)
                    newestCursor = newerCursor(newestCursor, row.getString("created_at"))
                    // Do not blindly skip this device's rows during reconciliation: an older
                    // partial sync may have advanced its cursor while a local row was absent.
                    // The batched syncId lookup above makes importing a missing own row safe.
                    val syncId = row.getString("sync_id")
                    if (syncId in existingIds) continue

                    val playedAt = parseServerInstant(row.getString("played_at")).toEpochMilli()
                    // Reconstruct the original play's wall-clock time. Legacy rows have
                    // offset 0 and keep their old UTC-naive representation; new rows carry the
                    // source device's offset so they remain compatible across time zones.
                    val sourceOffsetMinutes = row.optInt("played_at_offset_minutes", 0)
                    val timestamp = Instant.fromEpochMilliseconds(
                        playedAt + sourceOffsetMinutes.toLong() * 60_000L,
                    ).toLocalDateTime(TimeZone.UTC)
                    val artistArray = row.optJSONArray("artist_ids") ?: JSONArray()
                    val artists = buildList {
                        for (artistIndex in 0 until artistArray.length()) {
                            artistArray.optString(artistIndex).takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                    importedEvents += PlaybackEventEntity(
                        timestamp = timestamp,
                        videoId = row.getString("video_id"),
                        albumBrowseId = if (row.isNull("album_browse_id")) null else row.optString("album_browse_id"),
                        durationSecond = row.optLong("duration_seconds"),
                        listenedSecond = row.optLong("listened_seconds"),
                        syncId = syncId,
                        deviceId = if (row.getString("device_key") == deviceKey) null else row.getString("device_key"),
                    )
                    importedArtists += artists
                }
                // One Room transaction per page instead of one transaction per event. Large first
                // reconciliations otherwise spend most of their time committing hundreds of tiny
                // inserts and artist-link writes.
                downloaded += dao.insertEventsWithArtists(importedEvents, importedArtists)
                if (page.length() < BATCH_SIZE) break
                offset += page.length()
            }

            val now = JavaInstant.now().toString()
            val state = JSONObject()
                .put("last_upload_at", now)
                .put("last_download_at", now)
                .put("server_cursor", newestCursor ?: JSONObject.NULL)
                .put("updated_at", now)
            request(
                "PATCH",
                "cloud_sync_state?user_id=eq.${encode(credentials.userId)}&device_key=eq.${encode(deviceKey)}",
                credentials.accessToken,
                state.toString(),
                "return=minimal",
            )
            if (fullReconcile) {
                val reconcileSaved = preferences.edit().putBoolean(fullReconcileKey, true).commit()
                if (!reconcileSaved) throw IOException("Could not save the SimpCloud download reconciliation state.")
            }
            CloudSyncResult(uploaded, downloaded)
        }
    }

    private suspend fun registerDevice(userId: String, token: String, deviceKey: String): String {
        val filter =
            "cloud_devices?select=created_at,revoked_at&user_id=eq.${encode(userId)}&device_key=eq.${encode(deviceKey)}&limit=1"
        val existing = JSONArray(request("GET", filter, token))
        if (existing.length() > 0) {
            val row = existing.getJSONObject(0)
            if (!row.isNull("revoked_at")) {
                throw IllegalStateException("This device has been revoked from SimpCloud.")
            }
            request(
                "PATCH",
                "cloud_devices?user_id=eq.${encode(userId)}&device_key=eq.${encode(deviceKey)}",
                token,
                JSONObject().put("last_seen_at", JavaInstant.now().toString()).toString(),
                "return=minimal",
            )
            return row.getString("created_at")
        }

        val body = JSONArray().put(
            JSONObject()
                .put("user_id", userId)
                .put("device_key", deviceKey)
                .put("device_name", Build.MODEL.orEmpty().ifBlank { "Android device" })
                .put("platform", "android")
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("last_seen_at", JavaInstant.now().toString()),
        )
        request(
            "POST",
            "cloud_devices?on_conflict=user_id,device_key",
            token,
            body.toString(),
            "resolution=ignore-duplicates,return=minimal",
        )
        val registered = JSONArray(request("GET", filter, token))
        if (registered.length() == 0) throw IOException("Could not register this SimpCloud device.")
        val row = registered.getJSONObject(0)
        if (!row.isNull("revoked_at")) {
            throw IllegalStateException("This device has been revoked from SimpCloud.")
        }
        return row.getString("created_at")
    }

    private suspend fun readOrCreateSyncState(userId: String, token: String, deviceKey: String): String? {
        val filter =
            "cloud_sync_state?select=server_cursor&user_id=eq.${encode(userId)}&device_key=eq.${encode(deviceKey)}&limit=1"
        var rows = JSONArray(request("GET", filter, token))
        if (rows.length() == 0) {
            val body = JSONArray().put(JSONObject().put("user_id", userId).put("device_key", deviceKey))
            request(
                "POST",
                "cloud_sync_state?on_conflict=user_id,device_key",
                token,
                body.toString(),
                "resolution=ignore-duplicates,return=minimal",
            )
            rows = JSONArray(request("GET", filter, token))
        }
        if (rows.length() == 0) throw IOException("Could not initialize the SimpCloud sync cursor.")
        val row = rows.getJSONObject(0)
        return if (row.isNull("server_cursor")) null else row.optString("server_cursor").takeIf { it.isNotBlank() }
    }

    private fun deviceKey(): String =
        preferences.getString(KEY_DEVICE, null) ?: UUID.randomUUID().toString().also {
            preferences.edit().putString(KEY_DEVICE, it).apply()
        }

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
                val message = runCatching { JSONObject(responseText).optString("message") }.getOrNull()
                throw IOException(
                    "Cloud sync request failed (${response.code}): " +
                        (message?.takeIf { it.isNotBlank() } ?: responseText.take(180)),
                )
            }
            responseText
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun parseServerInstant(value: String): JavaInstant =
        JavaInstant.parse(if (value.endsWith("+00:00")) value.dropLast(6) + "Z" else value)

    private fun newerCursor(current: String?, candidate: String): String =
        if (current == null || parseServerInstant(candidate).isAfter(parseServerInstant(current))) candidate
        else current

    private companion object {
        const val KEY_DEVICE = "device_key"
        const val KEY_UPLOAD_CURSOR_TIME = "upload_cursor_time"
        const val KEY_UPLOAD_CURSOR_EVENT_ID = "upload_cursor_event_id"
        const val KEY_FULL_RECONCILE_DONE = "full_reconcile_done_v3"
        const val KEY_UPLOAD_RECONCILE_DONE = "upload_full_reconcile_done_v1"
        const val BATCH_SIZE = 200
        const val TIMEOUT_MS = 20_000L
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
