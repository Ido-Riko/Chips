package com.chips.aicontext

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.chips.beatsaber.BeatSaberCache
import com.chips.beatsaber.BeatSnapshot
import com.chips.beatsaber.LOCAL_BEAT_CACHE
import com.chips.data.HttpActivityRemote
import com.chips.data.SyncCredentials
import com.chips.data.SyncFailure
import com.chips.sleep.SleepStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Brief 3b client for the AI context endpoints (PR #14). Talks only to the
 * owner's own server through the existing device credential, like every
 * other sync. Until PR #14 is merged and deployed these paths 404, which the
 * worker treats as "server not updated yet" and retries later.
 */
internal class AiContextRemote(private val config: SyncCredentials.Config) {
    init { require(config.endpoint.startsWith("https://")) { "HTTPS required" } }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS).build()

    private suspend fun request(path: String, method: String, body: JSONObject? = null): JSONObject {
        val builder = Request.Builder().url(config.endpoint + path)
            .header("Authorization", "Bearer ${config.token}")
        when (method) {
            "PUT" -> builder.put((body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()))
            else -> builder.get()
        }
        val response: Response = suspendCancellableCoroutine { continuation ->
            val call = client.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { _, value, _ -> value.close() }
                }
            })
        }
        response.use { r ->
            if (!r.isSuccessful) throw SyncFailure(r.code)
            val text = r.body?.string() ?: throw IOException("Empty AI context response")
            return JSONObject(text)
        }
    }

    suspend fun settings(): AiSettings = AiSettings.decode(request("/ai/settings", "GET"))
    suspend fun putSettings(settings: AiSettings): AiSettings =
        AiSettings.decode(request("/ai/settings", "PUT", settings.encode()))
    suspend fun policy(): AiPolicy = AiPolicy.decode(request("/ai/policy", "GET"))
    suspend fun putPolicy(policy: AiPolicy): AiPolicy =
        AiPolicy.decode(request("/ai/policy", "PUT", policy.encode()))
    suspend fun preview(providerKind: String): AiPreview =
        AiPreview.decode(request("/ai/context/preview?provider_kind=$providerKind", "GET"))

    suspend fun pushScores(batch: SyncBatch) { request("/sync/beat-saber-scores", "PUT", batch.encode()) }
    suspend fun pushSleep(batch: SyncBatch) { request("/sync/sleep-sessions", "PUT", batch.encode()) }
}

/**
 * What was last pushed, per server identity, so unchanged records are not
 * re-sent and removals can be tombstoned. Fingerprints only, no raw data.
 */
internal class AiContextPushState(context: Context) {
    private val prefs = context.getSharedPreferences("ai_context_sync", Context.MODE_PRIVATE)

    data class State(
        val playerId: String,
        val scores: Map<String, String>,
        val sleep: Map<String, String>
    )

    fun read(identity: String): State {
        val raw = prefs.getString(identity, null) ?: return State("", emptyMap(), emptyMap())
        return try {
            val json = JSONObject(raw)
            fun map(name: String): Map<String, String> {
                val obj = json.optJSONObject(name) ?: return emptyMap()
                return obj.keys().asSequence().associateWith { obj.getString(it) }
            }
            State(json.optString("player_id"), map("scores"), map("sleep"))
        } catch (_: Exception) {
            State("", emptyMap(), emptyMap())
        }
    }

    fun write(identity: String, state: State) {
        val json = JSONObject()
            .put("player_id", state.playerId)
            .put("scores", JSONObject(state.scores))
            .put("sleep", JSONObject(state.sleep))
        prefs.edit().putString(identity, json.toString()).apply()
    }
}

/**
 * Pushes Beat Saber scores and sleep sessions to the owner's server.
 * Idempotent: a full re-push is always safe. Failures never touch local
 * data or other syncs; WorkManager backoff handles retries.
 */
class AiContextSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val credentials = SyncCredentials(applicationContext)
            if (!credentials.connected()) return@withLock Result.success()
            val config = credentials.read() ?: return@withLock Result.success()
            try {
                val identity = HttpActivityRemote(config).identity()
                val remote = AiContextRemote(config)
                val stateStore = AiContextPushState(applicationContext)
                var state = stateStore.read(identity)

                // Beat Saber: latest retained scores only. Aging out of the
                // local window is not a deletion, so missing ids are kept;
                // removing/changing the profile tombstones everything pushed.
                val (playerId, scores) = readBeatScores()
                val scoreRecords = beatScoreRecords(scores)
                if (state.playerId.isNotEmpty() && state.playerId != playerId) {
                    for (batch in syncBatches(emptyList(), state.scores.keys.toList())) {
                        currentCoroutineContext().ensureActive()
                        remote.pushScores(batch)
                    }
                    state = state.copy(playerId = playerId, scores = emptyMap())
                    stateStore.write(identity, state)
                }
                if (playerId.isNotEmpty()) {
                    val (upserts, _) = syncDiff(scoreRecords, state.scores, authoritative = false)
                    for (batch in syncBatches(upserts, emptyList())) {
                        currentCoroutineContext().ensureActive()
                        remote.pushScores(batch)
                    }
                    val merged = state.scores + scoreRecords.associate { it.id to it.fingerprint }
                    state = state.copy(playerId = playerId, scores = merged)
                    stateStore.write(identity, state)
                }

                // Sleep: the local store is authoritative, so records that
                // disappeared (deleted in Health Connect, or local copy
                // removed) are tombstoned on the server.
                val sleep = SleepStore(applicationContext).use { sleepRecords(it.entries()) }
                val (sleepUpserts, sleepDeleted) = syncDiff(sleep, state.sleep, authoritative = true)
                for (batch in syncBatches(sleepUpserts, sleepDeleted)) {
                    currentCoroutineContext().ensureActive()
                    remote.pushSleep(batch)
                }
                state = state.copy(sleep = sleep.associate { it.id to it.fingerprint })
                stateStore.write(identity, state)
                Result.success()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // 404 = server not yet updated with PR #14; keep retrying on
                // the periodic schedule instead of failing permanently.
                if ((e as? SyncFailure)?.code in listOf(401, 403, 422)) Result.failure()
                else Result.retry()
            }
        }
    }

    private fun readBeatScores(): Pair<String, List<com.chips.beatsaber.BeatScore>> {
        val cache = BeatSaberCache(applicationContext)
        try {
            val saved = cache.read(LOCAL_BEAT_CACHE) ?: return "" to emptyList()
            val playerId = saved.optString("player_id").takeUnless { it == "null" } ?: ""
            val snapshot = saved.optJSONObject("snapshot")?.let {
                runCatching { BeatSnapshot.decode(it) }.getOrNull()
            }
            return playerId to (snapshot?.scores ?: emptyList())
        } finally {
            cache.close()
        }
    }

    companion object {
        private val syncMutex = Mutex()
        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        fun schedule(context: Context, retryNow: Boolean = false) {
            if (!SyncCredentials(context).connected()) return
            val manager = WorkManager.getInstance(context)
            manager.enqueueUniqueWork(
                "ai-context-sync",
                if (retryNow) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<AiContextSyncWorker>().setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            )
            manager.enqueueUniquePeriodicWork(
                "ai-context-periodic", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<AiContextSyncWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(constraints).build()
            )
        }
        fun cancel(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork("ai-context-sync")
            manager.cancelUniqueWork("ai-context-periodic")
        }
    }
}
