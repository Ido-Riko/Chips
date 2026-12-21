package com.chips.beatsaber

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.chips.data.SyncCredentials
import com.chips.ui.theme.ChipsTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.ServerSocket
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.concurrent.thread

class BeatSaberTest {
    @get:Rule val compose = createComposeRule()

    private fun awaitChart() {
        compose.waitUntil(5000) { compose.onAllNodesWithTag("beat-scatter").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun point() = JSONObject().put("key", "board91").put("leaderboard_id", "board91")
        .put("song_name", "Test song").put("hash", "a".repeat(40)).put("mode", "Standard")
        .put("difficulty", "ExpertPlus").put("accuracy", 93.0).put("timestamp", 1794500000L)
        .put("stars", 8.0).put("pass_rating", 7.5).put("acc_rating", 8.5).put("pp", 250.0).put("score_id", JSONObject.NULL)
        .put("modifiers", "").put("tech_rating", JSONObject.NULL)

    private fun snapshot() = JSONObject().put("version", 1).put("player_id", "player1")
        .put("fetched_at", 1794500100L).put("profile", JSONObject().put("name", "Test player").put("pp", 1000))
        .put("graph", JSONArray().put(point())).put("scores", JSONArray().put(point()))
        .put("history", JSONArray()).put("total_scores", 1).put("coverage", "Retained scores, not every attempt.")

    @Test fun mapEnrichmentKeepsTheSameDetailsSheet() {
        val state = mutableStateOf(BeatSaberState(playerId = "player1", snapshot = BeatSnapshot.decode(snapshot())))
        compose.setContent { ChipsTheme { BeatSaberScreen(state.value, {}, {}, {}, {}, {}, {}) } }
        awaitChart()
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-score-board91"))
        compose.onNodeWithTag("beat-score-board91").performClick()
        compose.onNodeWithTag("beat-detail-sheet").assertExists()
        val original = compose.onNodeWithTag("beat-detail-sheet").fetchSemanticsNode().id
        compose.runOnIdle {
            state.value = state.value.copy(snapshot = BeatSnapshot.decode(snapshot().put("graph", JSONArray().put(point().put("bpm", 145)))))
        }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Song BPM · ${fmt(145.0, 1)}").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(original, compose.onNodeWithTag("beat-detail-sheet").fetchSemanticsNode().id)
    }

    @Test fun chartShowsNamedNumberedAxesAndKeepsPointsSelectable() {
        val scores = listOf(point(), point().put("key", "middle").put("stars", 10).put("accuracy", 94),
            point().put("key", "end").put("stars", 12).put("accuracy", 95))
        val data = BeatSnapshot.decode(snapshot().put("graph", JSONArray(scores))).graph
        var selected: String? = null
        compose.setContent { ChipsTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Column(Modifier.padding(20.dp)) { ScoreScatter(data, "stars", "accuracy", null) { selected = it.key } } } } }
        compose.onNodeWithTag("beat-axis-x").assertIsDisplayed()
        compose.onNodeWithTag("beat-axis-y").assertIsDisplayed()
        awaitChart()
        compose.onNodeWithTag("beat-scatter").assertContentDescriptionEquals(
            "X axis: Stars. Ticks: ${fmt(8.0, 1)}, ${fmt(10.0, 1)}, ${fmt(12.0, 1)}. " +
                "Y axis: Accuracy %. Ticks: ${listOf(93.0, 93.5, 94.0, 94.5, 95.0).joinToString { fmt(it, 2) }}. Score details are also available in the list.")
        // The top/right endpoint is inset by half its measured tick label, within the hit radius.
        awaitChart()
        compose.onNodeWithTag("beat-scatter").performTouchInput { click(androidx.compose.ui.geometry.Offset(width - 16.dp.toPx(), 12.dp.toPx())) }
        compose.waitUntil(5000) { selected != null }
        compose.runOnIdle { assertEquals("end", selected) }
    }

    @Test fun fullPortfolioCanDrawZoomPanResetAndSelectAnExactScore() {
        val data = (0 until 20000).map { i ->
            BeatScore(i.toString(), "board$i", "Song $i", "hash$i", "Standard", "Expert", 90.0,
                1700000000L + i, JSONObject().put("stars", i.toDouble()))
        }
        val selected = mutableStateOf<String?>(null)
        compose.setContent { ChipsTheme { Column { ScoreScatter(data, "stars", "accuracy", selected.value) { selected.value = it.key } } } }
        awaitChart()
        compose.onNodeWithTag("beat-zoom-in").performClick()
        compose.onNodeWithTag("beat-pan-3").performClick()
        compose.onNodeWithTag("beat-zoom-reset").performClick()
        compose.onNodeWithTag("beat-scatter").performTouchInput { click(center) }
        compose.waitUntil(5000) { selected.value != null }
        // All scores remain candidates; a middle hit must select a middle score, not an endpoint/sample.
        assertTrue(selected.value!!.toInt() in 9000..11000)
    }

    @Test fun chartZoomButtonsPinchPanAndResetKeepAxesInSync() {
        val points = listOf(point().put("stars", 8).put("accuracy", 92),
            point().put("key", "end").put("stars", 12).put("accuracy", 96))
        val data = BeatSnapshot.decode(snapshot().put("graph", JSONArray(points))).graph
        compose.setContent { ChipsTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Column(Modifier.padding(20.dp)) { ScoreScatter(data, "stars", "accuracy", null) {} } } } }
        awaitChart()
        compose.onNodeWithTag("beat-zoom-in").performClick()
        awaitChart()
        compose.onNodeWithTag("beat-scatter").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoom ${fmt(2.0, 1)}×"))
        awaitChart()
        compose.onNodeWithTag("beat-scatter").assert(hasContentDescription("X axis: Stars. Ticks: ${fmt(9.0, 2)}, ${fmt(10.0, 2)}, ${fmt(11.0, 2)}", substring = true))
        compose.onNodeWithTag("beat-pan-3").performClick()
        awaitChart()
        compose.onNodeWithTag("beat-scatter").assert(hasContentDescription("X axis: Stars. Ticks: ${fmt(9.5, 2)}, ${fmt(10.5, 2)}, ${fmt(11.5, 2)}", substring = true))
        compose.onNodeWithTag("beat-zoom-reset").performClick()
        awaitChart()
        compose.onNodeWithTag("beat-scatter").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoom ${fmt(1.0, 1)}×"))
        awaitChart()
        compose.onNodeWithTag("beat-scatter").performTouchInput {
            down(0, center.copy(x = center.x - 20.dp.toPx()))
            down(1, center.copy(x = center.x + 20.dp.toPx()))
            moveTo(0, center.copy(x = center.x - 60.dp.toPx()))
            moveTo(1, center.copy(x = center.x + 60.dp.toPx()))
            up(0); up(1)
        }
        awaitChart()
        compose.onNodeWithTag("beat-scatter").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoom ${fmt(1.0, 1)}×").not())
        compose.onNodeWithTag("beat-zoom-reset").performClick()
        compose.onNodeWithTag("beat-zoom-out").assertIsNotEnabled()
    }

    @Test fun explorerKeepsSetupAndDiagnosticsOutOfTheMainView() {
        compose.setContent { ChipsTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BeatSaberScreen(BeatSaberState(playerId = "player1", snapshot = BeatSnapshot.decode(snapshot())), {}, {}, {}, {}, {}, {})
        } } }
        compose.onNodeWithTag("beat-player-id").assertDoesNotExist()
        compose.onNodeWithText("Retained scores, not every attempt.").assertDoesNotExist()
        compose.onNodeWithText("X · Stars").assertDoesNotExist()
        compose.onNodeWithTag("beat-zoom-status").assertDoesNotExist()
        compose.onNodeWithTag("beat-axis-x").performClick()
        compose.onNodeWithText("BPM", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("beat-axis-x").assert(hasText("BPM ▾"))
        compose.onNodeWithTag("beat-profile").performClick()
        compose.onNodeWithTag("beat-player-id").assertExists()
    }

    @Test fun firstPointTapPreviewsAndTemporarilyPromotesSongWithoutOpeningDetails() {
        val graph = JSONArray().put(point().put("timestamp", 1794400000L))
            .put(point().put("key", "newer").put("song_name", "Newer song").put("timestamp", 1794500000L))
        val data = BeatSnapshot.decode(snapshot().put("graph", graph))
        var requests = 0
        compose.setContent { ChipsTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BeatSaberScreen(BeatSaberState(playerId = "player1", snapshot = data), {}, {}, {}, {}, {}, { requests++ })
        } } }
        // Both points share coordinates; the first imported point wins this overlap.
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-scatter"))
        awaitChart()
        compose.onNodeWithTag("beat-scatter").performTouchInput { click(center) }
        compose.waitUntil(5000) { compose.onAllNodesWithTag("beat-point-preview").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("beat-point-preview").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("beat-point-preview").assert(hasText("Test song"))
        compose.onNodeWithTag("beat-point-preview").assert(hasText("${fmt(8.0)} ★ · ExpertPlus"))
        compose.onNodeWithTag("beat-detail-stars").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, requests) }
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-score-newer"))
        val promoted = compose.onNodeWithTag("beat-score-board91").fetchSemanticsNode().boundsInRoot.top
        val other = compose.onNodeWithTag("beat-score-newer").fetchSemanticsNode().boundsInRoot.top
        assertTrue(promoted < other)
        compose.onNodeWithTag("beat-sort-menu").performScrollTo().performClick()
        compose.onNodeWithTag("beat-sort-stars").performClick()
        compose.onNodeWithTag("beat-point-preview").assertDoesNotExist()
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-scatter"))
        awaitChart()
        compose.onNodeWithTag("beat-scatter").performTouchInput { click(center) }
        compose.waitUntil(5000) { compose.onAllNodesWithTag("beat-point-preview").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("beat-point-preview").performScrollTo().performClick()
        compose.onNodeWithTag("beat-detail-stars").assertExists()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test fun bpmSortReusesSavedSongDataAndKeepsMissingValuesLast() {
        val recent = point().put("bpm", 180)
        val imported = BeatSnapshot.decode(snapshot().put("scores", JSONArray().put(recent)))
        assertEquals(180.0, imported.graph.single().metric("bpm")!!, 0.0)
        val slow = imported.graph.single().copy(key = "slow", fields = point().put("bpm", 90))
        val unknown = imported.graph.single().copy(key = "unknown", fields = point().put("bpm", JSONObject.NULL))
        val points = listOf(unknown, imported.graph.single(), slow)
        assertEquals(listOf("slow", "board91", "unknown"), sortBeatScores(points, "bpm", true).map { it.key })
        assertEquals(listOf("board91", "slow", "unknown"), sortBeatScores(points, "bpm", false).map { it.key })
    }

    @Test fun cacheSurvivesReopenIsolatesEnrollmentAndDeletesImportsOnly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "beat-test-${UUID.randomUUID()}.db"
        var cache = BeatSaberCache(context, name)
        val a = enrollmentKey(SyncCredentials.Config("https://a.test/api/v1", "token-a"))
        val b = enrollmentKey(SyncCredentials.Config("https://a.test/api/v1", "token-b"))
        try {
            cache.write(a, JSONObject().put("player_id", "player1").put("snapshot", snapshot()))
            cache.write(a, JSONObject().put("map_id", "abc"), "map-a")
            cache.close(); cache = BeatSaberCache(context, name)
            assertEquals(93.0, BeatSnapshot.decode(cache.read(a)!!.getJSONObject("snapshot")).scores.single().accuracy, 0.0)
            assertNull(cache.read(b))
            cache.write(b, JSONObject().put("player_id", "player2"))
            cache.clear(a)
            assertNull(cache.read(a)); assertNull(cache.read(a, "map-a"))
            assertEquals("player2", cache.read(b)!!.getString("player_id"))
        } finally { cache.close(); context.deleteDatabase(name) }
    }

    @Test fun malformedSnapshotsAreRejectedAndMissingMetricsRemainMissing() {
        val good = BeatSnapshot.decode(snapshot())
        assertNull(good.graph.single().metric("tech_rating"))
        assertEquals(93.0, good.graph.single().accuracy, 0.0)
        val bad = snapshot().put("graph", JSONArray().put(point().put("accuracy", 9300)))
        assertThrows(IllegalArgumentException::class.java) { BeatSnapshot.decode(bad) }
    }

    @Test fun scoreSelectionShowsDetailsWhenMapEnrichmentFails() {
        val selected = mutableStateOf(BeatSaberState(playerId = "player1", snapshot = BeatSnapshot.decode(snapshot())))
        compose.setContent {
            ChipsTheme {
                BeatSaberScreen(selected.value, {}, {}, {}, {}, {}, { score ->
                    selected.value = selected.value.copy(mapKey = score.key, mapError = "Map temporarily unavailable")
                })
            }
        }
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-score-board91"))
        compose.onNodeWithTag("beat-score-board91").performClick()
        compose.onNodeWithTag("beat-detail-stars").performScrollTo().assertTextEquals("Stars · ${fmt(8.0)} ★")
        compose.onNodeWithTag("beat-detail-pass").performScrollTo().assertTextEquals("Pass rating · ${fmt(7.5)}")
        compose.onNodeWithTag("beat-detail-acc").performScrollTo().assertTextEquals("Acc rating · ${fmt(8.5)}")
        compose.onNodeWithTag("beat-detail-tech").performScrollTo().assertTextEquals("Tech rating · —")
        compose.onNodeWithText("Map temporarily unavailable").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open BeatLeader").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Retry map details").performScrollTo().assertIsDisplayed()
    }

    @Test fun publicApiReadsMapDirectlyWithoutSendingAnEnrollmentToken() = runBlocking {
        ServerSocket(0).use { server ->
            var auth: String? = null
            val worker = thread {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    var line = reader.readLine()
                    while (!line.isNullOrEmpty()) {
                        if (line.startsWith("Authorization:")) auth = line
                        line = reader.readLine()
                    }
                    val body = JSONObject().put("id", "test-map").put("metadata", JSONObject().put("bpm", 150))
                        .put("versions", JSONArray().put(JSONObject().put("hash", "a".repeat(40))
                            .put("diffs", JSONArray().put(JSONObject().put("characteristic", "Standard").put("difficulty", "ExpertPlus").put("nps", 5)))))
                        .toString()
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                }
            }
            val response = BeatLeaderApi(saver = "http://127.0.0.1:${server.localPort}/".toHttpUrl())
                .map("a".repeat(40), "Standard", "ExpertPlus")
            worker.join(3000)
            assertEquals("test-map", response.getString("map_id"))
            assertEquals(5.0, response.getDouble("nps"), 0.0)
            assertNull(auth)
        }
    }

    @Test fun newSortsHandleAscendingDescendingAndMissingValuesLast() {
        fun make(key: String, song: String, extra: JSONObject.() -> Unit) =
            BeatScore(key, "board-$key", song, "a".repeat(40), "Standard", "ExpertPlus", 92.0, 1794500000L,
                point().put("key", key).put("leaderboard_id", "board-$key").put("song_name", song)
                    .put("score_id", key.hashCode().toLong().coerceAtLeast(1L)).apply(extra))

        val alpha = make("alpha", "alpha") {
            put("missed_notes", 1).put("bad_cuts", 0).put("bomb_cuts", 0).put("walls_hit", 0)
            put("max_combo", 500).put("accuracy_gain", 1.5).put("pp_gain", 10.0)
            put("duration", 120.0).put("nps", 4.0)
        }
        val zeta = make("zeta", "Zeta") {
            put("missed_notes", 3).put("bad_cuts", 2).put("bomb_cuts", 1).put("walls_hit", 0)
            put("max_combo", 150).put("accuracy_gain", -0.5).put("pp_gain", -2.0)
            put("duration", 240.0).put("nps", 8.5)
        }
        val missing = make("missing", "   ") {
            put("missed_notes", JSONObject.NULL).put("bad_cuts", JSONObject.NULL)
            put("bomb_cuts", JSONObject.NULL).put("walls_hit", JSONObject.NULL)
            put("max_combo", JSONObject.NULL).put("accuracy_gain", JSONObject.NULL)
            put("pp_gain", JSONObject.NULL).put("duration", JSONObject.NULL).put("nps", JSONObject.NULL)
        }
        val items = listOf(missing, zeta, alpha)

        assertEquals(listOf("alpha", "zeta", "missing"), sortBeatScores(items, "title", true).map { it.key })
        assertEquals(listOf("zeta", "alpha", "missing"), sortBeatScores(items, "title", false).map { it.key })

        assertEquals(listOf("alpha", "zeta", "missing"), sortBeatScores(items, "mistakes", true).map { it.key })
        assertEquals(listOf("zeta", "alpha", "missing"), sortBeatScores(items, "mistakes", false).map { it.key })

        assertEquals(listOf("zeta", "alpha", "missing"), sortBeatScores(items, "max_combo", true).map { it.key })
        assertEquals(listOf("alpha", "zeta", "missing"), sortBeatScores(items, "max_combo", false).map { it.key })

        assertEquals(listOf("zeta", "alpha", "missing"), sortBeatScores(items, "accuracy_gain", true).map { it.key })
        assertEquals(listOf("alpha", "zeta", "missing"), sortBeatScores(items, "accuracy_gain", false).map { it.key })

        assertEquals(listOf("zeta", "alpha", "missing"), sortBeatScores(items, "pp_gain", true).map { it.key })
        assertEquals(listOf("alpha", "zeta", "missing"), sortBeatScores(items, "pp_gain", false).map { it.key })

        assertEquals(listOf("alpha", "zeta", "missing"), sortBeatScores(items, "duration", true).map { it.key })
        assertEquals(listOf("zeta", "alpha", "missing"), sortBeatScores(items, "duration", false).map { it.key })

        assertEquals(listOf("alpha", "zeta", "missing"), sortBeatScores(items, "nps", true).map { it.key })
        assertEquals(listOf("zeta", "alpha", "missing"), sortBeatScores(items, "nps", false).map { it.key })
    }

    @Test fun recentModeShowsSummaryOverlapDetailsAndRecentOnlySorts() {
        val now = 1_800_000_000L
        val rankedBoard = point().put("key", "shared-board").put("leaderboard_id", "shared-board")
            .put("song_name", "Shared Song").put("timestamp", now - 5L * 86_400L)
        val recentShared = point().put("key", "101").put("score_id", 101L).put("leaderboard_id", "shared-board")
            .put("song_name", "Shared Song").put("timestamp", now - 3L * 86_400L)
            .put("missed_notes", 1).put("bad_cuts", 1).put("bomb_cuts", 0).put("walls_hit", 0)
            .put("max_combo", 420).put("pauses", 2).put("left_cut", 108.5).put("right_cut", 110.2)
            .put("accuracy_gain", 0.45).put("pp_gain", 3.2)
        val recentOnly = point().put("key", "102").put("score_id", 102L).put("leaderboard_id", "unranked-board")
            .put("song_name", "Unranked Song").put("timestamp", now - 10L * 86_400L)
            .put("full_combo", true).put("missed_notes", 0).put("bad_cuts", 0).put("bomb_cuts", 0).put("walls_hit", 0)
            .put("pauses", 0)
        val snap = BeatSnapshot.decode(
            snapshot().put("fetched_at", now - 120L)
                .put("graph", JSONArray().put(rankedBoard))
                .put("scores", JSONArray().put(recentShared).put(recentOnly))
                .put("total_scores", 50)
        )
        val summary = summarizeRecentPlays(snap)
        assertEquals(2, summary.count)
        assertEquals(50, summary.totalRetained)
        assertEquals(1, summary.rankedOverlapCount)
        assertEquals(now - 10L * 86_400L, summary.oldestTimestamp)

        compose.setContent {
            ChipsTheme {
                BeatSaberScreen(BeatSaberState(playerId = "player1", snapshot = snap), {}, {}, {}, {}, {}, {}, nowSeconds = { now })
            }
        }
        awaitChart()
        // Recent-only sort option is hidden in Ranked mode.
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-sort-menu"))
        compose.onNodeWithTag("beat-sort-menu").performClick()
        compose.onNodeWithTag("beat-sort-mistakes").assertDoesNotExist()
        compose.onNodeWithTag("beat-sort-title").assertExists()
        compose.onNodeWithTag("beat-sort-direction").performClick()

        // Switch to Recent mode.
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-mode-recent"))
        compose.onNodeWithTag("beat-mode-recent").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("beat-recent-summary").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Recent: last 2 plays of 50 retained", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("beat-recent-overlap").assertTextEquals("1 of 2 recent plays are also ranked")

        // Recent cards show relative age and recent-only details.
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-score-101"))
        compose.onNodeWithTag("beat-score-101").assert(hasText("3d ago", substring = true))
        compose.onNodeWithTag("beat-score-101").assert(hasText("2 mistakes · Combo 420 · 2 pauses", substring = true))
        compose.onNodeWithTag("beat-score-101").assert(hasText("Cut 108.5/110.2 · Δ +0.45pp% +3.2 PP", substring = true))

        // Recent-only sort option appears in Recent mode.
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-sort-menu"))
        compose.onNodeWithTag("beat-sort-menu").performClick()
        compose.onNodeWithTag("beat-sort-mistakes").assertExists()
    }

    @Test fun refreshCooldownDisablesButtonCountsDownAndReenables() {
        val fetched = 1_800_000_000L
        val clock = java.util.concurrent.atomic.AtomicLong(fetched + 18L)
        val snap = BeatSnapshot.decode(snapshot().put("fetched_at", fetched))
        compose.setContent {
            ChipsTheme {
                BeatSaberScreen(BeatSaberState(playerId = "player1", snapshot = snap), {}, {}, {}, {}, {}, {}, nowSeconds = { clock.get() })
            }
        }
        compose.onNodeWithTag("beat-refresh").assertIsNotEnabled()
        compose.onNodeWithTag("beat-refresh-cooldown").assertTextEquals("Refreshed just now · next in 42s")
        clock.set(fetched + 60L)
        compose.waitUntil(3000) { compose.onAllNodesWithTag("beat-refresh-cooldown").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("beat-refresh").assertIsEnabled()
    }

    @Test fun axisSortAndModeChangesPreserveScrollAndAvoidBlankChart() {
        val now = 1_800_000_000L
        val graph = JSONArray()
        val scores = JSONArray()
        for (i in 0 until 25) {
            val g = point().put("key", "g$i").put("leaderboard_id", "b$i").put("song_name", "Ranked $i")
                .put("timestamp", now - i * 3600L).put("stars", 5.0 + i * 0.2).put("accuracy", 90.0 + (i % 8))
                .put("pp", 100.0 + i * 10.0)
            val s = point().put("key", "s$i").put("score_id", 200L + i).put("leaderboard_id", "b$i")
                .put("song_name", "Recent $i").put("timestamp", now - i * 1800L)
                .put("stars", 4.5 + i * 0.25).put("accuracy", 88.0 + (i % 10)).put("pp", 90.0 + i * 8.0)
            graph.put(g); scores.put(s)
        }
        val snap = BeatSnapshot.decode(snapshot().put("fetched_at", now - 120L).put("graph", graph).put("scores", scores))
        compose.setContent {
            ChipsTheme {
                BeatSaberScreen(BeatSaberState(playerId = "player1", snapshot = snap), {}, {}, {}, {}, {}, {}, nowSeconds = { now })
            }
        }
        awaitChart()
        // Change axis: chart stays mounted (never replaced with "Preparing graph…").
        compose.onNodeWithTag("beat-axis-x").performClick()
        compose.onNodeWithText("PP", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Preparing graph…").assertDoesNotExist()
        compose.onNodeWithTag("beat-scatter").assertExists()

        // Scroll down to song list, change sort, and verify we did not jump back to top.
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-sort-menu"))
        val sortTopBefore = compose.onNodeWithTag("beat-sort-menu").fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithTag("beat-sort-menu").performClick()
        compose.onNodeWithTag("beat-sort-stars").performClick()
        compose.waitForIdle()
        val sortTopAfterSort = compose.onNodeWithTag("beat-sort-menu").fetchSemanticsNode().boundsInRoot.top
        assertEquals("Sort change jumped scroll position", sortTopBefore, sortTopAfterSort, 24f)

        // Scroll down to card index 5, change sort direction, and verify we stay down in the list (header off-screen).
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-score-g10"))
        compose.onNodeWithText("Beat Saber").assertDoesNotExist()
        compose.onNodeWithTag("beat-saber-screen").performScrollToNode(hasTestTag("beat-mode-recent"))
        val modeTopBefore = compose.onNodeWithTag("beat-mode-recent").fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithTag("beat-mode-recent").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("beat-recent-summary").fetchSemanticsNodes().isNotEmpty() }
        val modeTopAfter = compose.onNodeWithTag("beat-mode-recent").fetchSemanticsNode().boundsInRoot.top
        assertEquals("Mode switch jumped scroll position", modeTopBefore, modeTopAfter, 24f)
        compose.onNodeWithText("Preparing graph…").assertDoesNotExist()
        compose.onNodeWithTag("beat-scatter").assertExists()
    }
}
