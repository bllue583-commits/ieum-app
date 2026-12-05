package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.bench.PowerConfig
import kr.co.callsummary.core.android.AndroidSqlPort
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.sin

/** v5.0 r31-1 (DESIGN_V8 11-2, 11-4, 11-6): 밤 따라잡기. 00:30..05:00 KST off the charger with at least 60%: a night run of the
 * next morning report's calls, the shortest first, within `power.nightMin` minutes (with the next piece) and 12% of the
 * battery, on its own ledger (the day's battery budget and gap untouched). Generated values only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class R31NightTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val minute=60_000L;private val hour=60*minute
    /** 2026-11-08 (a Sunday) at [h]:[m] KST ([d] the day of November). */
    private fun kst(h:Int,m:Int=0,d:Int=8)=LocalDate.of(2026,11,d).atTime(h,m).atZone(TranscriptionPower.KST).toInstant().toEpochMilli()
    private var clock=kst(1,30)
    private val rate=16000
    private val wavs=HashMap<String,ByteArray>()
    private var seq=0

    @Before fun setup() {
        context=RuntimeEnvironment.getApplication();TranscriptionPower.resetBudgetForHost()
        CallTranscriptionStore(context){ clock }.close()
        port().use { p -> p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT OR IGNORE INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER);null } }
    }
    @After fun done() { TranscriptionPower.resetBudgetForHost() }

    private fun snap(pct:Int=80,plugged:String="none",powerSave:Boolean=false,temp:Int?=300,inCall:Boolean=false)=
        BatterySnapshot(pct,plugged,if(plugged=="none") "discharging" else "charging",powerSave,0,null,temp,inCall)
    private fun run(d:PowerPolicy.Decision)=d as PowerPolicy.Decision.Run
    private fun wait(d:PowerPolicy.Decision)=d as PowerPolicy.Decision.Wait
    private fun decide(at:Long,b:PowerBudget=PowerBudget(pieceMs=minute),s:BatterySnapshot=snap(),midRun:Boolean=false)=PowerPolicy.decide(s,b,at,midRun)

    // ---- decide: the night's hours ----
    @Test fun theNightIsFromHalfPastMidnightToFive() {
        assertEquals("00:29 is the day's battery rules",PowerPolicy.Mode.BATTERY,run(decide(kst(0,29))).mode)
        val d=run(decide(kst(0,30)))
        assertEquals(PowerPolicy.Mode.NIGHT,d.mode);assertEquals(TranscriptionPower.THREADS_OTHER,d.threads);assertEquals(TranscriptionPower.SELF_END_MS,d.runLimitMs)
        assertEquals(PowerPolicy.Mode.NIGHT,run(decide(kst(4,44))).mode)
        // 11-6 M2: none begins after 04:45 (the day's rules decide then); a run going on may finish up to 05:00.
        assertEquals("04:46, a new run",PowerPolicy.Mode.BATTERY,run(decide(kst(4,46))).mode)
        assertEquals("04:46, between pieces",PowerPolicy.Mode.NIGHT,run(decide(kst(4,46),midRun=true)).mode)
        assertEquals("the run limit ends at 05:00",5*minute,run(decide(kst(4,55),midRun=true)).runLimitMs)
        assertEquals("05:00 is not the night",PowerPolicy.Mode.BATTERY,run(decide(kst(5,0))).mode)
        assertEquals(PowerPolicy.Mode.BATTERY,run(decide(kst(5,0),midRun=true)).mode)
        assertFalse(PowerStats.stillRuns(null,snap(),kst(5,0),PowerPolicy.Mode.NIGHT,null))
        assertTrue(PowerStats.stillRuns(null,snap(),kst(4,50),PowerPolicy.Mode.NIGHT,null))
    }

    @Test fun underSixtyPercentTheNightWaitsAndAPlugTakesOver() {
        assertEquals("low",wait(decide(kst(1,0),s=snap(pct=59))).reason)
        assertEquals("59% waits in the night's hours even under the day's 40% rule","low",wait(decide(kst(4,50),s=snap(pct=59))).reason)
        assertEquals(PowerPolicy.Mode.NIGHT,run(decide(kst(1,0),s=snap(pct=60))).mode)
        assertEquals("59% in the afternoon is the day's battery",PowerPolicy.Mode.BATTERY,run(decide(kst(14,0),s=snap(pct=59))).mode)
        assertEquals(PowerPolicy.Mode.PLUGGED,run(decide(kst(1,0),s=snap(pct=30,plugged="ac"))).mode)
        assertEquals("inCall",wait(decide(kst(1,0),s=snap(inCall=true))).reason)
        assertEquals("powerSave",wait(decide(kst(1,0),s=snap(powerSave=true))).reason)
        assertEquals("hot",wait(decide(kst(1,0),s=snap(temp=401))).reason)
    }

    @Test fun theDaysBudgetAndGapDoNotHoldTheNight() {
        val spent=PowerBudget(batteryRunMs=TranscriptionPower.BATTERY_BUDGET_MS,lastBatteryRunEndMs=kst(0,55),pieceMs=minute)
        assertEquals(PowerPolicy.Mode.NIGHT,run(decide(kst(1,0),spent)).mode)
        assertEquals("budget",wait(decide(kst(14,0),spent)).reason)
    }

    @Test fun theNightsMinutesCountTheNextPieceAndTheShareStopsAtTwelvePercent() {
        // 145 of 150 minutes and a 1-minute piece: on, limited to what is left; 149.5 and a 1-minute piece: the limit (M3).
        assertEquals(5*minute,run(decide(kst(2,0),PowerBudget(nightRunMs=145*minute,pieceMs=minute))).runLimitMs)
        assertEquals("budget",wait(decide(kst(2,0),PowerBudget(nightRunMs=150*minute-30_000,pieceMs=minute))).reason)
        assertEquals("min",PowerPolicy.nightHit(PowerBudget(nightRunMs=150*minute-30_000,pieceMs=minute)))
        val cap=5_000_000L
        assertNull(PowerPolicy.nightHit(PowerBudget(nightUah=cap*12/100-1,capacityUah=cap,pieceMs=minute)))
        assertEquals("pct",PowerPolicy.nightHit(PowerBudget(nightUah=cap*12/100,capacityUah=cap,pieceMs=minute)))
        assertEquals("budget",wait(decide(kst(2,0),PowerBudget(nightUah=cap*12/100,capacityUah=cap,pieceMs=minute))).reason)
        // The plug-drop check of a plugged-in run in the night's hours weighs the night's minutes, not the day's.
        val day=PowerBudget(batteryRunMs=TranscriptionPower.BATTERY_BUDGET_MS)
        assertTrue(PowerPolicy.plugDropFits(day,minute,minute,kst(1,0)))
        assertFalse(PowerPolicy.plugDropFits(day,minute,minute,kst(14,0)))
        assertFalse(PowerPolicy.plugDropFits(day,minute,minute))
    }

    @Test fun nightMinComesFromTheConfigAndZeroTurnsTheNightOff() {
        assertEquals(150,TranscriptionPower.nightMin);assertEquals("default",TranscriptionPower.nightMinSrc)
        for((text,want) in listOf("""{"power":{"nightMin":0}}""" to 0,"""{"power":{"nightMin":180}}""" to 180,"""{"power":{"nightMin":120,"budgetMin":40}}""" to 120,
                """{"power":{"nightMin":181}}""" to null,"""{"power":{"nightMin":-1}}""" to null,"""{"power":{"nightMin":"150"}}""" to null,
                """{"power":{"nightMin":12.5}}""" to null,"""{"power":{"budgetMin":40}}""" to null,null to null))
            assertEquals(text,want,PowerConfig.nightMinOf(text))
        TranscriptionPower.load(JSONObject().put(PipelineSettingsKeys.POWER_NIGHT_MIN,120))
        assertEquals(120,TranscriptionPower.nightMin);assertEquals("config",TranscriptionPower.nightMinSrc)
        TranscriptionPower.load(JSONObject().put(PipelineSettingsKeys.POWER_NIGHT_MIN,181))
        assertEquals(150,TranscriptionPower.nightMin);assertEquals("default",TranscriptionPower.nightMinSrc)
        TranscriptionPower.load(JSONObject().put(PipelineSettingsKeys.POWER_NIGHT_MIN,0))
        assertEquals(0,TranscriptionPower.nightMin)
        // Off: the day's rules at 01:00 (59% runs on battery, today's short calls), no night wake before it.
        assertFalse(PowerPolicy.nightHours(kst(1,0)));assertFalse(PowerPolicy.beforeNight(kst(22,0)))
        assertEquals(PowerPolicy.Mode.BATTERY,run(decide(kst(1,0),s=snap(pct=59))).mode)
        assertEquals(0,PowerText.heartbeat(null,kst(1,0)).getInt("nightMin"))
        assertEquals("config",PowerText.heartbeat(null,kst(1,0)).getString("nightMinSrc"))
    }

    @Test fun theNightsWakeIsSetForTheNextHalfPastMidnight() {
        assertTrue(PowerPolicy.beforeNight(kst(21,0)));assertFalse(PowerPolicy.beforeNight(kst(20,59)))
        assertTrue(PowerPolicy.beforeNight(kst(0,29)));assertFalse(PowerPolicy.beforeNight(kst(0,30)))
        assertEquals(kst(0,30,d=9),PowerPolicy.nextNightMs(kst(22,0)))
        assertEquals(kst(0,30),PowerPolicy.nextNightMs(kst(0,10)))
        // At 22:00 the night's window starts at today's 00:00 (the report of the 9th holds the 8th).
        assertEquals(kst(0,0),QueueOrder.fromMs(PowerPolicy.nextNightMs(kst(22,0))))
    }

    // ---- the ledger: today.night, never battery ----
    @Test fun aNightRunGoesToItsOwnLedgerAndTheDaysBudgetIsUntouched() {
        val o=PowerStats.noteRun(null,kst(1,30),PowerPolicy.Mode.NIGHT,20*minute,5*minute,300_000)
        val t=o.getJSONObject("today")
        assertFalse(t.has("battery"));assertFalse(o.has("lastBatteryRunEndMs"))
        val n=t.getJSONObject("night")
        assertEquals(1,n.getInt("runs"));assertEquals(20L,n.getLong("min"));assertEquals(5L,n.getLong("audioMin"))
        assertEquals(300L,n.getLong("mAh"));assertEquals(kst(1,10),n.getLong("firstMs"))
        val o2=PowerStats.noteRun(o,kst(2,0),PowerPolicy.Mode.NIGHT,10*minute,minute,100_000)
        val n2=o2.getJSONObject("today").getJSONObject("night")
        assertEquals(30L,n2.getLong("min"));assertEquals(400_000L,n2.getLong("uah"));assertEquals("the first run's start stays",kst(1,10),n2.getLong("firstMs"))
        val b=PowerStats.budget(o2,snap(),kst(2,5))
        assertEquals(0L,b.batteryRunMs);assertEquals(0L,b.lastBatteryRunEndMs);assertEquals(30*minute,b.nightRunMs);assertEquals(400_000L,b.nightUah)
        // The afternoon's battery run has the whole day's budget and no gap.
        val day=run(PowerPolicy.decide(snap(),PowerStats.budget(o2,snap(),kst(14,0)),kst(14,0)))
        assertEquals(PowerPolicy.Mode.BATTERY,day.mode);assertEquals(TranscriptionPower.SELF_END_MS,day.runLimitMs)
        // The heartbeat.
        val beat=PowerText.heartbeat(o2,kst(2,5))
        val night=beat.getJSONObject("today").getJSONObject("night")
        assertEquals(30L,night.getLong("min"));assertEquals(400L,night.getLong("mAh"));assertEquals(kst(1,10),night.getLong("firstMs"))
        assertEquals(0L,beat.getJSONObject("today").getJSONObject("battery").getLong("min"))
        assertEquals(150,beat.getInt("nightMin"));assertEquals("default",beat.getString("nightMinSrc"))
        assertEquals(150,beat.getJSONObject("today").getInt("nightMin"));assertEquals("none",beat.getJSONObject("today").getString("nightHit"))
        assertEquals("pct",PowerText.heartbeat(PowerStats.noteNightHit(o2,kst(3,0),"pct"),kst(3,0)).getJSONObject("today").getString("nightHit"))
        // The morning's verdict reads the night as today's (05:00 is still the same day).
        assertEquals(30L,PowerText.heartbeat(o2,kst(5,30)).getJSONObject("today").getJSONObject("night").getLong("min"))
        assertTrue(PowerText.heartbeat(o2,kst(5,30,d=9)).getJSONObject("prev").getJSONObject("night").getLong("min")==30L)
    }

    // ---- the night's window: the next report's calls, any length from 1 s, the shortest first ----
    private fun port()=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql"))
    private fun wav(seconds:Double):ByteArray {
        val n=(rate*seconds).toInt();val out=ByteArray(44+n*2)
        val h=ByteBuffer.wrap(out,0,44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray());h.putInt(36+n*2);h.put("WAVE".toByteArray());h.put("fmt ".toByteArray());h.putInt(16)
        h.putShort(1);h.putShort(1);h.putInt(rate);h.putInt(rate*2);h.putShort(2);h.putShort(16);h.put("data".toByteArray());h.putInt(n*2)
        for(t in 0 until n){ val v=(sin(2*PI*330*t/rate)*6000).toInt();out[44+2*t]=(v and 0xff).toByte();out[45+2*t]=((v shr 8) and 0xff).toByte() }
        return out
    }
    /** A stored recording (1 byte a millisecond, so the size tells the length before it is decoded). */
    private fun rec(id:String,startedMs:Long,seconds:Double) {
        wavs[id]=wav(seconds)
        val sha="%064x".format(++seq);val cipher="%064x".format(1000+seq);val bytes=(seconds*1000).toLong()
        port().use { p -> p.transaction {
            val o=GeneralLocalStore.OWNER
            p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,modified_at_ms,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision,original_started_at_ms) VALUES(?,?,'g1',?,?,'audio/wav',?,?,?,?,1,1,1,?)",
                id,o,"doc_$id","$id.wav",bytes,startedMs,startedMs,startedMs,startedMs)
            p.execute("INSERT INTO content_blobs VALUES(?,?)",sha,bytes)
            p.execute("INSERT INTO source_versions VALUES(?,1,?,?,?,?)",id,sha,bytes,startedMs,"obs_$id")
            p.execute("INSERT INTO local_files VALUES(?,'content://generated/tree',?,?,'sig',?,?)",id,"doc_$id","content://generated/document/$id",sha,null)
            p.execute("INSERT INTO local_visibility(recording_id) VALUES(?)",id)
            p.execute("INSERT INTO vault2_refs VALUES(?,1,?,?,?,?,?,?)",id,o,sha,bytes,GeneralLocalStore.ALIAS,cipher,bytes+28);null } }
        keys[id]=CallTranscriptionStore.Key(id,1,sha)
    }
    private val keys=HashMap<String,CallTranscriptionStore.Key>()
    private val model=object:PipelineSttModel { override val modelSha256="a".repeat(64);override val runtimeSha256="b".repeat(64);override val modelName="m";override fun verifiedModelFile()=File("m") }
    private val sunk=mutableListOf<String>()
    private val sink=object:CallTranscriptSink { override fun onTranscript(transcript:CallTranscript){ sunk+=transcript.recordingId } }
    private fun state(s:CallTranscriptionStore,id:String)=s.rows().single { it.first.recordingId==id }.second

    @Test fun aNightRunTakesTheNextReportsCallsShortestFirstAndLeavesTheRest() {
        clock=kst(1,30)
        val from=QueueOrder.fromMs(clock)
        assertEquals("before the 05:00 report: yesterday 00:00",kst(0,0,d=7),from)
        rec("long",kst(10,0,d=7),200.0)      // over 3 minutes: a night run takes it too, last
        rec("midOld",kst(9,0,d=7),90.0)
        rec("midNew",kst(23,0,d=7),90.0)     // the same length: the newer first
        rec("short",kst(0,40),5.0)
        rec("tiny",kst(0,50),0.5)            // under a second: not taken
        rec("old",kst(15,0,d=6),30.0)        // before yesterday: the charger's
        rec("charger",kst(11,0,d=7),20.0)    // charging_only (the native run died under it): the charger's
        val t=CallTranscriber { _,pcm,_ -> clock+=pcm.size/160;listOf(CallTranscript.Segment(0,pcm.size*1000L/rate,"말")) }
        CallTranscriptionStore(context,{ clock },{}).use { s ->
            s.offerAll(s.candidates(),{ null })
            val k=keys.getValue("charger");s.noteDeadline(k);s.noteDeadline(k);assertTrue(s.chargingOnly(k))
            val w=CallTranscriptionStore.BatteryWindow(from,1.0,night=true)
            assertEquals(5_000L,s.nextShortLengthMs(w))
            assertNull("unknown length (no size ratio) is not taken",s.nextQueued(null,CallTranscriptionStore.BatteryWindow(from,null,night=true)))
            val pass=CallTranscriptionRunner(s,model,PipelineAudioDecoder(),t,read={ c -> PipelineBytesInput(wavs.getValue(c.key.recordingId).copyOf()) },
                skipReason={ null },sink={ sink },now={ clock },battery=w,rate={ 0.1 }).run()
            assertEquals("IDLE",pass.state)
            assertEquals(listOf("short","midNew","midOld","long"),sunk)
            for(id in listOf("tiny","old","charger")) assertEquals(id,"QUEUED",state(s,id))
            // The day's battery window of the same moment takes none of them (today's 20 s..3 min only).
            assertNull(s.nextQueued(null,CallTranscriptionStore.BatteryWindow(PowerPolicy.dayStartMs(clock),1.0)))
        }
    }
}
