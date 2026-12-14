package kr.callbrief.pipeline

import android.provider.CallLog
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v4.2 r23-3: the records left "length" by their recording length and age, the "noCandidate" ones by age (numbers only).
 * Made-up times and lengths, no names or numbers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class R23MatchTest {
    private val day=86_400_000L;private val min=60_000L
    private val now=java.time.ZonedDateTime.of(2026,11,20,9,0,0,0,CallRecordStore.KST).toInstant().toEpochMilli()
    private fun r(id:String,start:Long,lenMs:Long)=FirstPass.RecordForMatch(id,start,null,null,lenMs)
    private fun e(id:Long,start:Long,lenMs:Long)=FirstPass.LogEntry(id,null,null,start,lenMs,CallLog.Calls.INCOMING_TYPE)

    @Test fun lengthAndNoCandidateAreBinnedByRecordingLengthAndAge() {
        val records=listOf(
            r("short-today",now-2*60*min,30_000L),        // a 30 s recording against a 5-minute call: length, lt60, le1
            r("mid-week",now-3*day,90_000L),               // 90 s against 6 minutes: length, lt180, le7
            r("long-old",now-10*day,200_000L),             // 200 s against 10 minutes: length, ge180, gt7
            r("lost-old",now-9*day,60_000L),               // no entry near: noCandidate, gt7
            r("lost-new",now-30*min,60_000L),              // noCandidate, le1
            r("paired",now-5*day,120_000L))                // a fitting entry: paired, in no bin
        val log=listOf(e(1,now-2*60*min,5*min),e(2,now-3*day,6*min),e(3,now-10*day,10*min),e(4,now-5*day,121_000L))
        var stats:FirstPass.MatchStats?=null
        val out=FirstPass.match(records,log,now) { stats=it }
        assertEquals(setOf("paired"),out.keys)
        val s=stats!!
        assertEquals(3,s.length);assertEquals(2,s.noCandidate)
        val last=s.reasons()
        val len=last.getJSONObject("lengthBy")
        assertEquals("""{"0":0,"lt60":1,"lt180":1,"ge180":1}""",norm(len.getJSONObject("recLenSec")))
        assertEquals("""{"le1":1,"le7":1,"gt7":1}""",norm(len.getJSONObject("ageDays")))
        assertEquals("""{"le1":1,"le7":0,"gt7":1}""",norm(last.getJSONObject("noCandidateBy").getJSONObject("ageDays")))
        // The heartbeat keeps the shape: every key passes PhoneStatus.counts (letters and digits only).
        val hb=PhoneStatus.counts(JSONObject().put("last",last)).getJSONObject("last")
        assertEquals(1,hb.getJSONObject("lengthBy").getJSONObject("recLenSec").getInt("ge180"))
        assertEquals(0,hb.getJSONObject("lengthBy").getJSONObject("recLenSec").getInt("0"))
        assertEquals(1,hb.getJSONObject("noCandidateBy").getJSONObject("ageDays").getInt("gt7"))
        // The stored JSON carries it under last.
        val merged=JSONObject(s.mergeInto(null,now)).getJSONObject("last")
        assertTrue(merged.has("lengthBy") && merged.has("noCandidateBy"))
    }
    /** v5.4: a record left "length" by who the in-window entries are (the file name's person exactly once, several times,
     * someone else, no one named), the exact ones by the length gap and whether another open recording shares the entry;
     * a "noCandidate" one by whether its person has a call that day more than 30 minutes away. Made-up numbers. */
    @Test fun lengthAndNoCandidateAreSplitByTheFileNamesPerson() {
        fun n(k:Int)="0102000000$k"
        fun rk(id:String,start:Long,lenMs:Long,key:String?)=FirstPass.RecordForMatch(id,start,key,key,lenMs)
        fun ek(id:Long,start:Long,lenMs:Long,key:String)=FirstPass.LogEntry(id,key,null,start,lenMs,CallLog.Calls.INCOMING_TYPE)
        val t=(1..9).map { now-it*day } // one day each, 09:00 KST
        val records=listOf(
            rk("exact-sole",t[0],30_000L,n(1)),            // its person's 5-minute call: gap 270 s
            rk("exact-shared",t[1],30_000L,n(2)),          // its person's 20-minute call, another recording in that window
            rk("unnamed",t[1]+30_000L,10_000L,null),
            rk("other",t[2],30_000L,n(3)),                 // only someone else's call in the window
            rk("several",t[3],30_000L,n(4)),               // its person twice in the window
            rk("exact-mid",t[4],30_000L,n(5)),             // gap 570 s
            rk("far",t[5],60_000L,n(6)),                   // its person called two hours later that day
            rk("none",t[6],60_000L,n(7)),                  // nothing of its person
            rk("lost",t[7],60_000L,null))                  // no one named, nothing near
        val log=listOf(ek(1,t[0],5*min,n(1)),ek(2,t[1],20*min,n(2)),ek(3,t[2],10*min,n(9)),ek(4,t[3]-min,10*min,n(4)),ek(5,t[3]+30_000L,10*min,n(4)),
            ek(6,t[4],10*min,n(5)),ek(7,t[5]+2*60*min,3*min,n(6)))
        var stats:FirstPass.MatchStats?=null
        assertTrue(FirstPass.match(records,log,now) { stats=it }.isEmpty())
        val last=stats!!.reasons()
        val len=last.getJSONObject("lengthBy")
        assertEquals("""{"exact":3,"exactSeveral":1,"other":1,"unnamed":1}""",norm(len.getJSONObject("party")))
        assertEquals("""{"le300":1,"le900":1,"gt900":1}""",norm(len.getJSONObject("exactGapSec")))
        assertEquals("""{"yes":2,"no":1}""",norm(len.getJSONObject("exactSole")))
        assertEquals("""{"farSameDay":1,"noneSameDay":1,"unnamed":1}""",norm(last.getJSONObject("noCandidateBy").getJSONObject("party")))
        // Counts only through the heartbeat's filter; nothing of a number in the stored JSON.
        val hb=PhoneStatus.counts(JSONObject().put("last",last)).getJSONObject("last")
        assertEquals(3,hb.getJSONObject("lengthBy").getJSONObject("party").getInt("exact"))
        assertEquals(1,hb.getJSONObject("noCandidateBy").getJSONObject("party").getInt("farSameDay"))
        assertFalse(stats!!.mergeInto(null,now).contains("0102"))
        assertEquals("gt900",FirstPass.exactGapBin(900_001));assertEquals("le900",FirstPass.exactGapBin(900_000));assertEquals("le300",FirstPass.exactGapBin(300_000))
    }
    @Test fun noRecordsGiveZeroBins() {
        var stats:FirstPass.MatchStats?=null
        FirstPass.match(emptyList(),emptyList(),now) { stats=it }
        val last=stats!!.reasons()
        assertEquals("""{"0":0,"lt60":0,"lt180":0,"ge180":0}""",norm(last.getJSONObject("lengthBy").getJSONObject("recLenSec")))
        assertEquals("""{"le1":0,"le7":0,"gt7":0}""",norm(last.getJSONObject("noCandidateBy").getJSONObject("ageDays")))
    }
    @Test fun theBinEdges() {
        assertEquals("0",FirstPass.recLenBin(0));assertEquals("lt60",FirstPass.recLenBin(59_999));assertEquals("lt180",FirstPass.recLenBin(60_000))
        assertEquals("lt180",FirstPass.recLenBin(179_999));assertEquals("ge180",FirstPass.recLenBin(180_000))
        assertEquals("le1",FirstPass.ageBin(day));assertEquals("le7",FirstPass.ageBin(day+1));assertEquals("le7",FirstPass.ageBin(7*day));assertEquals("gt7",FirstPass.ageBin(7*day+1))
    }
    /** The keys in a fixed order, for a plain string comparison. */
    private fun norm(o:JSONObject)=o.keys().asSequence().toList().joinToString(",","{","}") { "\"$it\":${o.getInt(it)}" }
}
