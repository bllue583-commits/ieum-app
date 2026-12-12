package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.co.callsummary.core.android.AndroidSqlPort
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.LocalDate

/** v5.4 C1 (design v5.4 10): a codec error sends the recording back to the queue until its last attempt (a software decoder
 * from the second), its saved pieces are kept, the recordings such an error had failed for good are revived once, the
 * failures are counted without text, and the call list tells "text failed" apart from "no recording". Generated data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class V54CodecTest:ProtectedTextHostTestBase() {
    /** Named like the platform's: the runner's failure code is the exception's simple name. */
    class CodecException:RuntimeException()
    private lateinit var context:Context
    private val base=LocalDate.of(2026,12,10).atTime(14,0).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
    private var clock=base
    private var seq=0
    private val seqOf=HashMap<String,Int>()
    @Before fun setup() {
        context=RuntimeEnvironment.getApplication()
        CallTranscriptionStore(context,{ clock }).close()
        port().use { p -> p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT OR IGNORE INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER);null } }
    }
    private fun port()=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql"))
    private fun rec(id:String,startedMs:Long,bytes:Long=600_000) {
        val sha="%064x".format(++seq);val cipher="%064x".format(1000+seq);seqOf[id]=seq
        port().use { p -> p.transaction {
            val o=GeneralLocalStore.OWNER
            p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,modified_at_ms,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision,original_started_at_ms) VALUES(?,?,'g1',?,?,'audio/mp4',?,?,?,?,1,1,1,?)",
                id,o,"doc_$id","$id.m4a",bytes,startedMs,startedMs,startedMs,startedMs)
            p.execute("INSERT INTO content_blobs VALUES(?,?)",sha,bytes)
            p.execute("INSERT INTO source_versions VALUES(?,1,?,?,?,?)",id,sha,bytes,startedMs,"obs_$id")
            p.execute("INSERT INTO local_files VALUES(?,'content://generated/tree',?,?,'sig',?,?)",id,"doc_$id","content://generated/document/$id",sha,null)
            p.execute("INSERT INTO local_visibility(recording_id) VALUES(?)",id)
            p.execute("INSERT INTO vault2_refs VALUES(?,1,?,?,?,?,?,?)",id,o,sha,bytes,GeneralLocalStore.ALIAS,cipher,bytes+28);null } }
    }
    private fun key(id:String)=CallTranscriptionStore.Key(id,1,"%064x".format(seqOf[id]!!))
    private fun state(s:CallTranscriptionStore,id:String)=s.rows().single { it.first.recordingId==id }.let { it.second to it.third }
    private val model=object:PipelineSttModel { override val modelSha256="a".repeat(64);override val runtimeSha256="b".repeat(64);override val modelName="m";override fun verifiedModelFile()=File("m") }
    private val sunk=mutableListOf<String>()
    private val sink=object:CallTranscriptSink { override fun onTranscript(transcript:CallTranscript){ sunk+=transcript.recordingId } }

    /** Two pieces; the second throws a codec error while [failing]. Records the decoder choice of each decode. */
    private inner class Source:PipelineAudioSource {
        var failing=true;val software=ArrayList<Boolean>()
        override fun decode(input:PipelineAudioInput,mime:String,sink:PipelineChunkSink)=decode(input,mime,false,sink)
        override fun decode(input:PipelineAudioInput,mime:String,software:Boolean,sink:PipelineChunkSink):PipelineAudioInfo {
            this.software+=software
            sink.chunk(0,0,FloatArray(16_000) { 0.1f })
            if(failing) throw CodecException()
            sink.chunk(1,120_000,FloatArray(16_000) { 0.1f })
            return PipelineAudioInfo(240_000,false,2)
        }
    }

    @Test fun aCodecErrorIsTriedAgainOnLaterRunsInSoftware() {
        rec("long",base-3_600_000)
        val src=Source();var pieces=0
        val t=CallTranscriber { _,_,_ -> pieces++;listOf(CallTranscript.Segment(0,900,"네 견적 보냈어요")) }
        CallTranscriptionStore(context,{ clock },{}).use { s ->
            fun runner()=CallTranscriptionRunner(s,model,src,t,read={ PipelineBytesInput(ByteArray(10)) },skipReason={null},sink={sink},now={clock})
            // Tries 1 and 2: back to the queue, the run ends there (the next hourly run takes it).
            for(n in 1..2) {
                assertEquals(CallTranscriptionRunner.CODEC_RETRY,runner().run().state)
                assertEquals("QUEUED" to ("CodecException" to n),state(s,"long"))
            }
            // Review 12/11 (b): the hardware try's piece went with it; the software try made it again and keeps it.
            assertEquals(2,pieces);assertEquals(1,s.partCount(key("long")))
            assertEquals("a software decoder from the second try",listOf(false,true),src.software)
            // Try 3, the last: failed for good, as before v5.4.
            runner().run()
            assertEquals("FAILED","${state(s,"long").first}")
            assertEquals(1,port().use { p -> (p.query("SELECT permanent FROM call_transcription_jobs WHERE recording_id='long'").single()["permanent"] as Number).toInt() })
            assertEquals("try 3 went on with the software try's piece",2,pieces)
            // Revived once (a later fix of the decoder): from the start in software, its saved piece cleared.
            clock+=86_400_000L;var cleared=0
            assertEquals(listOf("long"),s.reviveCodecFailures(clock-CodecFails.REVIVE_MS) { cleared=it })
            assertEquals(1,cleared);assertEquals(0,s.partCount(key("long")))
            assertEquals("the same row is not revived twice by the store's own rule",emptyList<String>(),s.reviveCodecFailures(clock-CodecFails.REVIVE_MS))
            src.failing=false
            assertEquals("IDLE",runner().run().state.let { if(it=="MORE") runner().run().state else it })
            assertEquals("DONE",state(s,"long").first);assertEquals(listOf("long"),sunk)
            assertEquals("both pieces made again",4,pieces);assertEquals(listOf(false,true,true,true),src.software)
            assertEquals(1,s.finishedOf(listOf("long","other")))
        }
    }

    /** Like [Source], but only the recordings read as [bad] bytes fail; [onSecond] runs as the second piece arrives. */
    private inner class PerRecording(val bad:Int=1):PipelineAudioSource {
        val software=ArrayList<Boolean>();var onSecond:()->Unit={}
        override fun decode(input:PipelineAudioInput,mime:String,sink:PipelineChunkSink)=decode(input,mime,false,sink)
        override fun decode(input:PipelineAudioInput,mime:String,software:Boolean,sink:PipelineChunkSink):PipelineAudioInfo {
            this.software+=software
            sink.chunk(0,0,FloatArray(16_000) { 0.1f })
            if(input.size==bad.toLong()) throw CodecException()
            onSecond()
            sink.chunk(1,120_000,FloatArray(16_000) { 0.1f })
            return PipelineAudioInfo(240_000,false,2)
        }
    }

    /** Review 12/11: the row a codec error sent back is passed over in that run; the other recordings still go through. */
    @Test fun aCodecErrorDoesNotHoldUpTheRestOfTheQueue() {
        rec("bad",base-3_600_000);rec("good",base-7_200_000);rec("good2",base-10_800_000)
        val src=PerRecording()
        val t=CallTranscriber { _,_,_ -> listOf(CallTranscript.Segment(0,900,"네 견적 보냈어요")) }
        CallTranscriptionStore(context,{ clock },{}).use { s ->
            val pass=CallTranscriptionRunner(s,model,src,t,read={ c -> PipelineBytesInput(ByteArray(if(c.key.recordingId=="bad") 1 else 10)) },
                skipReason={null},sink={sink},now={clock}).run()
            assertEquals("only the sent-back row was left: the run ends as such",CallTranscriptionRunner.CODEC_RETRY,pass.state)
            assertEquals(setOf("good","good2"),sunk.toSet())
            assertEquals("QUEUED" to ("CodecException" to 1),state(s,"bad"))
            assertEquals("the bad one was tried once in the run",3,src.software.size)
        }
    }

    /** Review 12/11: the mark that sends the next try to a software decoder outlives the next runs' offer pass and a stop. */
    @Test fun theSoftwareDecoderMarkStaysWhileTheRowWaits() {
        rec("bad",base-3_600_000)
        val src=PerRecording()
        val t=CallTranscriber { _,_,_ -> listOf(CallTranscript.Segment(0,900,"네 견적 보냈어요")) }
        var stop=false
        CallTranscriptionStore(context,{ clock },{}).use { s ->
            fun runner(bytes:Int)=CallTranscriptionRunner(s,model,src,t,read={ PipelineBytesInput(ByteArray(bytes)) },skipReason={null},sink={sink},now={clock},stopped={ stop })
            runner(1).run()
            // Offer passes of later runs (and of the app's other work) keep the reason of a row that stays queued.
            repeat(2) { s.offerAll(s.candidates(),{null},{false}) }
            assertEquals("QUEUED" to ("CodecException" to 1),state(s,"bad"));assertEquals(setOf(key("bad")),s.codecQueued())
            // The next run decodes in software and is stopped part way: still marked.
            src.onSecond={ stop=true }
            assertEquals("STOPPED",runner(10).run().state)
            assertEquals(listOf(false,true),src.software)
            assertEquals("CodecException",state(s,"bad").second.first);assertEquals(setOf(key("bad")),s.codecQueued())
            // And the one after that again in software; it goes through and the mark is gone with the row.
            stop=false;src.onSecond={}
            runner(10).run()
            assertEquals(listOf(false,true,true),src.software);assertEquals("DONE",state(s,"bad").first)
            assertTrue(s.codecQueued().isEmpty())
            // A row without a codec error still gets its reason reset by the offer pass, as before.
            port().use { p -> p.execute("UPDATE call_transcription_jobs SET state='QUEUED',reason='STOPPED' WHERE recording_id='bad'") }
            s.offerAll(s.candidates(),{null},{false})
            assertEquals("",state(s,"bad").second.first)
        }
    }

    /** Three pieces; the third throws a codec error on a hardware decoder; [onSecond] runs as the second piece arrives. */
    private inner class ThreePieces:PipelineAudioSource {
        val software=ArrayList<Boolean>();var onSecond:()->Unit={}
        override fun decode(input:PipelineAudioInput,mime:String,sink:PipelineChunkSink)=decode(input,mime,false,sink)
        override fun decode(input:PipelineAudioInput,mime:String,software:Boolean,sink:PipelineChunkSink):PipelineAudioInfo {
            this.software+=software
            sink.chunk(0,0,FloatArray(16_000) { 0.1f })
            onSecond()
            sink.chunk(1,120_000,FloatArray(16_000) { 0.1f })
            if(!software) throw CodecException()
            sink.chunk(2,240_000,FloatArray(16_000) { 0.1f })
            return PipelineAudioInfo(360_000,false,3)
        }
    }

    /** Review 12/11 (b): a codec error on a hardware decoder clears the row's pieces (the software try starts over); pieces the
     * software decoder made are taken up again by the next software try. The heartbeat counts the clearing. */
    @Test fun aHardwareCodecErrorClearsThePiecesAndSoftwarePiecesCarryOn() {
        rec("bad",base-3_600_000)
        val src=ThreePieces();var pieces=0;var cleared=0;var stop=false
        val t=CallTranscriber { _,_,_ -> pieces++;listOf(CallTranscript.Segment(0,900,"네 견적 보냈어요")) }
        val ev=object:CallTranscriptionRunner.Events { override fun codecPartsCleared() { cleared++ } }
        CallTranscriptionStore(context,{ clock },{}).use { s ->
            fun runner()=CallTranscriptionRunner(s,model,src,t,read={ PipelineBytesInput(ByteArray(10)) },skipReason={null},sink={sink},now={clock},stopped={ stop },events=ev)
            // Hardware: two pieces saved, then the codec error: back to the queue with none.
            assertEquals(CallTranscriptionRunner.CODEC_RETRY,runner().run().state)
            assertEquals(2,pieces);assertEquals(0,s.partCount(key("bad")));assertEquals(1,cleared)
            // Software, stopped as the second piece arrives: the first is kept, and the mark too.
            src.onSecond={ stop=true }
            assertEquals("STOPPED",runner().run().state)
            assertEquals(3,pieces);assertEquals(1,s.partCount(key("bad")));assertEquals(1,cleared)
            // The next software try goes on from it: only pieces 2 and 3 are new.
            stop=false;src.onSecond={}
            runner().run()
            assertEquals("DONE",state(s,"bad").first);assertEquals(5,pieces)
            assertEquals(listOf(false,true,true),src.software);assertEquals(1,cleared)
        }
        // Numbers only in the heartbeat.
        val st=CodecFails.cleared(CodecFails.cleared(JSONObject(),1),2)
        assertEquals(3,CodecFails.heartbeat(st) { 0 }!!.getInt("partsCleared"))
        assertEquals("0 adds no key",JSONObject().toString(),CodecFails.cleared(JSONObject(),0).toString())
    }

    /** Review 12/12: a row on the software decoder whose process died (an update, the app swiped away) keeps its mark when
     * it is recovered; another interrupted row is marked INTERRUPTED as before. Both wait for the charger. */
    @Test fun anInterruptedSoftwareRowKeepsItsMark() {
        rec("soft",base-3_600_000);rec("plain",base-7_200_000)
        CallTranscriptionStore(context,{ clock },{}).use { s -> s.offerAll(s.candidates(),{null},{false}) }
        port().use { p -> p.execute("UPDATE call_transcription_jobs SET reason='CodecException',attempts=1 WHERE recording_id='soft'") }
        CallTranscriptionStore(context,{ clock },{}).use { s ->
            assertTrue(s.claim(key("soft")));assertTrue(s.claim(key("plain")))
            clock+=CallTranscriptionStore.STALE_RUNNING_MS+60_000L // past the stale limit (a row exactly at it is not yet stale)
            s.recoverRunning(CallTranscriptionRunner.MAX_ATTEMPTS)
            assertEquals("QUEUED" to ("CodecException" to 2),state(s,"soft"));assertEquals(setOf(key("soft")),s.codecQueued())
            assertEquals("QUEUED" to ("INTERRUPTED" to 1),state(s,"plain"))
            assertTrue(s.chargingOnly(key("soft")));assertTrue(s.chargingOnly(key("plain")))
        }
    }

    @Test fun onlyRecentPermanentCodecFailuresAreRevived() {
        rec("old",base-20*86_400_000L);rec("recent",base-86_400_000L);rec("stalled",base-86_400_000L)
        CallTranscriptionStore(context,{ clock },{}).use { s -> s.offerAll(s.candidates(),{null},{false}) }
        port().use { p ->
            p.execute("UPDATE call_transcription_jobs SET state='FAILED',permanent=1,reason='CodecException',attempts=3,updated_ms=? WHERE recording_id='old'",base-20*86_400_000L)
            p.execute("UPDATE call_transcription_jobs SET state='FAILED',permanent=1,reason='CodecException',attempts=3,updated_ms=? WHERE recording_id='recent'",base-86_400_000L)
            p.execute("UPDATE call_transcription_jobs SET state='FAILED',permanent=1,reason='ANDROID_STT_PCM_SIZE',attempts=1,updated_ms=? WHERE recording_id='stalled'",base-86_400_000L)
        }
        CallTranscriptionStore(context,{ clock },{}).use { s ->
            assertEquals(listOf(base-20*86_400_000L,base-86_400_000L,base-86_400_000L).sorted(),s.failedCallTimes(0).sorted())
            assertEquals(listOf("recent"),s.reviveCodecFailures(clock-CodecFails.REVIVE_MS))
            assertEquals("QUEUED" to ("CodecException" to 0),state(s,"recent"))
            assertEquals("FAILED",state(s,"old").first);assertEquals("FAILED",state(s,"stalled").first)
            assertEquals(setOf(key("recent")),s.codecQueued())
        }
        // The settings mark makes it once; the heartbeat says how many and how many went through. Numbers only.
        val st=CodecFails.noteRevival(JSONObject(),listOf("recent"),clock)
        val h=CodecFails.heartbeat(st) { 1 }!!
        assertEquals(1,h.getInt("revived"));assertEquals(1,h.getInt("revivedDone"));assertFalse(h.toString().contains("recent"))
    }

    @Test fun failuresAreCountedWithoutText() {
        val s=JSONObject()
        CodecFails.add(s,CodecFails.Fail("dqOut",2,7,200_000,3,1100,false,true,false),inCall=true,plugged=true)
        CodecFails.add(s,CodecFails.Fail("weird",1,-1,500,0,-1,true,false,true),inCall=null,plugged=false)
        val h=CodecFails.heartbeat(s) { 0 }!!
        assertEquals(2,h.getInt("n"));assertEquals(1,h.getJSONObject("stage").getInt("dqOut"));assertEquals(1,h.getJSONObject("stage").getInt("other"))
        assertEquals(1,h.getJSONObject("pass").getInt("p2"));assertEquals(1,h.getJSONArray("pos").getInt(7));assertEquals(1,h.getJSONArray("pos").getInt(10))
        assertEquals(1,h.getJSONObject("gap").getInt("lt5m"));assertEquals(1,h.getJSONObject("chunks").getInt("c2to4"))
        assertEquals(1,h.getJSONObject("code").getInt("e1100"));assertEquals(1,h.getJSONObject("code").getInt("m1"))
        assertEquals(1,h.getInt("inCall"));assertEquals(1,h.getInt("plugged"));assertEquals(1,h.getInt("transient"));assertEquals(1,h.getInt("software"))
        assertFalse(h.has("revived"))
        assertNull(CodecFails.heartbeat(JSONObject()) { 0 })
        val safe=kr.callbrief.pipeline.bench.Bench.safe(h)
        assertEquals(h.toString(),safe.toString())
    }

    @Test fun theCallListTellsTextFailedFromNoRecording() {
        val at=LocalDate.of(2026,12,9).atTime(14,43).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
        val calls=listOf(CallLogReport.DeviceCall(1,"010-1234-5678","홍길동",at,414,1),CallLogReport.DeviceCall(2,"010-1234-5678","홍길동",at+3_600_000,89,1))
        val t=CallLogReport.render(base,"5.4",calls,emptyList(),emptySet(),full=false,lastFullMs=0,failedAt=listOf(at+1_000),skips24h=mapOf("NO_SPEECH" to 2)).text
        assertTrue(t,t.contains("| 홍길동 | 010-1234-5678 | X | ${CallLogReport.TEXT_FAILED} | 없음 |"))
        assertTrue(t,t.contains("| 홍길동 | 010-1234-5678 | X | X | 없음 |"))
        assertTrue(t,t.contains("최근 24시간 건너뛴 녹음: NO_SPEECH 2"))
    }
}
