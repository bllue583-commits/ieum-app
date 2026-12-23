package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.call.CallCardView
import kr.co.callsummary.core.android.AndroidSqlPort
import org.json.JSONArray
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
import java.time.Instant
import java.time.LocalDate

/** v6.3 (design v6.1-v6.5, 약속 시각): a time is kept only when the quote says it, every row of the table of changes, and where
 * it goes (the request, the tidy state, the card, the screens' words, the heartbeat). Made-up calls only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DueTimeTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val started=Instant.parse("2026-11-04T01:00:00Z").toEpochMilli()
    private var now=started
    private var calls=0
    private val saved=JSONObject()
    private fun store()=CallRecordStore(context,{ now },CallRecordStore.SettingsEdit { e -> synchronized(saved) { e(saved) } })
    @Before fun setup() {
        context=RuntimeEnvironment.getApplication()
        ContactCards.shutdown();ContactCards.clearPending()
        AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use { p -> p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            (1..9).map { "rec$it" }.forEach { id ->
                p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision) VALUES(?,?,'g1',?,?,'audio/wav',1,1,1,1,1,1)",
                    id,GeneralLocalStore.OWNER,id,"$id.wav") }
            null } }
    }
    @After fun tearDown() { ContactCards.shutdown();ContactCards.clearPending() }

    private fun task(op:String,id:String?,title:String,quote:String,due:String?,time:String?)=ClaudeCallAnalyzerTest.task(op,id,title,quote,due).put("dueTime",time ?: JSONObject.NULL)
    /** One more call that says [quote], answered with [t], through the same filter as on the phone. */
    private fun call(s:CallRecordStore,quote:String,op:String,id:String?,title:String,due:String?,time:String?) {
        calls++;now=started+calls*600_000L
        val c=CallTranscript("rec$calls",1,"a".repeat(64),now,60_000,"010-5555-6666",quote,emptyList(),"m","b".repeat(64),true)
        s.insert(c);val rid=CallRecordStore.recordId(c);val r=s.request(s.record(rid)!!)
        s.applyAnalysis(rid,ClaudeCallAnalyzer().filter(ClaudeCallAnalysis.parse(ClaudeCallAnalyzerTest.analysis(JSONArray().put(task(op,id,title,quote,due,time)))),r))
    }
    private fun CallRecordStore.only()=openItems().single().let { it.due to it.dueTime }

    @Test fun theTimeMustBeSaid() {
        listOf("16:00" to "내일 4시에 봅시다","16:00" to "내일 네 시에 봅시다","16:00" to "오후네시에 봅시다","16:00" to "16시에 봅시다","16:00" to "십육 시에 봅시다","16:00" to "16:00까지 오세요",
            "14:30" to "두 시 반에 만나요","14:30" to "두시 삼십분에 만나요","12:00" to "정오에 만나요","11:00" to "오전 열한 시에 와요","09:00" to "아침 9시","15:00" to "11월 5일 3시요").forEach { (t,q) -> assertTrue("$t in $q",DueTime.said(t,q)) }
        listOf("16:00" to "내일 오후에 봅시다","14:00" to "두 시간 걸려요","14:00" to "2시간이면 돼요","14:00" to "두 시 반에 만나요","14:30" to "2시에 만나요","16:00" to "오전 4시에 와요","04:00" to "오후 4시에 와요",
            "15:00" to "3층 타설이요","14:00" to "2026-11-04 10:00","14:30" to "2시 반장님이 오세요").forEach { (t,q) -> assertFalse("$t in $q",DueTime.said(t,q)) }
        listOf("9:00","24:00","14:60","오후 2시","",null).forEach { assertNull("$it",DueTime.clean(it)) }
        assertEquals("14:00",DueTime.clean(" 14:00 "))
    }

    @Test fun aTimeNobodySaidIsClearedAndCounted() = store().use { s ->
        call(s,"3층 타설은 내일 오후에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00")
        assertEquals("2026-11-05" to null,s.only())
        call(s,"계약서는 금요일 세 시에 쓰기로 하죠","create",null,"계약서 작성","2026-11-06","15:00")
        assertEquals("15:00",s.openItems().single { it.title=="계약서 작성" }.dueTime)
        val hb=DueTime.heartbeat(saved.opt(DueTime.KEY),s.timedOpen())
        assertEquals("{\"given\":2,\"unquoted\":1,\"open\":1}",hb.toString())
        assertEquals("{\"given\":0,\"unquoted\":0,\"open\":0}",DueTime.heartbeat(null,0).toString())
    }

    /** A quote close to the call but not letter for letter may carry an invented hour: the call itself must say it. */
    @Test fun aLooseQuoteNeedsTheTimeInTheCall() {
        val r=ClaudeCallAnalyzerTest.request(transcript="지하 주차장 바닥 콘크리트 타설은 금요일 오후에 하기로 했습니다")
        val t=ClaudeCallAnalyzer().filter(ClaudeCallAnalysis.parse(ClaudeCallAnalyzerTest.analysis(JSONArray().put(
            task("create",null,"지하 주차장 타설 확인","지하 주차장 바닥 콘크리트 타설은 금요일 오후 2시에 하기로 했습니다","2026-10-30","14:00")))),r).tasks.single()
        assertNull(t.dueTime);assertTrue(t.timeDropped)
        // A date before the call goes, and its time with it: it must not land on the item's old date.
        val past=ClaudeCallAnalyzer().filter(ClaudeCallAnalysis.parse(ClaudeCallAnalyzerTest.analysis(JSONArray().put(
            task("create",null,"견적서 보내기","견적서는 두 시에 메일로 보내드릴게요","2026-10-01","14:00")))),ClaudeCallAnalyzerTest.request(transcript="견적서는 두 시에 메일로 보내드릴게요")).tasks.single()
        assertNull(past.due);assertNull(past.dueTime);assertFalse(past.timeDropped)
        // Stored and read again: the same.
        val kept=ClaudeCallAnalysis.parse(ClaudeCallAnalysis("요약",emptyList(),null,null,emptyList(),listOf(ClaudeCallAnalysis.Task("create",null,"가","2026-11-05","나",dueTime="14:00"),t))
            .toJson().let { JSONObject(it.toString()) }).tasks
        assertEquals("14:00",kept[0].dueTime);assertNull(kept[1].dueTime);assertTrue(kept[1].timeDropped)
    }

    @Test fun everyRowOfTheTableOfChanges() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00")
        assertEquals("2026-11-05" to "14:00",s.only());val id=s.openItems().single().id
        call(s,"3층 타설은 두 시에서 네 시로 하죠","update",id,"3층 타설 일정 확인",null,"16:00")
        assertEquals("the time alone","2026-11-05" to "16:00",s.only())
        call(s,"3층 타설은 펌프카 한 대 더 불러요","update",id,"3층 타설 일정 확인",null,null)
        assertEquals("neither","2026-11-05" to "16:00",s.only())
        call(s,"3층 타설은 내일 그대로 합니다","update",id,"3층 타설 일정 확인","2026-11-05",null)
        assertEquals("the same date again","2026-11-05" to "16:00",s.only())
        call(s,"3층 타설은 금요일로 미루기로 했어요","update",id,"3층 타설 일정 확인","2026-11-06",null)
        assertEquals("a new date alone","2026-11-06" to null,s.only())
        call(s,"3층 타설은 월요일 아홉 시로 하죠","update",id,"3층 타설 일정 확인","2026-11-09","09:00")
        assertEquals("both","2026-11-09" to "09:00",s.only())
    }

    @Test fun theTidyMovesTheTimeWithItsDate() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00")
        call(s,"계약서 초안은 받아서 검토하기로 했어요","create",null,"계약서 초안 검토",null,null)
        val a=s.openItems().single { it.dueTime!=null };val b=s.openItems().single { it.dueTime==null }
        val state=s.tidyState(true,now).getJSONArray("tasks")
        val times=(0 until state.length()).map { state.getJSONObject(it) }.associate { it.getString("id") to it.opt("dueTime") }
        assertEquals("14:00",times[a.id]);assertEquals(JSONObject.NULL,times[b.id])
        fun tidy(o:JSONObject)=s.applyTidy(JSONObject().put("rev",1).put("tasks",JSONArray().put(o)))
        assertEquals(1,tidy(JSONObject().put("op","rewrite").put("id",a.id).put("title","3층 타설 일정 다시 확인").put("due","2026-11-05")))
        assertEquals("the same date keeps it","14:00",s.openItems().single { it.id==a.id }.dueTime)
        assertEquals(1,tidy(JSONObject().put("op","merge").put("id",a.id).put("into",b.id)))
        assertEquals("both handed over","2026-11-05" to "14:00",s.only())
        assertEquals(1,tidy(JSONObject().put("op","rewrite").put("id",b.id).put("title","계약서 초안 검토하기").put("due","2026-11-07")))
        assertEquals("another date clears it","2026-11-07" to null,s.only())
    }

    @Test fun theTimeReachesTheRequestTheCardAndTheScreens() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00")
        val next=CallTranscript("rec9",1,"a".repeat(64),started+86_400_000L,60_000,"010-5555-6666","네 다시 연락드릴게요",emptyList(),"m","b".repeat(64),true)
        s.insert(next);val r=s.request(s.record(CallRecordStore.recordId(next))!!)
        assertEquals("14:00",r.openTasks.single().dueTime);assertTrue(ClaudeCallAnalyzer.userMessage(r).contains("\"dueTime\":\"14:00\""))
        val day=LocalDate.of(2026,11,4)
        assertEquals("내일 14:00",DueTime.words("2026-11-05","14:00",day));assertEquals("오늘 14:00",DueTime.words("2026-11-04","14:00",day));assertEquals("11월 9일 14:00",DueTime.words("2026-11-09","14:00",day))
        assertNull("past",DueTime.words("2026-11-03","14:00",day));assertNull("no time, no day",DueTime.words("2026-11-05",null,day));assertNull(DueTime.words("","14:00",day))
        val t=ContactCard.Task("i1","3층 타설 일정 확인",started,"open",null,dueMs=ContactCards.dueMs("2026-11-05"),dueTime="14:00")
        assertEquals("내일 14:00",CallCardView.Content.statusWords(t,started));assertEquals("오늘 요청",CallCardView.Content.statusWords(t.copy(dueTime=null),started))
        assertEquals("끝났는지 확인",CallCardView.Content.statusWords(t.copy(status="needs_confirmation"),started))
        val card=ContactCard("k",emptyList(),null,null,null,emptyList(),listOf(t),emptyList(),emptyList(),started)
        assertEquals("14:00",ContactCard.parse("k",card.toJson()).openTasks.single().dueTime)
    }
}
