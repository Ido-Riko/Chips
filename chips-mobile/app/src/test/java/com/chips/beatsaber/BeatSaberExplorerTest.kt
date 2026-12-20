package com.chips.beatsaber

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BeatSaberExplorerTest {
    @Test fun relativeAgeFormattingBoundariesAndMissing() {
        val now = 1_800_000_000L
        assertEquals("unavailable", formatRelativeAge(null, now))
        assertEquals("unavailable", formatRelativeAge(0L, now))
        assertEquals("unavailable", formatRelativeAge(-100L, now))
        assertEquals("just now", formatRelativeAge(now + 10L, now))
        assertEquals("just now", formatRelativeAge(now, now))
        assertEquals("just now", formatRelativeAge(now - 59L, now))
        assertEquals("1m ago", formatRelativeAge(now - 60L, now))
        assertEquals("59m ago", formatRelativeAge(now - 3599L, now))
        assertEquals("1h ago", formatRelativeAge(now - 3600L, now))
        assertEquals("23h ago", formatRelativeAge(now - 86_399L, now))
        assertEquals("1d ago", formatRelativeAge(now - 86_400L, now))
        assertEquals("29d ago", formatRelativeAge(now - 29L * 86_400L, now))
        assertEquals("1mo ago", formatRelativeAge(now - 30L * 86_400L, now))
        assertEquals("2mo ago", formatRelativeAge(now - 60L * 86_400L, now))
        assertEquals("11mo ago", formatRelativeAge(now - 364L * 86_400L, now))
        assertEquals("1y ago", formatRelativeAge(now - 365L * 86_400L, now))
        assertEquals("2y ago", formatRelativeAge(now - 730L * 86_400L, now))
    }

    @Test fun refreshCooldownRemainingBoundaries() {
        val now = 1_800_000_100L
        assertEquals(0L, beatRefreshCooldownRemaining(null, now))
        assertEquals(60L, beatRefreshCooldownRemaining(now, now))
        assertEquals(42L, beatRefreshCooldownRemaining(now - 18L, now))
        assertEquals(1L, beatRefreshCooldownRemaining(now - 59L, now))
        assertEquals(0L, beatRefreshCooldownRemaining(now - 60L, now))
        assertEquals(0L, beatRefreshCooldownRemaining(now - 120L, now))
        assertEquals(0L, beatRefreshCooldownRemaining(now + 10L, now))
    }

    @Test fun sortOptionsGateRecentOnlySorts() {
        val ranked = beatSortOptions(recentMode = false)
        assertTrue(ranked.containsAll(listOf("timestamp", "bpm", "stars", "accuracy", "pp", "title")))
        for (recentOnly in recentOnlyBeatSorts) {
            assertFalse("Unexpected recent-only sort in ranked mode: $recentOnly", recentOnly in ranked)
        }
        val recent = beatSortOptions(recentMode = true)
        assertTrue(recent.containsAll(ranked))
        assertTrue(recent.containsAll(recentOnlyBeatSorts))
    }
}
