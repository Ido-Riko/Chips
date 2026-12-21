package com.chips.aicontext

import com.chips.beatsaber.BeatScore
import com.chips.sleep.SleepEntry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiContextModelsTest {
    private fun score(
        scoreId: Long? = 42,
        accuracy: Double = 92.5,
        hash: String = "ABC123",
        song: String = "Song",
        timestamp: Long = 1_765_792_800
    ): BeatScore {
        val fields = JSONObject()
            .put("score_id", scoreId ?: JSONObject.NULL)
            .put("pp", 123.4)
            .put("stars", 8.5)
        return BeatScore(
            key = scoreId?.toString() ?: "board", leaderboardId = "board", song = song,
            hash = hash, mode = "Standard", difficulty = "Expert",
            accuracy = accuracy, timestamp = timestamp, fields = fields
        )
    }

    @Test fun beatScoreMapsToServerSchema() {
        val records = beatScoreRecords(listOf(score()))
        assertEquals(1, records.size)
        val body = records.single().body
        assertEquals("42", body.getString("id"))
        assertEquals(1_765_792_800_000, body.getLong("played_at"))
        assertEquals(0.925, body.getDouble("accuracy"), 1e-9)
        assertEquals(123.4, body.getDouble("pp"), 1e-9)
        assertEquals("Song", body.getString("song_name"))
        assertEquals("Expert", body.getString("difficulty"))
        assertEquals(8.5, body.getDouble("stars"), 1e-9)
        assertEquals("abc123", body.getString("map_hash"))
        // extra="forbid" server-side: exactly these fields, nothing else.
        assertEquals(
            setOf("id", "played_at", "accuracy", "pp", "song_name", "difficulty", "stars", "map_hash"),
            body.keys().asSequence().toSet()
        )
    }

    @Test fun beatScoresWithoutPlayIdOrValidHashAreSkipped() {
        val records = beatScoreRecords(
            listOf(
                score(scoreId = null),          // ranked-graph point, no per-play id
                score(scoreId = 7, hash = "not-hex!"),
                score(scoreId = 8, song = "  "),
                score(scoreId = 9)
            )
        )
        assertEquals(listOf("9"), records.map { it.id })
    }

    @Test fun sleepMapsToServerSchemaWithoutStages() {
        val entry = SleepEntry(
            id = "hc-1", origin = "com.example.gadgetbridge",
            start = 1_765_746_000_000, end = 1_765_774_800_000,
            offset = 7200, stages = "[{\"stage\":4,\"start\":1,\"end\":2}]"
        )
        val body = sleepRecords(listOf(entry)).single().body
        assertEquals("com.example.gadgetbridge:hc-1", body.getString("id"))
        assertEquals("com.example.gadgetbridge", body.getString("origin"))
        assertEquals(1_765_746_000_000, body.getLong("start_at"))
        assertEquals(1_765_774_800_000, body.getLong("end_at"))
        assertEquals(setOf("id", "origin", "start_at", "end_at"), body.keys().asSequence().toSet())
        assertFalse(body.toString().contains("stage"))
    }

    @Test fun sleepRejectsInvalidSessions() {
        val backwards = SleepEntry("x", "origin", start = 2000, end = 1000, offset = null, stages = "[]")
        assertTrue(sleepRecords(listOf(backwards)).isEmpty())
    }

    @Test fun diffUpsertsChangedAndTombstonesRemovedWhenAuthoritative() {
        val a = SyncRecord("a", JSONObject().put("id", "a"))
        val b = SyncRecord("b", JSONObject().put("id", "b"))
        val pushed = mapOf("a" to a.fingerprint, "gone" to "old")
        val (upserts, deleted) = syncDiff(listOf(a, b), pushed, authoritative = true)
        assertEquals(listOf("b"), upserts.map { it.id })
        assertEquals(listOf("gone"), deleted)
    }

    @Test fun diffKeepsMissingIdsWhenNotAuthoritative() {
        // Beat Saber scores aging out of the retained window are not deletions.
        val pushed = mapOf("old-score" to "fingerprint")
        val (upserts, deleted) = syncDiff(emptyList(), pushed, authoritative = false)
        assertTrue(upserts.isEmpty())
        assertTrue(deleted.isEmpty())
    }

    @Test fun batchesRespectServerCap() {
        val records = (1..1200).map { SyncRecord(it.toString(), JSONObject().put("id", it.toString())) }
        val deleted = (1..600).map { "d$it" }
        val batches = syncBatches(records, deleted)
        assertEquals(3, batches.size)
        assertTrue(batches.all { it.records.size <= 500 && it.deletedIds.size <= 500 })
        assertEquals(1200, batches.sumOf { it.records.size })
        assertEquals(600, batches.sumOf { it.deletedIds.size })
        val encoded = batches.first().encode()
        assertEquals(setOf("records", "deleted_ids"), encoded.keys().asSequence().toSet())
    }

    @Test fun settingsRoundTripAndFullReplaceShape() {
        val settings = AiSettings(
            timezone = "Asia/Jerusalem", weekStart = 0,
            targets = mapOf(
                "WORKOUT" to AiTarget("per_week", 3),
                "JAPANESE" to AiTarget("daily", null)
            )
        )
        val encoded = settings.encode()
        assertEquals("Asia/Jerusalem", encoded.getString("timezone"))
        assertEquals(0, encoded.getInt("week_start"))
        assertEquals(3, encoded.getJSONObject("targets").getJSONObject("WORKOUT").getInt("n"))
        assertFalse(encoded.getJSONObject("targets").getJSONObject("JAPANESE").has("n"))
        assertEquals(settings, AiSettings.decode(JSONObject(encoded.toString()).apply {
            // Server always serializes both kind and n.
            getJSONObject("targets").getJSONObject("JAPANESE").put("n", JSONObject.NULL)
        }))
    }

    @Test fun policyEncodeSendsAllCategoriesWithCloudOffDefault() {
        val policy = AiPolicy(
            categories = mapOf("activity" to CategoryPolicy(cloud = true, local = true)),
            version = 2
        )
        val encoded = policy.encode().getJSONObject("policy")
        assertEquals(AI_CATEGORIES.toSet(), encoded.keys().asSequence().toSet())
        assertTrue(encoded.getJSONObject("activity").getBoolean("cloud"))
        for (category in AI_CATEGORIES - "activity") {
            assertFalse(encoded.getJSONObject(category).getBoolean("cloud"))
            assertTrue(encoded.getJSONObject(category).getBoolean("local"))
        }
    }

    @Test fun policyAndPreviewDecode() {
        val policy = AiPolicy.decode(
            JSONObject(
                """{"policy":{"activity":{"cloud":false,"local":true}},"policy_version":3}"""
            )
        )
        assertEquals(3, policy.version)
        assertEquals(CategoryPolicy(false, true), policy.categories["meals"])

        val preview = AiPreview.decode(
            JSONObject(
                """{"provider_kind":"cloud","policy_version":3,
                   "included":{"activity":{"text":"activity workout: 2/7 days\n","bytes":26}},
                   "blocked":{"pantry":{"text":"[not shared with this provider]","bytes":31}},
                   "no_data":["meals"]}"""
            )
        )
        assertEquals("cloud", preview.providerKind)
        assertEquals(listOf("activity"), preview.included.map { it.category })
        assertEquals(26, preview.included.single().bytes)
        assertEquals(listOf("pantry"), preview.blocked.map { it.category })
        assertEquals(listOf("meals"), preview.noData)
    }
}
