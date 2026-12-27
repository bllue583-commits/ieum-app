package kr.callbrief.pipeline

import android.content.Context
import android.provider.CallLog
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
import java.time.Instant
import java.time.format.DateTimeFormatter

/** v5.0 r31-1 (DESIGN_V8 11-3, 11-4, 11-6): a call recording without its call-log entry is held against the excluded entries
 * of this read of the call log by time alone (the file name's person may differ from the rule's name): only an excluded
 * call near it: forgotten; an excluded and another call near it, or a recording much longer than the excluded call: kept as
 * personal; nothing excluded near it (a missed excluded call included): sent as before. Every name and number is made up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class R31PrivacyTimeTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val min=60_000L
    private val now=Instant.parse("2026-12-04T15:00:00Z").toEpochMilli()
    @Before fun setup() { context=RuntimeEnvironment.getApplication() }

    private class FakeInbox:CallInboxStore {
        val files=LinkedHashMap<String,String>()
        override fun put(path:String,json:String){ files[path]=json }
        override fun list(dir:String)=files.keys.filter{it.startsWith("$dir/")}.map{it.removePrefix("$dir/") to "sha-$it"}
        override fun get(path:String)=files.getValue(path)
        override fun delete(path:String,sha:String){ files.remove(path) }
    }
    private fun port()=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql"))
    private fun fmt(ms:Long)=DateTimeFormatter.ofPattern("yyMMdd_HHmmss").withZone(CallRecordStore.KST).format(Instant.ofEpochMilli(ms))
    private fun file(who:String,at:Long)="통화 녹음 ${who}_${fmt(at)}.m4a"
    private fun seed(id:String,name:String,lengthMs:Long) {
        val fileMs=kr.callbrief.core.RecordingNames.startedAt(name)!!.toEpochMilli()
        port().use { p -> p.transaction {
            p.execute("CREATE TABLE IF NOT EXISTS local_files(recording_id TEXT PRIMARY KEY,root_uri TEXT NOT NULL,actual_document_id TEXT NOT NULL,actual_uri TEXT NOT NULL,source_signature TEXT NOT NULL,plaintext_sha256 TEXT NOT NULL,filename_time_candidate_ms INTEGER,UNIQUE(root_uri,actual_document_id))")
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT OR IGNORE INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,modified_at_ms,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision) VALUES(?,?,'g1',?,?,'audio/mp4',10,?,0,0,1,1,1)",
                id,GeneralLocalStore.OWNER,id,name,fileMs+lengthMs)
            p.execute("INSERT INTO local_files VALUES(?,'content://generated/tree',?,?,'sig','x',?)",id,"doc_$id","content://generated/document/$id",fileMs);null } }
        CallRecordStore(context){ now }.use { db ->
            db.insert(CallTranscript(id,1,"a".repeat(64),fileMs,lengthMs,CallTranscriptionRunner.counterpart(name),"주말에 밥 먹자",emptyList(),"m","b".repeat(64),true)) }
    }
    private fun rid(id:String)="$id|1|${"a".repeat(64)}"
    private fun entry(id:Long,number:String,name:String?,at:Long,len:Long,excluded:Boolean=false,type:Int=CallLog.Calls.INCOMING_TYPE)=
        FirstPass.LogEntry(id,number,name,at,len,type,excluded)
    private fun run(s:JSONObject,log:List<FirstPass.LogEntry>,inbox:FakeInbox=FakeInbox()):FakeInbox {
        CallRecordAnalysisRunner(context,ClaudeCallAnalyzer(),{ s },{ now },inbox,save={ e -> e(s) },callLog={ log },smsAllowed={ false },afterSend={}).runPending()
        return inbox
    }
    private fun settings()=JSONObject().put(PipelineSettingsKeys.CONSENT_GRANTED,true)
    private fun sentJobs(inbox:FakeInbox)=inbox.files.keys.count { it.startsWith(CallInbox.INBOX+"/") }
    private val family="01020009103";private val work="01020009102"
    /** v7.0.4: past the first 2 hours, where a call without its entry is not sent at all ([SendHold]). */
    private val at=now-3*3_600_000L

    @Test fun aRecordingOfAnotherNameNearAnExcludedCallIsForgottenNotSent() {
        // 12/4 22:41: the recorder's file name and the rule's name differ, so neither the pairing nor the name check holds it.
        seed("x",file("홍길동",at+5_000L),79_000)
        val s=settings();val inbox=run(s,listOf(entry(1,family,"우리집",at,79_000,excluded=true)))
        assertEquals(0,sentJobs(inbox))
        CallRecordStore(context){ now }.use { assertNull(it.record(rid("x"))) }
        assertEquals(1L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_TIME));assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_UPLOADED_UNLINKED))
        assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_NAME))
    }

    @Test fun aFileTimedAtTheCallsEndIsHeldByItsStart() {
        // The file's time is the end of a 3-minute call: the entry is 3 minutes 10 s before it, outside the usual window (H1).
        seed("x",file("홍길동",at),3*min)
        val log=listOf(entry(1,family,"우리집",at-3*min-10_000L,3*min,excluded=true))
        assertFalse(FirstPass.inWindow(at,log[0].startMs))
        val s=settings();val inbox=run(s,log)
        assertEquals(0,sentJobs(inbox))
        CallRecordStore(context){ now }.use { assertNull(it.record(rid("x"))) }
        assertEquals(1L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_TIME))
    }

    @Test fun anExcludedAndAWorkCallBothNearAreKeptPersonalAndNotSent() {
        seed("x",file("홍길동",at+5_000L),2*min)
        val log=listOf(entry(1,family,"우리집",at,2*min,excluded=true),entry(2,work,"김과장",at+40_000L,2*min))
        val s=settings();val inbox=run(s,log)
        assertEquals(0,sentJobs(inbox))
        CallRecordStore(context){ now }.use { db -> val r=db.record(rid("x"))!!
            assertEquals(CallRecordStore.ANALYZED,r.state);assertEquals(false,r.analysis?.business);assertTrue(r.transcript.isEmpty())
            assertNull("no card or person's number from an unsure call (L8)",r.counterpartKey)
            assertTrue("no personal streak learnt",db.personalNumbers().isEmpty()) }
        assertEquals(1L,s.optLong(CallRecordStore.PRIVACY_N_HELD_AMBIGUOUS));assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_TIME))
    }

    @Test fun aRecordingMuchLongerThanTheExcludedCallIsHeldNotForgotten() {
        // A one-minute excluded call near a ten-minute recording: probably not that call (L11).
        seed("x",file("홍길동",at+5_000L),10*min)
        val s=settings();val inbox=run(s,listOf(entry(1,family,"우리집",at,min,excluded=true)))
        assertEquals(0,sentJobs(inbox))
        CallRecordStore(context){ now }.use { assertEquals(false,it.record(rid("x"))!!.analysis?.business) }
        assertEquals(1L,s.optLong(CallRecordStore.PRIVACY_N_HELD_AMBIGUOUS))
    }

    @Test fun aMissedExcludedCallNearAnotherRecordingIsNoReasonToHoldIt() {
        seed("x",file("홍길동",at+5_000L),2*min)
        val s=settings();val inbox=run(s,listOf(entry(1,family,"우리집",at,0,excluded=true,type=CallLog.Calls.MISSED_TYPE)))
        assertEquals(1,sentJobs(inbox))
        assertEquals(1L,s.optLong(CallRecordStore.PRIVACY_N_UPLOADED_UNLINKED))
        assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_TIME));assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_HELD_AMBIGUOUS))
    }

    @Test fun workCallsAndExcludedCallsOutsideTheWindowGoUpAsBefore() {
        // Paired with a work entry by time and length; another without any entry near it, an excluded call 10 minutes off.
        seed("w",file("홍길동",at+5_000L),2*min)
        seed("n",file("이순신",at+30*min),2*min)
        val log=listOf(entry(1,work,"김과장",at,2*min),entry(2,family,"우리집",at+30*min-10*min,2*min,excluded=true))
        val s=settings();val inbox=run(s,log)
        assertEquals(2,sentJobs(inbox))
        CallRecordStore(context){ now }.use { assertEquals(work,it.record(rid("w"))!!.counterpartKey) }
        assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_TIME));assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_HELD_AMBIGUOUS))
    }

    @Test fun anExcludedEntryPairedThisPassIsNoCandidateForAnotherRecording() {
        // M4: the excluded call paired with its own recording (forgotten); a second recording near it is not held by it.
        seed("f",file("우리집",at+5_000L),2*min-2_000L)
        seed("x",file("홍길동",at+50_000L),30_000)
        val s=settings();val inbox=run(s,listOf(entry(1,family,"우리집",at,2*min,excluded=true)))
        assertEquals(1,sentJobs(inbox))
        CallRecordStore(context){ now }.use { db -> assertNull(db.record(rid("f")));assertNotNull(db.record(rid("x"))) }
        assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_TIME))
    }

    @Test fun aCallSentBeforeAndFoundByTimeLaterIsForgottenAndCountedByLink() {
        seed("x",file("홍길동",at+5_000L),79_000)
        val s=settings();val inbox=run(s,emptyList())
        assertEquals(1,sentJobs(inbox))
        run(s,listOf(entry(1,family,"우리집",at,79_000,excluded=true)))
        CallRecordStore(context){ now }.use { assertNull(it.record(rid("x"))) }
        assertEquals(1L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_LINK));assertEquals(0L,s.optLong(CallRecordStore.PRIVACY_N_KEPT_BY_TIME))
    }

    @Test fun theCheckBeforeSendingUsesThisPassesReadOfTheCallLog() {
        // M3: a record the call-log pass did not see (here: no pass ran) is checked once more just before it would go up.
        seed("x",file("홍길동",at+5_000L),79_000)
        val log=listOf(entry(1,family,"우리집",at,79_000,excluded=true))
        CallRecordStore(context){ now }.use { db ->
            assertEquals(CallRecordStore.Companion.ByTime.FORGET,db.verdictByTime(rid("x"),log,emptySet()))
            assertNull("paired this pass: not a candidate",db.verdictByTime(rid("x"),log,setOf(1L)))
            assertNull("no excluded entry: nothing to say",db.verdictByTime(rid("x"),listOf(entry(2,work,"김과장",at-2*3_600_000L,min)),emptySet()))
        }
    }

    @Test fun theRuleByTimeAlone() {
        fun ex(start:Long,len:Long,id:Long=1)=entry(id,family,null,start,len,excluded=true)
        val t=1_000_000_000L
        assertEquals(CallRecordStore.Companion.ByTime.FORGET,CallRecordStore.byTime(t,min,listOf(ex(t-30_000,min))))
        assertEquals("2 minutes before the file's time",CallRecordStore.Companion.ByTime.FORGET,CallRecordStore.byTime(t,min,listOf(ex(t-120_000,min))))
        assertNull("over a minute after it",CallRecordStore.byTime(t,0,listOf(ex(t+61_000,min))))
        assertEquals("by its start (time less length)",CallRecordStore.Companion.ByTime.FORGET,CallRecordStore.byTime(t,5*min,listOf(ex(t-5*min-100_000,5*min))))
        assertNull("no length: no reading by the end",CallRecordStore.byTime(t,0,listOf(ex(t-5*min-100_000,5*min))))
        assertEquals("any other call with a length near it",CallRecordStore.Companion.ByTime.HOLD,
            CallRecordStore.byTime(t,min,listOf(ex(t,min),entry(2,work,null,t-60_000,1_000,type=CallLog.Calls.OUTGOING_TYPE))))
        assertEquals("a missed work call is none",CallRecordStore.Companion.ByTime.FORGET,
            CallRecordStore.byTime(t,min,listOf(ex(t,min),entry(2,work,null,t-60_000,0,type=CallLog.Calls.MISSED_TYPE))))
        assertEquals("120 s longer is still it",CallRecordStore.Companion.ByTime.FORGET,CallRecordStore.byTime(t,3*min,listOf(ex(t,min))))
        assertEquals("over 120 s longer: held",CallRecordStore.Companion.ByTime.HOLD,CallRecordStore.byTime(t,3*min+1,listOf(ex(t,min))))
        assertNull("paired this pass",CallRecordStore.byTime(t,min,listOf(ex(t,min)),setOf(1L)))
    }
}
