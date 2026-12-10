package com.hermesandroid.relay.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hermesandroid.relay.network.upstream.GatewayReplayWatermark
import com.hermesandroid.relay.network.upstream.GatewayReplayWatermarkKey
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Durable per-session replay watermark store (Hermes 1.0 `client.hello`).
 *
 * Owns its own Preferences file ([GATEWAY_REPLAY_WATERMARKS]) so edits never
 * contend with the shared `relay_settings` DataStore. The set is persisted
 * as one JSON string and bounded to [MAX_ENTRIES] most-recently-updated
 * entries (the server accepts at most 256 hello sessions).
 */
interface GatewayReplayWatermarkStore {
    suspend fun readAll(): List<GatewayReplayWatermark>

    /** Entries for one normalized backend key (route clients share a backend). */
    suspend fun readForBackend(backendKey: String): List<GatewayReplayWatermark> =
        readAll().filter { it.backendKey == backendKey }

    suspend fun record(watermark: GatewayReplayWatermark)

    suspend fun drop(key: GatewayReplayWatermarkKey)

    suspend fun clearBackend(backendKey: String)
}

class InMemoryGatewayReplayWatermarkStore : GatewayReplayWatermarkStore {
    private val lock = Any()
    private val entries = LinkedHashMap<GatewayReplayWatermarkKey, GatewayReplayWatermark>()

    override suspend fun readAll(): List<GatewayReplayWatermark> =
        synchronized(lock) { entries.values.toList() }

    override suspend fun record(watermark: GatewayReplayWatermark) {
        synchronized(lock) {
            val merged = watermarkEntries(listOfNotNull(entries[watermark.key]), watermark)
            entries[watermark.key] = merged.first()
            trimToLimit(entries, MAX_ENTRIES)
        }
    }

    override suspend fun drop(key: GatewayReplayWatermarkKey) {
        synchronized(lock) { entries.remove(key) }
    }

    override suspend fun clearBackend(backendKey: String) {
        synchronized(lock) { entries.values.removeAll { it.backendKey == backendKey } }
    }

    private fun trimToLimit(
        map: MutableMap<GatewayReplayWatermarkKey, GatewayReplayWatermark>,
        limit: Int,
    ) {
        while (map.size > limit) {
            val oldest = map.values.minByOrNull(GatewayReplayWatermark::updatedAt) ?: break
            map.remove(oldest.key)
        }
    }
}

class DataStoreGatewayReplayWatermarkStore(
    private val dataStore: DataStore<Preferences>,
    private val now: () -> Long = System::currentTimeMillis,
) : GatewayReplayWatermarkStore {
    constructor(context: Context) : this(context.applicationContext.gatewayReplayWatermarksDataStore)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    override suspend fun readAll(): List<GatewayReplayWatermark> {
        val preferences = runCatching { dataStore.data.first() }.getOrNull() ?: return emptyList()
        return decode(preferences)
    }

    override suspend fun record(watermark: GatewayReplayWatermark) {
        dataStore.edit { preferences ->
            val existing = decode(preferences).filter { it.key != watermark.key }
            val merged = watermarkEntries(existing, watermark)
            preferences[KEY_WATERMARKS] = json.encodeToString(
                GatewayReplayWatermarkSet(watermarks = merged.takeLast(MAX_ENTRIES)),
            )
        }
    }

    override suspend fun drop(key: GatewayReplayWatermarkKey) {
        dataStore.edit { preferences ->
            val remaining = decode(preferences).filterNot { it.key == key }
            if (remaining.isEmpty()) {
                preferences.remove(KEY_WATERMARKS)
            } else {
                preferences[KEY_WATERMARKS] = json.encodeToString(
                    GatewayReplayWatermarkSet(watermarks = remaining),
                )
            }
        }
    }

    override suspend fun clearBackend(backendKey: String) {
        dataStore.edit { preferences ->
            val remaining = decode(preferences).filterNot { it.backendKey == backendKey }
            if (remaining.isEmpty()) {
                preferences.remove(KEY_WATERMARKS)
            } else {
                preferences[KEY_WATERMARKS] = json.encodeToString(
                    GatewayReplayWatermarkSet(watermarks = remaining),
                )
            }
        }
    }

    private fun decode(preferences: Preferences): List<GatewayReplayWatermark> {
        val raw = preferences[KEY_WATERMARKS] ?: return emptyList()
        val set = runCatching { json.decodeFromString<GatewayReplayWatermarkSet>(raw) }
            .getOrNull() ?: return emptyList()
        if (set.schemaVersion != GatewayReplayWatermarkSet.CURRENT_SCHEMA) return emptyList()
        return set.watermarks
            .filter { it.sessionId.isNotBlank() }
            .distinctBy(GatewayReplayWatermark::key)
            .sortedBy(GatewayReplayWatermark::updatedAt)
            .takeLast(MAX_ENTRIES)
    }

    private companion object {
        val KEY_WATERMARKS = stringPreferencesKey("gateway_replay_watermarks_v1")
    }
}

private val Context.gatewayReplayWatermarksDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "gateway_replay_watermarks")

internal const val MAX_WATERMARK_ENTRIES = 256

private const val MAX_ENTRIES = MAX_WATERMARK_ENTRIES

/**
 * Pure merge for one backend|profile|session key: seq is monotonic within
 * an epoch; when the epoch changes the incoming seq wins outright (the old
 * epoch's counter is meaningless). Returns exactly one entry.
 */
internal fun watermarkEntries(
    existing: List<GatewayReplayWatermark>,
    incoming: GatewayReplayWatermark,
): List<GatewayReplayWatermark> {
    val current = existing.firstOrNull { it.key == incoming.key } ?: return listOf(incoming)
    val epochChanged = incoming.epoch != null && current.epoch != null &&
        incoming.epoch != current.epoch
    val merged = when {
        epochChanged -> incoming
        incoming.lastSeq > current.lastSeq -> incoming
        else -> current.copy(
            epoch = incoming.epoch ?: current.epoch,
            updatedAt = maxOf(current.updatedAt, incoming.updatedAt),
        )
    }
    return listOf(merged)
}

@Serializable
private data class GatewayReplayWatermarkSet(
    val schemaVersion: Int = CURRENT_SCHEMA,
    val watermarks: List<GatewayReplayWatermark>,
) {
    companion object {
        const val CURRENT_SCHEMA = 1
    }
}
