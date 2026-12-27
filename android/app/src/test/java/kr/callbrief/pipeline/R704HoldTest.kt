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

/** v7.0.4 (ieum-design-v7.0.4-hold): the phone writes a call's log entry only when the call ends, so a recording read during it
 * is not known to be excluded yet (12/26: sent 9 minutes into an excluded call). Such a recording is not sent this time; what
 * stays unknown goes up in the end. Every name and number is made up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class R704HoldTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val min=60_000L
    private val hour=60*min
    /** When the excluded call began. */
    private val at=Instant.parse("2026-12-26T07:56:00Z").toEpochMilli()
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
    private fun seed(id:String,name:String,lengthMs:Long,storedMs:Long) {
        val fileMs=kr.callbrief.core.RecordingNames.startedAt(name)!!.toEpochMilli()
        port().use { p -> p.transaction {
            p.execute("CREATE TABLE IF NOT EXISTS local_files(recording_id TEXT PRIMARY KEY,root_uri TEXT NOT NULL,actual_document_id TEXT NOT NULL,actual_uri TEXT NOT NULL,source_signature TEXT NOT NULL,plaintext_sha256 TEXT NOT NULL,filename_time_candidate_ms INTEGER,UNIQUE(root_uri,actual_document_id))")
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT OR IGNORE INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,modified_at_ms,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision) VALUES(?,?,'g1',?,?,'audio/mp4',10,?,0,0,1,1,1)",
                id,GeneralLocalStore.OWNER,id,name,fileMs+lengthMs)
            p.execute("INSERT INTO local_files VALUES(?,'content://generated/tree',?,?,'sig','x',?)",id,"doc_$id","content://generated/document/$id",fileMs);null } }
        CallRecordStore(context){ storedMs }.use { db ->
            db.insert(CallTranscript(id,1,"a".repeat(64),fileMs,lengthMs,CallTranscriptionRunner.counterpart(name),"주말에 밥 먹자",emptyList(),"m","b".repeat(64),true)) }
    }
    private fun rid(id:String)="$id|1|${"a".repeat(64)}"
    private fun entry(id:Long,number:String,name:String?,at:Long,len:Long,excluded:Boolean=false,type:Int=CallLog.Calls.INCOMING_TYPE)=
        FirstPass.LogEntry(id,number,name,at,len,type,excluded)
    private val s=JSONObject().put(PipelineSettingsKeys.CONSENT_GRANTED,true)
    private val inbox=FakeInbox()
    private fun pass(now:Long,busy:Boolean?,log:()->List<FirstPass.LogEntry>) { assertTrue(
        CallRecordAnalysisRunner(context,ClaudeCallAnalyzer(),{ s },{ now },inbox,save={ e -> e(s) },callLog=log,smsAllowed={ false },afterSend={},inCall={ busy }).runPending()) }
    private fun pass(now:Long,busy:Boolean?,log:List<FirstPass.LogEntry>)=pass(now,busy) { log }
    private fun sent()=inbox.files.keys.count { it.startsWith(CallInbox.INBOX+"/") }
    private fun n(key:String)=s.optLong(key)
    private fun record(id:String)=CallRecordStore(context){ at }.use { it.record(rid(id)) }
    private fun linked(id:String)=CallRecordStore(context){ at }.use { it.linked(rid(id)) }
    private val family="01020009103";private val work="01020009102"
    /** The phone's newest entry during the call: 44 minutes old. */
    private val earlier=entry(1,work,"김과장",at-44*min,3*min)

    @Test fun aPieceReadDuringAnExcludedCallIsNotSentAndForgottenOnceTheCallIsInTheLog() {
        seed("x",file("홍길동",at+11_000),20_000,at+9*min)
        pass(at+9*min,true,listOf(earlier))
        assertEquals(0,sent())
        val r=record("x")!!;assertEquals(CallRecordStore.TRANSCRIBED,r.state);assertEquals("주말에 밥 먹자",r.transcript)
        assertEquals(1L,n(SendHold.Why.IN_CALL.key));assertEquals(1,s.optInt(SendHold.HOLDING_KEY));assertEquals(1L,n(CallRecordStore.PRIVACY_N_MATCH_SKIPPED))
        pass(at+15*min,false,listOf(earlier,entry(2,family,"우리집",at,738_000,excluded=true)))
        assertEquals(0,sent());assertNull(record("x"))
        assertEquals(1L,n(CallRecordStore.PRIVACY_N_KEPT_BY_TIME));assertEquals(0L,n(CallRecordStore.PRIVACY_N_KEPT_BY_LINK))
        assertEquals(0L,n(CallRecordStore.PRIVACY_N_UPLOADED_UNLINKED));assertEquals(0,s.optInt(SendHold.HOLDING_KEY))
    }

    @Test fun theSameWhenThePhoneDoesNotSayThatACallGoesOn() {
        seed("x",file("홍길동",at+11_000),20_000,at+9*min)
        pass(at+9*min,null,listOf(earlier))
        assertEquals(0,sent());assertNotNull(record("x"));assertEquals(1L,n(SendHold.Why.SETTLE.key))
    }

    @Test fun aWorkCallHeldDuringTheCallGoesUpWithItsEntry() {
        seed("w",file("김과장",at+5_000),2*min,at+4*min)
        pass(at+4*min,true,listOf(earlier))
        assertEquals(0,sent())
        pass(at+15*min,false,listOf(earlier,entry(2,work,"김과장",at,2*min)))
        assertEquals(1,sent());assertTrue(linked("w"));assertEquals("주말에 밥 먹자",record("w")!!.transcript)
        assertEquals(0L,n(CallRecordStore.PRIVACY_N_UPLOADED_UNLINKED));assertEquals(0,s.optInt(SendHold.HOLDING_KEY))
    }

    @Test fun aCallThatStaysUnknownGoesUpAfterTwoHours() {
        seed("u",file("이순신",at),2*min,at+5*min)
        pass(at+2*hour-min,false,listOf(earlier))
        assertEquals(0,sent());assertEquals(1L,n(SendHold.Why.SETTLE.key))
        pass(at+2*hour,false,listOf(earlier))
        assertEquals(1,sent());assertEquals(1L,n(CallRecordStore.PRIVACY_N_UPLOADED_UNLINKED))
    }

    @Test fun aCallStateThatNeverEndsHoldsNothingForGood() {
        seed("u",file("이순신",at),2*min,at+5*min)
        pass(at+3*hour-min,true,listOf(earlier))
        assertEquals(0,sent())
        pass(at+3*hour+5*min,true,listOf(earlier))
        assertEquals(1,sent())
    }

    @Test fun aPieceIsNotTiedToTheWorkCallJustBeforeWhileTheCallGoesOn() {
        // A 20-second work call a minute before; the piece names nobody the log knows: by time and length alone it would fit.
        val before=entry(2,work,"김과장",at-60_000,20_000)
        seed("x",file("홍길동",at+11_000),20_000,at+9*min)
        pass(at+9*min,true,listOf(earlier,before))
        assertEquals(0,sent());assertFalse(linked("x"));assertEquals(1L,n(CallRecordStore.PRIVACY_N_MATCH_SKIPPED))
    }

    @Test fun aSecondRecordingOfAnExcludedCallIsHeldAndForgottenInTheNextPass() {
        seed("f",file("우리집",at+5_000),12*min,at+15*min);seed("x",file("홍길동",at+11_000),20_000,at+15*min)
        val log=listOf(earlier,entry(2,family,"우리집",at,12*min,excluded=true))
        pass(at+15*min,false,log)
        assertEquals(0,sent());assertNull(record("f"))
        pass(at+75*min,false,log)
        assertEquals(0,sent());assertNull(record("x"))
    }

    @Test fun aRecordingTiedBeforeTheCallGoesUpDuringIt() {
        seed("w",file("김과장",at-20*min),2*min,at-10*min)
        val log=listOf(earlier,entry(2,work,"김과장",at-20*min,2*min))
        CallRecordStore(context){ at-9*min }.use { it.reconcileCallLog(log) }
        assertTrue(linked("w"))
        pass(at+min,true,log)
        assertEquals(1,sent());assertEquals(0L,n(SendHold.Why.IN_CALL.key))
    }

    @Test fun withTheCallLogUnreadItWaitsAtMostThreeHours() {
        seed("u",file("이순신",at),2*min,at+5*min)
        pass(at+2*hour+30*min,false) { throw IllegalStateException() }
        assertEquals(0,sent());assertEquals(1L,n(SendHold.Why.NO_READ.key))
        pass(at+3*hour+5*min,false) { throw IllegalStateException() }
        assertEquals(1,sent());assertEquals(1L,n(CallRecordStore.PRIVACY_N_NO_READ_PASSED))
    }

    @Test fun anEmptyCallLogHoldsNothing() {
        seed("u",file("이순신",at),2*min,at+5*min)
        pass(at+5*min,true,emptyList())
        assertEquals(1,sent())
    }

    @Test fun theCallIsAskedAboutBeforeTheCallLogIsRead() {
        val order=mutableListOf<String>()
        CallRecordAnalysisRunner(context,ClaudeCallAnalyzer(),{ s },{ at },inbox,save={ e -> e(s) },callLog={ order+="log";emptyList() },smsAllowed={ false },afterSend={},
            inCall={ order+="call";false }).runPending()
        assertEquals(listOf("call","log"),order)
    }

    @Test fun theRuleAlone() {
        val t=at+10*hour
        fun why(age:Long,stored:Long=0,busy:Boolean?=false,rows:Int?=5)=SendHold.why(t,t-age,t-stored,busy,rows)
        assertEquals(SendHold.Why.SETTLE,why(2*hour-1));assertNull(why(2*hour));assertEquals(SendHold.Why.SETTLE,why(min,busy=null))
        assertEquals(SendHold.Why.IN_CALL,why(3*hour-1,busy=true));assertNull(why(3*hour,busy=true))
        assertNull("no permission: waiting tells nothing",why(min,busy=true,rows=0))
        assertEquals(SendHold.Why.NO_READ,why(9*hour,rows=null));assertNull(why(9*hour,stored=3*hour,rows=null))
        assertNull("stored 3 hours ago",why(min,stored=3*hour,busy=true))
        assertEquals("dated ahead",SendHold.Why.SETTLE,why(-hour));assertNull(why(-4*hour,busy=true))
    }

    @Test fun theOpenHolesAreCounted() {
        val log=listOf(entry(1,family,"우리집",at,12*min,excluded=true))
        assertTrue(SendHold.inside(at+5*min,log));assertFalse("in the time check's window",SendHold.inside(at+2*min,log));assertFalse(SendHold.inside(at+12*min+1,log))
        // Begun 5 minutes into the excluded call: outside the window, so it goes up as before, and is counted.
        seed("m",file("홍길동",at+5*min),30_000,at+13*min)
        pass(at+5*hour,false,log)
        assertEquals(1,sent());assertEquals(1L,n(CallRecordStore.PRIVACY_N_INSIDE_EXCLUDED))
    }

    @Test fun theHeartbeatHasTheCounts() {
        val none=PhoneStatus.privacy(JSONObject())
        assertEquals(0,none.getJSONObject("hold").getInt("now"));assertEquals(0L,none.getJSONObject("open").getLong("insideExcluded"))
        val o=PhoneStatus.privacy(JSONObject().put(SendHold.Why.IN_CALL.key,2L).put(SendHold.HOLDING_KEY,1).put(CallRecordStore.PRIVACY_N_PAIRED_NEAR_EXCLUDED,3L))
        assertEquals(2L,o.getJSONObject("hold").getLong("inCall"));assertEquals(1,o.getJSONObject("hold").getInt("now"))
        assertEquals(3L,o.getJSONObject("open").getLong("pairedNearExcluded"))
    }
}
