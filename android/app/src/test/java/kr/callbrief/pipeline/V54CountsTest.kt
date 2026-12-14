package kr.callbrief.pipeline

import kr.callbrief.AndroidWhisperEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/** v5.4 (design v5.4 4, 9-2 가): the new native fields are counted and change no letter and no time of the transcript. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class V54CountsTest {
    /** Native output as bytes: strings as UTF-8, byte arrays as they are (a token may hold half of a Korean letter). */
    private fun raw(vararg parts:Any):ByteArray = ByteArrayOutputStream().apply { for(p in parts) write(if(p is ByteArray) p else p.toString().toByteArray(Charsets.UTF_8)) }.toByteArray()
    private val AN="안".toByteArray(Charsets.UTF_8) // EC 95 88
    private val HEAD=byteArrayOf(AN[0],AN[1]);private val TAIL=byteArrayOf(AN[2])

    /** The same piece in v3.3's output (no nsp, four-element tokens) and in v5.4's ([nsp] and [extra] fill the new fields;
     * "" leaves them out). [bytes]: whether tokens carry their byte length. */
    private fun piece(nsp:List<String>?,bytes:Boolean,runs:String?):ByteArray {
        fun n(i:Int)=nsp?.let { ",\"nsp\":${it[i]}" } ?: ""
        fun t(text:Any,p:Double,len:Int)=listOf("[\"",text,"\",$p,0,0"+(if(bytes) ",$len" else "")+"]")
        fun b(s:String)=s.toByteArray(Charsets.UTF_8).size
        val parts=ArrayList<Any>()
        parts+="{\"transcription\":["
        parts+="{\"offsets\":{\"from\":0,\"to\":2400},\"text\":\" 철근 삼십 톤 넣어 주세요.\""+n(0)+",\"tokens\":["
        val toks1=listOf(" 철" to 0.9,"근" to 0.95," 삼" to 0.3,"십" to 0.8," 톤" to 0.9," 넣어" to 0.9," 주세요" to 0.9,"." to 0.99)
        toks1.forEachIndexed { i,(x,p) -> if(i>0) parts+=",";parts.addAll(t(x,p,b(x))) }
        parts+="]},"
        parts+="{\"offsets\":{\"from\":2400,\"to\":5000},\"text\":\" 30만원 입금했어요.\""+n(1)+",\"tokens\":["
        listOf(" 30" to 0.4,"만" to 0.9,"원" to 0.9," 입금" to 0.9,"했어요" to 0.9,"." to 0.99).forEachIndexed { i,(x,p) -> if(i>0) parts+=",";parts.addAll(t(x,p,b(x))) }
        parts+="]},"
        parts+="{\"offsets\":{\"from\":5000,\"to\":7000},\"text\":\" 시청해 주셔서 감사합니다.\""+n(2)+",\"tokens\":[]},"
        parts+="{\"offsets\":{\"from\":7000,\"to\":6000},\"text\":\" 네.\""+n(3)+",\"tokens\":[[\" 네\",0.9,0,0"+(if(bytes) ",4" else "")+"]]},"
        // " 안녕": the first token ends inside 안 (two of its three bytes), the second starts with the third.
        parts+="{\"offsets\":{\"from\":7000,\"to\":9000},\"text\":\" 안녕\""+n(4)+",\"tokens\":["
        parts.addAll(t(raw(" ",HEAD),0.9,3));parts+=",";parts.addAll(t(raw(TAIL,"녕"),0.9,4))
        parts+="]}"
        parts+="],\"timings\":{\"encodeMs\":812.3,\"decodeMs\":90.0,\"fallbackP\":0,\"fallbackH\":0"+(runs?.let { ",\"encodeRuns\":$it" } ?: "")+"}}"
        return raw(*parts.toTypedArray())
    }
    private val OLD by lazy { piece(null,false,null) }
    private val NEW by lazy { piece(listOf("0.0100","0.0100","0.8000","0.8000","0.0200"),true,"2") }
    /** Fields the native side never writes, as a reader may still meet them: not numbers, nan, a wrong 5th element. */
    private val BROKEN by lazy { String(NEW,Charsets.UTF_8).replace("\"nsp\":0.0100","\"nsp\":nan").replace("\"nsp\":0.8000","\"nsp\":\"x\"")
        .replace(",3]",",\"z\"]").replace("\"encodeRuns\":2","\"encodeRuns\":\"q\"").toByteArray(Charsets.UTF_8) }

    /** What the transcript keeps of a piece: its text, the lines after the clean-up and their times. */
    private fun kept(raw:ByteArray):List<String> {
        val out=AndroidWhisperEngine.decodeOutput(raw)
        val segs=WhisperCallTranscriber.segmentsOf(out)
        val cleaned=TranscriptClean.clean(segs)
        val text=cleaned.segments.map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        return listOf(out.text,out.segments.toString(),"${out.dropped}/${out.repaired}",segs.toString(),text,NumberGuard.Times.of(cleaned.segments,text)?.toJson().toString())
    }

    @Test fun theNewFieldsChangeNoLetterAndNoTime() {
        val old=kept(OLD)
        assertEquals(old,kept(NEW))
        assertEquals(old,kept(BROKEN))
        // The pieces are what they always were: the half letters read as U+FFFD in the tokens only, the segment text whole.
        assertTrue(old[0].contains("안녕"));assertTrue(old[4].contains("30만원"))
        assertFalse(old[1].contains("nsp"))
    }

    @Test fun thePieceIsCounted() {
        val c=AndroidWhisperEngine.decodeOutput(NEW).counts!!
        assertEquals(3,c.getInt("win"));assertEquals(1,c.getInt("noSpeechWin")) // 0.01 (two lines), 0.8 (two), 0.02
        assertEquals(17,c.getInt("tokens"));assertEquals(2,c.getInt("broken"))
        assertEquals(listOf(0,1,1,0),(0 until 4).map { c.getJSONArray("kinds").getInt(it) }) // 30만 a 자릿수 word, 삼십 Sino
        assertEquals(2,c.getInt("numLines"));assertEquals(1,c.getInt("linesNow"));assertEquals(2,c.getInt("wouldLines"))
        assertEquals(0,c.getInt("unmapped"))
        assertEquals(1,c.getJSONArray("numP").getInt(3));assertEquals(1,c.getJSONArray("numP").getInt(4))
        // The old output: no windows, and the half-letter tokens without their length (they hold no number here).
        val o=AndroidWhisperEngine.decodeOutput(OLD).counts!!
        assertEquals(0,o.getInt("win"));assertEquals(2,o.getInt("wouldLines"));assertEquals(0,o.getInt("unmapped"))
        // Broken fields: counted where they can be, never an error.
        val b=AndroidWhisperEngine.decodeOutput(BROKEN)
        assertNotNull(b.counts);assertFalse(b.timings!!.has("encodeRuns"))
        assertEquals(2.0,AndroidWhisperEngine.decodeOutput(NEW).timings!!.getDouble("encodeRuns"),0.0)
    }

    @Test fun encoderRunsAreSummedWithWhatTheyAreComparedTo() {
        val out=AndroidWhisperEngine.decodeOutput(NEW)
        val st=SttPieceStats.of(out,WhisperCallTranscriber.segmentsOf(out),45_000)
        val d=SttPieceStats.add(SttPieceStats.add(null,st),st)
        assertEquals(4L,d.getLong("encodeRuns"));assertEquals(4L,d.getLong("encExpect"));assertEquals(90.0,d.getDouble("audioS"),0.0)
        assertEquals(6L,d.getJSONObject("counts").getLong("win"))
        val cleaned=SttPieceStats.cleaned(d,TranscriptClean.clean(WhisperCallTranscriber.segmentsOf(out)))
        val h=PhoneStatus.decodeOut(cleaned)
        assertFalse(h.has("counts"))
        assertEquals(1L,h.getJSONObject("clean").getLong("phrase"));assertEquals(6L,h.getJSONObject("clean").getLong("win"))
        assertEquals(2L,h.getJSONObject("numbers").getLong("unit"));assertEquals(11.76,h.getJSONObject("numbers").getDouble("brokenPct"),0.0) // 4 of 34
        assertEquals(4L,h.getJSONObject("flagsWould").getLong("lines"));assertEquals(10,h.getJSONArray("numP").length())
        // Without the new fields (an old runtime) nothing is expected of the encoder.
        val old=AndroidWhisperEngine.decodeOutput(OLD)
        val d0=SttPieceStats.add(null,SttPieceStats.of(old,WhisperCallTranscriber.segmentsOf(old),45_000))
        assertFalse(d0.has("encodeRuns"));assertFalse(d0.has("encExpect"))
    }

    @Test fun numbersAreFoundAsTheGuardReadsThem() {
        fun k(t:String)=NumberGuard.numberSpans(t).map { it.kind+":"+t.substring(it.from,it.to) }
        assertEquals(listOf("arabic:13","hanja:이","unit:30만","hanja:삼십","native:세","unit:3천5백","arabic:2.5","hanja:오백만","native:열두"),
            k("철근 D13 이 톤 30만원 삼십 개 세 개 3천5백 2.5미터 이번 주 일정 오백만 원 열두 명"))
        assertEquals(emptyList<String>(),k("사장님 공장 일단 만나서 이번에"))
        // The reading itself did not move (the rule was only shared out): same normalised text as before.
        assertEquals("30 개 2 톤 300000원 3개",NumberGuard.normalize("삼십 개 이 톤 30만원 세 개"))
    }

    @Test fun theCleanUpIsCountedByKind() {
        fun seg(vararg t:String)=t.mapIndexed { i,x -> CallTranscript.Segment(i*1000L,i*1000L+900,x) }
        val r=TranscriptClean.clean(seg("시청해 주셔서 감사합니다.","네.","네.","네.","좋아요. 좋아요. 좋아요."))
        assertEquals(listOf(1,2,2,5),listOf(r.phrase,r.repeat,r.inside,r.removed))
    }

    @Test fun silenceStatsAreCountedOncePerRecording() {
        val s=JSONObject()
        VadStats.accumulate(s,VadStats.Counts(1,5,2,600,1000,true))
        VadStats.accumulate(s,VadStats.Counts(3,0,0,1000,1000,false))
        VadStats.accumulate(s,VadStats.Counts(0,0,0,0,0,false)) // nothing decoded: not counted
        val v=VadStats.heartbeat(s)!!
        assertEquals(2,v.getInt("n"));assertEquals(1,v.getJSONObject("by").getInt("noise"));assertEquals(1,v.getJSONObject("by").getInt("floor"))
        assertEquals(1,v.getInt("skipped"));assertEquals(1,v.getJSONArray("kept").getInt(6))
        assertNull(VadStats.heartbeat(JSONObject()))
    }

    @Test fun theFirstUploadIsKeptForCallsSentAgain() {
        val h=3_600_000L;val now=1_796_000_000_000L
        val s=JSONObject()
        FirstUpload.note(s,mapOf("a" to now-30*h),now-24*h)
        FirstUpload.note(s,mapOf("a" to now-24*h),now) // a third upload keeps the first time
        assertEquals(mapOf("a" to now-30*h),FirstUpload.firsts(s))
        assertEquals(3,JSONObject(s.getString(FirstUpload.KEY)).getJSONArray("a").getInt(1))
        // Old entries go; at most MAX stay, the newest.
        FirstUpload.note(s,(0 until 310).associate { "r$it" to now-it*1000L }+("old" to now-15*24*h),now)
        val f=FirstUpload.firsts(s)
        assertEquals(FirstUpload.MAX,f.size);assertFalse("old" in f);assertTrue("r0" in f);assertFalse("r309" in f)
        // Latency: the text was stored at 0, first upload at +5 min, sent again at +6 h; applied.
        val t0=now-10*h
        val rows=listOf("a" to Telemetry.Stage(t0-60_000,60_000,null,null,t0,t0+6*h,t0+7*h,true),
            "b" to Telemetry.Stage(t0-60_000,60_000,null,null,t0,t0+10*60_000,t0+20*60_000,true),
            "c" to Telemetry.Stage(now-30*h,60_000,null,null,now-30*h,now-25*h,null,false))
        val l=FirstUpload.latency(rows,mapOf("a" to t0+5*60_000,"c" to now-29*h),now)
        assertEquals(10L,l.getJSONObject("firstUpload").getLong("p90Min"));assertEquals(2,l.getJSONObject("firstUpload").getInt("n"))
        assertEquals(2,l.getInt("resent"));assertEquals(3,l.getInt("uploads"));assertEquals(1,l.getInt("stuck24h"))
        // The old reading of the same calls (last upload) is what textToUpload shows: 360 minutes.
        assertEquals(360L,Telemetry.segments(rows.map { it.second }).getJSONObject("textToUpload").getLong("p90Min"))
    }
}
