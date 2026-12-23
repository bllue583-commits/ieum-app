package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.co.callsummary.core.android.AndroidSqlPort
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDate

/** v6.5 (design v6.1-v6.5, 바로 도는 일은 안 만들기): the phone's second look at "now", and what each word of `tasks.skipNow` does
 * with such an item. Made-up calls only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NowJobsTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val now=1_793_300_000_000L
    private val quote="네 지금 바로 현장으로 갈게요"
    @Before fun setup() {
        context=RuntimeEnvironment.getApplication()
        AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use { p -> p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision) VALUES('rec1',?,'g1','d1','d1.wav','audio/wav',1,1,1,1,1,1)",GeneralLocalStore.OWNER)
            null } }
    }
    private fun task(title:String,q:String=quote,nature:String="now",due:String?=null)=ClaudeCallAnalyzerTest.task("create",null,title,q,due).put("nature",nature)
    private fun applied(t:JSONObject):Pair<List<CallRecordStore.Applied>,List<OpenItem>> =CallRecordStore(context){ now }.use { s ->
        val c=CallTranscript("rec1",1,"a".repeat(64),now,60_000,"010-5555-6666",quote,emptyList(),"m","b".repeat(64),true)
        s.insert(c);val id=CallRecordStore.recordId(c)
        s.applyAnalysis(id,ClaudeCallAnalyzer().filter(ClaudeCallAnalysis.parse(ClaudeCallAnalyzerTest.analysis(JSONArray().put(t))),s.request(s.record(id)!!)))
        s.record(id)!!.applied to s.openItems() }
    private fun mode(m:String)=NowJobs.apply(SecureSettings(context),"""{"tasks":{"skipNow":"$m"}}""")

    @Test fun thePhoneLooksOnceMore() {
        val day=LocalDate.of(2026,11,4)
        fun t(title:String="현장으로 이동",q:String=quote,op:String="create",due:String?=null,n:Boolean=true)=ClaudeCallAnalysis.Task(op,null,title,due,q,now=n)
        assertTrue(NowJobs.sure(t(),false,day));assertTrue(NowJobs.sure(t(due="2026-11-04"),false,day))
        assertFalse("later",NowJobs.sure(t(n=false),false,day));assertFalse("a time was given",NowJobs.sure(t(),true,day))
        assertFalse("tomorrow",NowJobs.sure(t(due="2026-11-05"),false,day));assertFalse("an update",NowJobs.sure(t(op="update"),false,day))
        listOf("견적서 보내기","철근 3톤 확인","안전 점검 서류","도면 회신 확인").forEach { assertFalse(it,NowJobs.sure(t(it),false,day)) }
        listOf("세 톤 지금 보낼게요","세 장 지금 보낼게요","두 시에 갈게요","내일 바로 갈게요","월요일에 갈게요","누수 보러 지금 갈게요","레미콘 지금 보내요","공문 바로 보낼게요","바로 이체할게요").forEach { assertFalse(it,NowJobs.sure(t(q=it),false,day)) }
        assertFalse("only looked into",NowJobs.sure(t().copy(tentative=true),false,day));assertFalse("the day is not known",NowJobs.sure(t(),false,null))
        assertFalse("the quote counts too",NowJobs.sure(t(q="지금 바로 입금해 드릴게요"),false,day))
        listOf("ON","",null,true).forEach { v -> assertEquals(NowJobs.COUNT,NowJobs.mode(JSONObject().put(NowJobs.SWITCH,v ?: JSONObject.NULL))) }
    }
    @Test fun itGoesOutCountingTheItemIsMadeAndMarked() {
        val (a,open)=applied(task("현장으로 이동"));assertEquals(1,open.size)
        assertTrue(a.single().applied);assertTrue(a.single().now);assertNull(a.single().reason)
    }
    @Test fun aLaterOneIsNotMarked() { val (a,open)=applied(task("현장으로 이동",nature="later"));assertEquals(1,open.size);assertFalse(a.single().now) }
    @Test fun offMarksNothing() { mode("off");val (a,open)=applied(task("현장으로 이동"));assertEquals(1,open.size);assertFalse(a.single().now) }
    /** v6.8: no "on" any more; one stored by an earlier build counts, and the item is made. */
    @Test fun anOldOnMakesTheItemAndMarksIt() {
        mode("on");assertFalse(SecureSettings(context).snapshot().has(NowJobs.SWITCH));SecureSettings(context).update { it.put(NowJobs.SWITCH,"on") }
        val (a,open)=applied(task("현장으로 이동"));assertEquals(1,open.size);assertTrue(a.single().applied);assertTrue(a.single().now)
    }
}
