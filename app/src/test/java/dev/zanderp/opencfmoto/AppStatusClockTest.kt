package dev.zanderp.opencfmoto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class AppStatusClockTest {
    @Test fun needsBothTheSettingAndTheVogeChannel() {
        assertTrue(AppStatusClock.appliesTo(true, "37504"))
        assertFalse(AppStatusClock.appliesTo(false, "37504"))
        assertFalse(AppStatusClock.appliesTo(true, "37416"))
        assertFalse(AppStatusClock.appliesTo(true, null))
    }

    @Test fun settingIsOffByDefaultAndShowsInTheBannerOnlyWhenOn() {
        assertFalse(ClockLab.vogeClock)
        assertFalse(ClockLab.banner("37504").contains("vogeClock"))
        ClockLab.vogeClock = true
        try {
            assertTrue(ClockLab.banner("37504").endsWith("channel=37504 vogeClock=on"))
        } finally {
            ClockLab.vogeClock = false
        }
    }

    @Test fun onlyTheDefaultReplyIsUpgradedAndOnlyOnThatDash() {
        assertEquals(ClockQueryMode.ZONTES, AppStatusClock.queryMode(true, ClockQueryMode.EMPTY))
        assertEquals(ClockQueryMode.NO_ACK, AppStatusClock.queryMode(true, ClockQueryMode.NO_ACK))
        ClockQueryMode.entries.forEach { assertEquals(it, AppStatusClock.queryMode(false, it)) }
    }

    @Test fun escapesZoneLikeAndroidJson() {
        assertEquals("America\\/Santiago", String(AppStatusClock.escapeSlashes("America/Santiago".toByteArray())))
    }

    @Test fun oneWriteIsOptInAndKeepsTheSameBytes() {
        fun send(vararg one: Boolean): Pair<Int, ByteArray> {
            var writes = 0
            val out = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray) { writes++; super.write(b, 0, b.size) }
            }
            val frame = PxcFrame(0x10451, "{}".toByteArray())
            if (one.isEmpty()) frame.write(out) else frame.write(out, oneWrite = one[0])
            return writes to out.toByteArray()
        }
        val default = send()
        val single = send(true)
        assertEquals(2, default.first)
        assertEquals(1, single.first)
        val expected = byteArrayOf(0x51, 4, 1, 0, 18, 0, 0, 0, 0x43, 4, 1, 0, 0, 0, 0, 0, 0x7b, 0x7d)
        assertArrayEquals(expected, default.second)
        assertArrayEquals(expected, single.second)
    }
}
