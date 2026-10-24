package dev.zanderp.opencfmoto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FixFilterTest {
    // ~11 m per 0.0001° of latitude.
    private val lat = 45.0
    private val lon = 5.0

    @Test
    fun networkFixIgnoredWhileGpsAnswers() {
        val f = FixFilter()
        assertTrue(f.accept("gps", lat, lon, 5f, 1_000))
        assertFalse(f.accept("network", lat + 0.002, lon, 150f, 2_000))
        assertTrue(f.accept("gps", lat + 0.0001, lon, 5f, 2_500))
    }

    @Test
    fun networkFixUsedWhenGpsIsSilent() {
        val f = FixFilter()
        assertTrue(f.accept("gps", lat, lon, 5f, 1_000))
        assertTrue(f.accept("network", lat + 0.0005, lon, 40f, 15_000))
    }

    @Test
    fun outOfOrderFixDropped() {
        val f = FixFilter()
        assertTrue(f.accept("gps", lat, lon, 5f, 5_000))
        assertFalse(f.accept("gps", lat, lon, 5f, 4_000))
    }

    @Test
    fun veryInaccurateFixDroppedWhenWeHaveAGoodOne() {
        val f = FixFilter()
        assertTrue(f.accept("fused", lat, lon, 4f, 1_000))
        assertFalse(f.accept("fused", lat + 0.003, lon, 300f, 2_000))
    }

    @Test
    fun impossibleJumpDroppedThenAcceptedIfItPersists() {
        val f = FixFilter()
        assertTrue(f.accept("gps", lat, lon, 5f, 1_000))
        // 1.1 km in 1 s.
        assertFalse(f.accept("gps", lat + 0.01, lon, 5f, 2_000))
        assertFalse(f.accept("gps", lat + 0.01, lon, 5f, 2_100))
        assertTrue(f.accept("gps", lat + 0.01, lon, 5f, 2_200))
    }

    @Test
    fun normalRidingAccepted() {
        val f = FixFilter()
        var t = 1_000L
        var la = lat
        repeat(20) {
            assertTrue(f.accept("gps", la, lon, 6f, t))
            la += 0.0002 // ~22 m per second ≈ 80 km/h
            t += 1_000
        }
    }
}
