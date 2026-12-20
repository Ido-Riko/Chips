package com.chips.beatsaber

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Collection equality can itself scan 20,000 scores; preparation inputs use identity. */
internal class BeatInput(private val value: Any?) {
    override fun equals(other: Any?) = other is BeatInput && value === other.value
    override fun hashCode() = System.identityHashCode(value)
}

/** Keeps the previous result visible while new inputs compute; cancelled workers cannot publish stale results. */
@Composable
internal fun <T> rememberBeatPreparation(vararg inputs: Any?, prepare: () -> T): T? {
    val state = remember { mutableStateOf<T?>(null) }
    val token = remember(*inputs) { Any() }
    val currentToken = rememberUpdatedState(token)
    LaunchedEffect(token) {
        val value = withContext(Dispatchers.Default) { prepare() }
        if (currentToken.value === token) state.value = value
    }
    return state.value
}

/**
 * Explicit sort options backed by stored BeatLeader snapshot fields.
 * Recent-only options exist only on /scores (accgraph omits them).
 * Rejected candidates: weighted PP contribution (weight not stored),
 * rank on map (not stored), mapper A-Z (not stored in BeatLeader/BeatSaver cache).
 */
internal val beatSortLabels = linkedMapOf(
    "timestamp" to "Date",
    "bpm" to "BPM",
    "stars" to "Stars",
    "accuracy" to "Accuracy %",
    "pp" to "PP",
    "title" to "Title A–Z",
    "mistakes" to "Mistakes",
    "max_combo" to "Max combo",
    "accuracy_gain" to "Acc gain",
    "pp_gain" to "PP gain",
    "duration" to "Length",
    "nps" to "NPS"
)

internal val recentOnlyBeatSorts = setOf(
    "mistakes", "max_combo", "accuracy_gain", "pp_gain", "duration", "nps"
)

internal fun beatSortOptions(recentMode: Boolean): List<String> =
    if (recentMode) beatSortLabels.keys.toList()
    else beatSortLabels.keys.filterNot { it in recentOnlyBeatSorts }

internal fun BeatScore.mistakesCount(): Double? {
    val values = listOf("missed_notes", "bad_cuts", "bomb_cuts", "walls_hit").mapNotNull { metric(it) }
    return if (values.isEmpty()) null else values.sum()
}

internal fun formatRelativeAge(timestampSeconds: Long?, nowSeconds: Long = System.currentTimeMillis() / 1000): String {
    if (timestampSeconds == null || timestampSeconds <= 0L) return "unavailable"
    val delta = nowSeconds - timestampSeconds
    if (delta < 60L) return "just now"
    if (delta < 3600L) return "${delta / 60L}m ago"
    if (delta < 86_400L) return "${delta / 3600L}h ago"
    val days = delta / 86_400L
    if (days < 30L) return "${days}d ago"
    if (days < 365L) return "${(days / 30L).coerceAtMost(11L)}mo ago"
    return "${days / 365L}y ago"
}

internal data class RecentSummary(
    val count: Int,
    val totalRetained: Int?,
    val oldestTimestamp: Long?,
    val rankedOverlapCount: Int
)

/**
 * Definition of "Recent": up to the latest 300 retained general-context scores from
 * BeatLeader GET /player/{id}/scores?sortBy=date&order=desc (3 pages x 100, deduplicated
 * by score ID). Not every failed/unsubmitted attempt is retained upstream.
 */
internal fun summarizeRecentPlays(snapshot: BeatSnapshot): RecentSummary {
    val scores = snapshot.scores
    val rankedBoards = snapshot.graph.mapTo(HashSet(snapshot.graph.size)) { it.leaderboardId }
    val oldest = scores.mapNotNull { it.timestamp.takeIf { ts -> ts > 0L } }.minOrNull()
    val total = snapshot.data.number("total_scores")?.toInt()?.takeIf { it >= scores.size }
    val overlap = scores.count { it.leaderboardId in rankedBoards }
    return RecentSummary(scores.size, total, oldest, overlap)
}

internal fun formatRecentCardLines(score: BeatScore): List<String> {
    if (score.scoreId == null) return emptyList()
    val lines = mutableListOf<String>()
    val line1 = mutableListOf<String>()
    score.mistakesCount()?.let { total -> line1 += "${fmt(total, 0)} mistakes" }
    if (score.fields.optBoolean("full_combo")) line1 += "FC"
    else score.metric("max_combo")?.let { line1 += "Combo ${fmt(it, 0)}" }
    score.metric("pauses")?.let { line1 += "${fmt(it, 0)} pauses" }
    if (line1.isNotEmpty()) lines += line1.joinToString(" · ")

    val line2 = mutableListOf<String>()
    val left = score.metric("left_cut")
    val right = score.metric("right_cut")
    if (left != null || right != null) line2 += "Cut ${fmt(left, 1)}/${fmt(right, 1)}"
    val accGain = score.metric("accuracy_gain")
    val ppGain = score.metric("pp_gain")
    val gains = mutableListOf<String>()
    if (accGain != null) gains += "${if (accGain >= 0) "+" else ""}${fmt(accGain, 2)}pp%"
    if (ppGain != null) gains += "${if (ppGain >= 0) "+" else ""}${fmt(ppGain, 1)} PP"
    if (gains.isNotEmpty()) line2 += "Δ ${gains.joinToString(" ")}"
    if (line2.isNotEmpty()) lines += line2.joinToString(" · ")
    return lines
}

internal class BeatSongs(val points: List<BeatScore>, val ordered: List<BeatScore>) {
    val byKey = points.associateBy { it.key }
    val orderedIndex = ordered.withIndex().associate { it.value.key to it.index }
}

internal fun prepareBeatSongs(source: List<BeatScore>, search: String, sortBy: String, ascending: Boolean): BeatSongs {
    val points = if (search.isBlank()) source else source.filter {
        "${it.song} ${it.difficulty} ${it.mode} ${it.modifiers}".contains(search, true)
    }
    return BeatSongs(points, sortBeatScores(points, sortBy, ascending))
}

internal fun BeatScore.axis(key: String): Double? = when (key) {
    "timestamp" -> timestamp.takeIf { it > 0L }?.toDouble()
    "mistakes" -> mistakesCount()
    else -> metric(key)
}

internal fun sortBeatScores(points: List<BeatScore>, metric: String, ascending: Boolean): List<BeatScore> {
    if (metric == "title") {
        return points.map { it to it.song.trim().takeIf { s -> s.isNotEmpty() } }
            .sortedWith(compareBy<Pair<BeatScore, String?>> { it.second == null }
                .thenComparator { a, b ->
                    val first = a.second; val second = b.second
                    if (first == null || second == null) 0
                    else if (ascending) first.compareTo(second, ignoreCase = true)
                    else second.compareTo(first, ignoreCase = true)
                }.thenBy { it.first.key })
            .map { it.first }
    }
    return points.map { it to it.axis(metric) }.sortedWith(compareBy<Pair<BeatScore, Double?>> { it.second == null }
        .thenComparator { a, b ->
            val first = a.second; val second = b.second
            if (first == null || second == null) 0 else if (ascending) first.compareTo(second) else second.compareTo(first)
        }.thenBy { it.first.key }).map { it.first }
}

internal class BeatScatter(val plotted: List<Triple<BeatScore, Double, Double>>,
                           val xBounds: Pair<Double, Double>, val yBounds: Pair<Double, Double>)

internal fun prepareBeatScatter(points: List<BeatScore>, x: String, y: String): BeatScatter {
    val plotted = points.mapNotNull { p -> p.axis(x)?.let { a -> p.axis(y)?.let { b -> Triple(p, a, b) } } }
    fun bounds(axis: String, value: (Triple<BeatScore, Double, Double>) -> Double): Pair<Double, Double> {
        if (plotted.isEmpty()) return 0.0 to 1.0
        val low = plotted.minOf(value); val high = plotted.maxOf(value)
        val padding = if (axis == "timestamp") 3600.0 else maxOf(kotlin.math.abs(low) * 0.05, 0.5)
        return if (low == high) low - padding to high + padding else low to high
    }
    return BeatScatter(plotted, bounds(x) { it.second }, bounds(y) { it.third })
}

/** A selected song moves to the front without copying or sorting the entire list. */
internal fun promoteBeatScore(ordered: List<BeatScore>, selectedIndex: Int?): List<BeatScore> {
    if (selectedIndex == null || selectedIndex == 0) return ordered
    return object : AbstractList<BeatScore>() {
        override val size get() = ordered.size
        override fun get(index: Int): BeatScore = ordered[when {
            index == 0 -> selectedIndex
            index <= selectedIndex -> index - 1
            else -> index
        }]
    }
}
