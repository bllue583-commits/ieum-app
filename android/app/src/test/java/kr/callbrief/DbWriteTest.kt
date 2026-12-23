package kr.callbrief

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** v5.7: the heartbeat's dbWrite: count, median and longest whole-store write of today and the day before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class DbWriteTest {
    private val now=Instant.parse("2026-12-23T03:00:00Z").toEpochMilli();private val day=86_400_000L
    @Test fun countsMedianAndLongestPerDay() {
        val first=DbWrite.add(null,listOf(longArrayOf(now-2*day,900L),longArrayOf(now-day,17_000L),longArrayOf(now,2_000L),longArrayOf(now,2_100L)))
        val h=DbWrite.heartbeat(now,DbWrite.add(first,listOf(longArrayOf(now,18_800L))))
        assertEquals("2026-12-23",h.getString("day"));assertEquals(3L,h.getLong("n"));assertEquals(18_800L,h.getLong("maxMs"))
        assertTrue("the median's bucket",h.getLong("p50Ms") in 2_100L..2_625L)
        val prev=h.getJSONObject("prev");assertEquals("2026-12-22",prev.getString("day"));assertEquals(1L,prev.getLong("n"));assertEquals(17_000L,prev.getLong("p50Ms"))
        assertEquals("two days stay",2,DbWrite.add(first,listOf(longArrayOf(now,1L))).length())
    }
    @Test fun noWritesAndALongerOneThanTheLastEdge() {
        val none=DbWrite.heartbeat(now,null);assertEquals(0L,none.getLong("n"));assertTrue(none.isNull("p50Ms"));assertTrue(none.isNull("maxMs"))
        val h=DbWrite.heartbeat(now,DbWrite.add(JSONObject(),listOf(longArrayOf(now,600_000L))))
        assertEquals(600_000L,h.getLong("p50Ms"));assertEquals(600_000L,h.getLong("maxMs"))
    }
}
