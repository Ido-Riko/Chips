package com.chips.aicontext

import com.chips.beatsaber.BeatScore
import com.chips.sleep.SleepEntry
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Brief 3b wire models. Field names match the backend contract in PR #14
 * (chips-backend/app/routers/ai_context.py) exactly; bodies are extra="forbid"
 * server-side, so nothing beyond the documented fields may be sent.
 */
internal val AI_CATEGORIES = listOf(
    "activity", "beat_saber", "sleep_hr_summary", "pantry",
    "drawing_feedback", "voice_history", "meals"
)
internal val AI_ACTIVITY_TYPES = listOf("WORKOUT", "BEAT_SABER", "DRAWING", "JAPANESE")
internal const val AI_MAX_BATCH = 500

internal data class AiTarget(val kind: String, val n: Int?) {
    init {
        require(kind == "daily" || kind == "per_week")
        if (kind == "per_week") require(n != null && n in 1..7)
    }
    fun encode(): JSONObject = JSONObject().put("kind", kind).apply {
        if (n != null) put("n", n)
    }
    companion object {
        fun decode(json: JSONObject): AiTarget =
            AiTarget(json.getString("kind"), if (json.isNull("n")) null else json.getInt("n"))
    }
}

internal data class AiSettings(
    val timezone: String,
    val weekStart: Int,
    val targets: Map<String, AiTarget>
) {
    fun encode(): JSONObject = JSONObject()
        .put("timezone", timezone)
        .put("week_start", weekStart)
        .put("targets", JSONObject().apply {
            // Full replace server-side: send every set target, omit unset ones.
            targets.forEach { (type, target) -> put(type, target.encode()) }
        })

    companion object {
        fun decode(json: JSONObject): AiSettings {
            val targets = mutableMapOf<String, AiTarget>()
            val raw = json.optJSONObject("targets") ?: JSONObject()
            for (type in AI_ACTIVITY_TYPES) {
                if (!raw.isNull(type)) raw.optJSONObject(type)?.let { targets[type] = AiTarget.decode(it) }
            }
            return AiSettings(json.getString("timezone"), json.getInt("week_start"), targets)
        }
    }
}

internal data class CategoryPolicy(val cloud: Boolean, val local: Boolean)

internal data class AiPolicy(
    val categories: Map<String, CategoryPolicy>,
    val version: Int
) {
    /** Partial PUTs reset omitted categories server-side, so always send all seven. */
    fun encode(): JSONObject = JSONObject().put("policy", JSONObject().apply {
        for (category in AI_CATEGORIES) {
            val policy = categories[category] ?: CategoryPolicy(cloud = false, local = true)
            put(category, JSONObject().put("cloud", policy.cloud).put("local", policy.local))
        }
    })

    companion object {
        fun decode(json: JSONObject): AiPolicy {
            val raw = json.getJSONObject("policy")
            val categories = AI_CATEGORIES.associateWith { category ->
                val entry = raw.optJSONObject(category)
                if (entry == null) CategoryPolicy(cloud = false, local = true)
                else CategoryPolicy(entry.getBoolean("cloud"), entry.getBoolean("local"))
            }
            return AiPolicy(categories, json.optInt("policy_version", 1))
        }
    }
}

internal data class PreviewBlock(val category: String, val text: String, val bytes: Int)

internal data class AiPreview(
    val providerKind: String,
    val policyVersion: Int,
    val included: List<PreviewBlock>,
    val blocked: List<PreviewBlock>,
    val noData: List<String>
) {
    companion object {
        fun decode(json: JSONObject): AiPreview {
            fun blocks(name: String): List<PreviewBlock> {
                val raw = json.optJSONObject(name) ?: return emptyList()
                return AI_CATEGORIES.mapNotNull { category ->
                    raw.optJSONObject(category)?.let {
                        PreviewBlock(category, it.optString("text"), it.optInt("bytes"))
                    }
                }
            }
            val noDataRaw = json.optJSONArray("no_data") ?: JSONArray()
            return AiPreview(
                providerKind = json.optString("provider_kind", "cloud"),
                policyVersion = json.optInt("policy_version", 1),
                included = blocks("included"),
                blocked = blocks("blocked"),
                noData = (0 until noDataRaw.length()).map { noDataRaw.getString(it) }
            )
        }
    }
}

/** One raw record ready for a sync batch, keyed by its server id. */
internal data class SyncRecord(val id: String, val body: JSONObject) {
    /** Stable fingerprint so unchanged records are not re-pushed. */
    val fingerprint: String = MessageDigest.getInstance("SHA-256")
        .digest(body.toString().toByteArray()).joinToString("") { "%02x".format(it) }
}

private val HEX = Regex("[0-9a-fA-F]{1,64}")

/**
 * BeatLeader recent scores -> sync records. Only scores with a real BeatLeader
 * score id are pushed; ranked-graph points have no per-play id and are skipped.
 * Accuracy is stored on the phone as a percent and sent as a 0..1 fraction.
 * Anything the server would reject (non-hex hash, blank names, out-of-range
 * numbers) is dropped here so one bad row cannot 422 the whole batch.
 */
internal fun beatScoreRecords(scores: List<BeatScore>): List<SyncRecord> =
    scores.mapNotNull { score ->
        val scoreId = score.scoreId ?: return@mapNotNull null
        if (scoreId <= 0 || score.song.isBlank() || score.difficulty.isBlank()) return@mapNotNull null
        if (!HEX.matches(score.hash)) return@mapNotNull null
        val playedAtMs = score.timestamp * 1000
        if (playedAtMs <= 0) return@mapNotNull null
        val pp = (score.metric("pp") ?: 0.0).coerceIn(0.0, 100000.0)
        val stars = (score.metric("stars") ?: 0.0).coerceIn(0.0, 100.0)
        SyncRecord(
            id = scoreId.toString(),
            body = JSONObject()
                .put("id", scoreId.toString())
                .put("played_at", playedAtMs)
                .put("accuracy", (score.accuracy / 100.0).coerceIn(0.0, 1.0))
                .put("pp", pp)
                .put("song_name", score.song.take(500))
                .put("difficulty", score.difficulty.take(64))
                .put("stars", stars)
                .put("map_hash", score.hash.lowercase())
        )
    }.distinctBy { it.id }

/**
 * Sleep sessions -> sync records: id, origin, start, end only. Stages and HR
 * samples never leave the phone. The local primary key is (origin, id) while
 * the server keys by id alone, so the pushed id is origin-qualified to keep
 * two sources' records from overwriting each other.
 */
internal fun sleepRecords(entries: List<SleepEntry>): List<SyncRecord> =
    entries.mapNotNull { entry ->
        if (entry.end <= entry.start || entry.id.isBlank() || entry.origin.isBlank()) return@mapNotNull null
        val id = "${entry.origin}:${entry.id}".take(128)
        SyncRecord(
            id = id,
            body = JSONObject()
                .put("id", id)
                .put("origin", entry.origin.take(200))
                .put("start_at", entry.start)
                .put("end_at", entry.end)
        )
    }.distinctBy { it.id }

internal data class SyncBatch(val records: List<SyncRecord>, val deletedIds: List<String>) {
    fun encode(): JSONObject = JSONObject()
        .put("records", JSONArray().apply { records.forEach { put(it.body) } })
        .put("deleted_ids", JSONArray(deletedIds))
}

/** Split into server-sized batches (each list capped at 500 server-side). */
internal fun syncBatches(records: List<SyncRecord>, deletedIds: List<String>): List<SyncBatch> {
    val recordChunks = records.chunked(AI_MAX_BATCH)
    val deletedChunks = deletedIds.chunked(AI_MAX_BATCH)
    return (0 until maxOf(recordChunks.size, deletedChunks.size)).map { index ->
        SyncBatch(
            records = recordChunks.getOrElse(index) { emptyList() },
            deletedIds = deletedChunks.getOrElse(index) { emptyList() }
        )
    }
}

/**
 * Diff current records against the fingerprints of what was last pushed.
 * Returns records to upsert and ids to tombstone. When [authoritative] is
 * false (Beat Saber, where the phone only retains the latest scores), ids
 * missing from [current] are kept, not tombstoned: aging out of the local
 * window is not a deletion.
 */
internal fun syncDiff(
    current: List<SyncRecord>,
    pushed: Map<String, String>,
    authoritative: Boolean
): Pair<List<SyncRecord>, List<String>> {
    val upserts = current.filter { pushed[it.id] != it.fingerprint }
    val currentIds = current.mapTo(mutableSetOf()) { it.id }
    val deleted = if (authoritative) pushed.keys.filter { it !in currentIds } else emptyList()
    return upserts to deleted
}
