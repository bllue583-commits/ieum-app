package kr.callbrief.pipeline

import android.content.Intent
import android.os.BatteryManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 12/11: the run woke itself thousands of times an hour off the plug (the charger trigger fired at once, the run only decided
 * and armed it again). The trigger now queues only with a plug in, and the wakes that only decide are counted per minute. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class WakeLoopGuardTest {
    private val t0=1_765_400_000_000L

    private fun battery(plugged:Int,status:Int):BatterySnapshot {
        val c=RuntimeEnvironment.getApplication()
        @Suppress("DEPRECATION")
        c.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL,80).putExtra(BatteryManager.EXTRA_SCALE,100)
            .putExtra(BatteryManager.EXTRA_PLUGGED,plugged).putExtra(BatteryManager.EXTRA_STATUS,status))
        return BatterySnapshot.read(c)
    }

    @Test fun theChargerTriggerQueuesTheRunOnlyWithAPlugIn() {
        var queued=0;var stale=0
        // Just unplugged: the status may still say charging, the plug says none: nothing queued, counted.
        assertFalse(CallTranscriptionPlug.fire(battery(0,BatteryManager.BATTERY_STATUS_CHARGING),{ queued++ }) { stale++ })
        assertEquals(0,queued);assertEquals(1,stale)
        // Plugged in, also when Samsung's battery protection holds the charge (not charging, plug in): queued.
        assertTrue(CallTranscriptionPlug.fire(battery(BatteryManager.BATTERY_PLUGGED_AC,BatteryManager.BATTERY_STATUS_CHARGING),{ queued++ }) { stale++ })
        assertTrue(CallTranscriptionPlug.fire(battery(BatteryManager.BATTERY_PLUGGED_USB,BatteryManager.BATTERY_STATUS_NOT_CHARGING),{ queued++ }) { stale++ })
        assertEquals(2,queued);assertEquals(1,stale)
        // The battery not read: as before, it queues; a failing count changes nothing.
        assertTrue(CallTranscriptionPlug.fire(null,{ queued++ }) { error("not counted") })
        assertFalse(CallTranscriptionPlug.fire(battery(0,BatteryManager.BATTERY_STATUS_DISCHARGING),{ queued++ }) { error("settings") })
        assertEquals(3,queued)
    }

    @Test fun aMinuteWithManyWakesThatOnlyDecideIsCountedOnce() {
        var o=JSONObject()
        // Ten in a minute: none counted. The eleventh counts the minute, the rest of it nothing more.
        repeat(PowerStats.BURST_WAKES) { o=PowerStats.noteBurst(o,t0+it*1_000L) }
        assertEquals(0,PowerText.dayBlock(o.optJSONObject("today"),0).getLong("wakeBurstMin"))
        repeat(50) { o=PowerStats.noteBurst(o,t0+11_000L+it*500L) }
        assertEquals(1,PowerText.dayBlock(o.optJSONObject("today"),0).getLong("wakeBurstMin"))
        // A new minute starts the count again: one wake a minute for an hour counts nothing.
        repeat(60) { o=PowerStats.noteBurst(o,t0+120_000L+it*61_000L) }
        assertEquals(1,PowerText.dayBlock(o.optJSONObject("today"),0).getLong("wakeBurstMin"))
        // The next busy minute counts again; the trigger's stale fires are in the day too. Numbers only.
        repeat(20) { o=PowerStats.noteBurst(o,t0+4_000_000L+it*100L) }
        o=PowerStats.add(o,t0+4_000_000L,"plugStale")
        val d=PowerText.dayBlock(o.optJSONObject("today"),0)
        assertEquals(2,d.getLong("wakeBurstMin"));assertEquals(1,d.getLong("plugStale"))
    }

    /** A stale fire is split by whether the system itself still says charging (unknown: only the total). */
    @Test fun staleFiresAreSplitByTheSystemsChargingState() {
        var o=JSONObject()
        o=CallTranscriptionPlug.staleCounts(o,t0,true);o=CallTranscriptionPlug.staleCounts(o,t0+1,true)
        o=CallTranscriptionPlug.staleCounts(o,t0+2,false);o=CallTranscriptionPlug.staleCounts(o,t0+3,null)
        val d=PowerText.dayBlock(o.optJSONObject("today"),0)
        assertEquals(4,d.getLong("plugStale"));assertEquals(2,d.getLong("plugStaleSysCharging"));assertEquals(1,d.getLong("plugStaleSysNot"))
    }

    /** 12/11 (cut): the 11th wake that only decided in a minute drops the charger trigger and does not arm it again; the next
     * hourly tick (a new minute) arms it as usual. Plugged in it is dropped as always. */
    @Test fun aBusyMinuteDropsTheChargerTriggerUntilTheNextTick() {
        var o=JSONObject();val arms=ArrayList<Boolean>()
        fun wake(at:Long) { o=PowerStats.noteBurst(o,at);arms+=CallTranscriptionWork.plugAfterWait(false,PowerStats.burstN(o)) }
        repeat(12) { wake(t0+it*1_000L) }
        assertEquals(List(10) { true }+listOf(false,false),arms)
        wake(t0+3_600_000L)
        assertTrue("the next tick arms it again",arms.last());assertEquals(1,PowerStats.burstN(o))
        assertFalse(CallTranscriptionWork.plugAfterWait(true,1))
        o=PowerStats.add(o,t0,"wakeBurstCut")
        assertEquals(1,PowerText.dayBlock(o.optJSONObject("today"),0).getLong("wakeBurstCut"))
    }
}
