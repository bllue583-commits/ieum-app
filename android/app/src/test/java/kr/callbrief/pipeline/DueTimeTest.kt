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
            "14:30" to "두 시 반에 만나요","14:30" to "두시 삼십분에 만나요","12:00" to "정오에 만나요","11:00" to "오전 열한 시에 와요","09:00" to "아침 9시","15:00" to "11월 5일 3시요",
            // The part of the day said with it (review 12/23).
            "21:00" to "밤 9시","05:00" to "새벽 5시","14:00" to "낮 2시","16:00" to "오후에 네 시","13:00" to "점심 1시","12:00" to "낮 12시","19:00" to "저녁때 7시에","19:00" to "내일저녁 일곱시에 봬요",
            "15:00" to "한 세 시쯤 갈게요","16:05" to "네 시 오분에 와요","16:00" to "3층 타설은 두 시에서 네 시로 하죠","16:00" to "두 시 말고 네 시에 봬요","14:00" to "두 시에 공사 시작해요","14:00" to "점심 먹고 2시에 봐요",
            "14:00" to "한 시간 걸리니까 두 시에 봐요","15:00" to "세 시 전화 주세요","15:00" to "세 시에 안전 교육이요","14:00" to "2시 3층에서 봐요","18:00" to "저녁 6시","06:00" to "새벽 여섯 시","18:00" to "18시까지요").forEach { (t,q) -> assertTrue("$t in $q: ${DueTime.read(q)}",DueTime.said(t,q)) }
        listOf("16:00" to "내일 오후에 봅시다","14:00" to "두 시간 걸려요","14:00" to "2시간이면 돼요","14:00" to "두 시 반에 만나요","14:30" to "2시에 만나요","16:00" to "오전 4시에 와요","04:00" to "오후 4시에 와요",
            "15:00" to "3층 타설이요","14:00" to "2026-11-04 10:00","14:30" to "2시 반장님이 오세요",
            // Read wrong before the review, word for word.
            "09:00" to "밤 9시","17:00" to "새벽 5시","02:00" to "낮 2시","04:00" to "오후에 네 시","12:00" to "밤 12시","16:10" to "네시 십분 전","15:00" to "두 세시쯤","12:00" to "1~2시","14:00" to "두 시공사",
            // Unsure: nothing is kept.
            "00:00" to "밤 12시","16:00" to "네시 십분 전","16:00" to "네시 오분 전에","14:00" to "1~2시","15:00" to "두세시쯤","14:00" to "2시나 3시","15:00" to "2시나 3시","14:00" to "2시~3시","15:00" to "두 시에서 세 시 사이",
            "07:00" to "저녁 먹고 7시에","10:00" to "밤 9시에서 10시로","19:00" to "7시에 봐요","14:00" to "두 시 말고 네 시에","13:00" to "열 한시에","14:00" to "두 시안 중에","14:30" to "두 시 반입해요","13:00" to "한 시간만 늦추죠",
            // Second review: five and six without a part of the day, two hours without a word between, around, refused, told, loose minutes.
            "18:00" to "레미콘 6시에 옵니다","06:00" to "레미콘 6시에 옵니다","17:00" to "다섯 시에 봬요","09:00" to "9시 10시쯤","10:00" to "9시 10시쯤","15:00" to "세 시 이후에 오세요","14:00" to "두 시 전까지 보내 주세요","16:00" to "네 시 전후로 갈게요",
            "15:00" to "세시엔 안돼요","15:00" to "세 시는 어려워요","14:00" to "아까 2시에 통화한 대로요","14:00" to "2시 30에 봬요","14:30" to "2시 30에 봬요")
            .forEach { (t,q) -> assertFalse("$t in $q: ${DueTime.read(q)}",DueTime.said(t,q)) }
        listOf("9:00","24:00","14:60","오후 2시","none","",null).forEach { assertNull("$it",DueTime.clean(it)) }
        assertEquals("14:00",DueTime.clean(" 14:00 "));assertTrue(DueTime.isNone("none"));assertFalse(DueTime.isNone(null))
        assertTrue(DueTime.unsure("21:00",listOf("9")));assertTrue(DueTime.unsure("14:30",listOf("30")));assertFalse(DueTime.unsure("14:00",listOf("3","30")))
    }

    private fun filtered(transcript:String,quote:String,due:String?,time:String?,op:String="create",open:List<ClaudeCallRequest.OpenTask> =emptyList(),times:NumberGuard.Times?=null)=
        ClaudeCallAnalyzer().filter(ClaudeCallAnalysis.parse(ClaudeCallAnalyzerTest.analysis(JSONArray().put(task(op,if(op=="create") null else open.first().id,"3층 타설 일정 확인",quote,due,time)))),
            ClaudeCallAnalyzerTest.request(open,transcript).copy(segmentTimes=times)).tasks.single()

    /** The request's call is at 10:00 on 10/29. */
    @Test fun aTimeBeforeTheCallItselfIsNoTime() {
        val q="3층 타설은 이따 7시에 보기로 해요"
        assertNull(filtered(q,q,"2026-10-29","07:00").dueTime);assertEquals("another day","07:00",filtered(q,q,"2026-10-30","07:00").dueTime)
        val later="3층 타설은 이따 네 시에 보기로 해요";assertEquals("16:00",filtered(later,later,"2026-10-29","16:00").dueTime)
        // A time alone goes on the item's own day.
        val today=ClaudeCallRequest.OpenTask("i1","3층 타설 일정 확인","2026-10-29","open",null)
        filtered(q,q,null,"07:00","update",listOf(today)).let { assertNull(it.dueTime);assertTrue(it.timeDropped) }
    }

    @Test fun theLinesNearTheQuoteAndTheRecogniserDecide() {
        // The part of the day left out of the quote.
        assertNull(filtered("3층 타설은 밤 9시에 하기로 했어요","9시에 하기로 했어요","2026-10-30","09:00").dueTime)
        // A loose quote: the hour said far from it is another matter's.
        val loose="지하 주차장 바닥 콘크리트 타설은 금요일 오후 2시에 하기로 했습니다";val said="지하 주차장 바닥 콘크리트 타설은 금요일 오후에 하기로 했습니다"
        val far=(1..12).joinToString("\n") { "그건 그렇게 하시죠" }
        assertNull(filtered("$said\n$far\n점심은 오후 2시에 먹었어요",loose,"2026-10-30","14:00").dueTime)
        assertEquals("near it","14:00",filtered("$said\n네 오후 2시요",loose,"2026-10-30","14:00").dueTime)
        // The recogniser was unsure of the hour.
        val q="3층 타설은 내일 4시에 하기로 했어요"
        fun times(vararg unsure:String)=NumberGuard.Times(listOf(0L),listOf(5000L),if(unsure.isEmpty()) emptyMap() else mapOf(0 to unsure.toList()))
        assertEquals("16:00",filtered(q,q,"2026-10-30","16:00",times=times()).dueTime);assertNull(filtered(q,q,"2026-10-30","16:00",times=times("4")).dueTime)
        assertEquals("another number","16:00",filtered(q,q,"2026-10-30","16:00",times=times("3")).dueTime)
    }

    @Test fun aTimeNobodySaidIsClearedAndCounted() = store().use { s ->
        call(s,"3층 타설은 내일 오후에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00")
        assertEquals("2026-11-05" to null,s.only())
        call(s,"계약서는 금요일 세 시에 쓰기로 하죠","create",null,"계약서 작성","2026-11-06","15:00")
        assertEquals("15:00",s.openItems().single { it.title=="계약서 작성" }.dueTime)
        val hb=DueTime.heartbeat(saved.opt(DueTime.KEY),s.timedOpen())
        assertEquals("{\"given\":2,\"unquoted\":1,\"open\":1,\"sameDay\":0}",hb.toString())
        assertEquals("{\"given\":0,\"unquoted\":0,\"open\":0,\"sameDay\":0}",DueTime.heartbeat(null,0).toString())
    }

    /** v6.7: times agreed for the day of the call itself, and those already over when the result came; by the day it came, for a week. */
    @Test fun aTimeOfTheCallsOwnDayIsCountedAndWhetherItWasOverOnArrival() {
        val day=java.time.LocalDate.of(2026,11,4)
        fun at(t:String,d:java.time.LocalDate=day)=d.atTime(java.time.LocalTime.parse(t)).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
        assertEquals(listOf("same@2026-11-04"),DueTime.arrival("2026-11-04","15:00",at("10:00"),at("11:30")))
        assertEquals(listOf("same@2026-11-04","pastOnArrival@2026-11-04"),DueTime.arrival("2026-11-04","15:00",at("14:00"),at("15:30")))
        assertEquals("the result came the next day",listOf("same@2026-11-05","pastOnArrival@2026-11-05"),DueTime.arrival("2026-11-04","15:00",at("14:00"),at("07:30",day.plusDays(1))))
        assertEquals("another day",emptyList<String>(),DueTime.arrival("2026-11-05","15:00",at("14:00"),at("15:30")))
        assertEquals("no day",emptyList<String>(),DueTime.arrival(null,"15:00",at("14:00"),at("15:30")))
        assertEquals("a late first pass",emptyList<String>(),DueTime.arrival("2026-11-04","15:00",at("14:00"),at("15:30",day.plusDays(8))))
        val o=JSONObject("""{"given":9,"same@2026-10-28":4,"same@2026-10-29":1,"same@2026-11-04":2,"pastOnArrival@2026-11-04":1}""")
        assertEquals(3L,DueTime.week(o.toString(),DueTime.SAME,day));assertEquals(1L,DueTime.week(o,DueTime.PAST,day));assertEquals(0L,DueTime.week(null,DueTime.PAST,day))
        assertEquals("{\"given\":9,\"unquoted\":0,\"open\":2,\"sameDay\":3}",DueTime.heartbeat(o.toString(),2,day).toString())
        DueTime.prune(o,day);assertFalse(o.has("same@2026-10-28"));assertTrue(o.has("same@2026-10-29"));assertEquals(9,o.getInt("given"))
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
        assertNull(past.due);assertNull(past.dueTime);assertTrue(past.timeDropped)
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

    /** A time that was changed to one that is not sure, or taken back, takes the old one away (it would be shown, and rung at). */
    @Test fun anUnsureChangeClearsTheOldTime() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00");val id=s.openItems().single().id
        fun again() { call(s,"3층 타설은 그럼 내일 두 시에 하죠","update",id,"3층 타설 일정 확인",null,"14:00");assertEquals("2026-11-05" to "14:00",s.only()) }
        call(s,"3층 타설은 한 시간만 늦추죠","update",id,"3층 타설 일정 확인",null,"15:00");assertEquals("2026-11-05" to null,s.only());again()
        call(s,"3층 타설은 한 시간만 늦추죠","update",id,"3층 타설 일정 확인","2026-11-05","15:00");assertEquals("the same date with it","2026-11-05" to null,s.only());again()
        call(s,"3층 타설 시각은 다시 정하기로 해요","update",id,"3층 타설 일정 확인",null,"none");assertEquals("2026-11-05" to null,s.only());again()
        assertEquals("taken back is not counted as unquoted","6/2/1",DueTime.heartbeat(saved.opt(DueTime.KEY),s.timedOpen()).let { "${it.getInt("given")}/${it.getInt("unquoted")}/${it.getInt("open")}" })
        val none=ClaudeCallAnalysis.parse(ClaudeCallAnalysis("요약",emptyList(),null,null,emptyList(),listOf(ClaudeCallAnalysis.Task("update","i1","가",null,"나",timeNone=true))).toJson().let { JSONObject(it.toString()) }).tasks.single()
        assertTrue("stored and read again",none.timeNone);assertNull(none.dueTime)
    }

    @Test fun anItemOfTheUsersOwnLosesAChangedTimeOnly() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00");val id=s.openItems().single().id
        AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use { p -> p.transaction { p.execute("UPDATE workflow_items SET revision=revision+1 WHERE id=?",id);null } }
        call(s,"3층 타설은 펌프카 한 대 더 불러요","update",id,"3층 타설 일정 확인",null,null);assertEquals("nothing about the time","2026-11-05" to "14:00",s.only())
        call(s,"3층 타설은 모레 네 시로 하죠","update",id,"3층 타설 일정 확인","2026-11-06","16:00");assertEquals("the date stays theirs","2026-11-05" to null,s.only())
        assertTrue(s.openItems().single().aiNote.orEmpty().contains("내용이 바뀐 것 같아요"))
    }

    @Test fun theSameTitleAskedForAgainBringsItsTime() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00")
        call(s,"3층 타설은 내일 네 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","16:00");assertEquals("2026-11-05" to "16:00",s.only())
        call(s,"3층 타설은 내일 한 시간만 늦추죠","create",null,"3층 타설 일정 확인","2026-11-05","17:00");assertEquals("not sure","2026-11-05" to null,s.only())
        // Another day while the first is still ahead: two jobs, and each is found again by its day.
        call(s,"3층 타설은 금요일에도 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-06","14:00")
        call(s,"3층 타설은 금요일 세 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-06","15:00")
        assertEquals(setOf("2026-11-05" to null,"2026-11-06" to "15:00"),s.openItems().map { it.due to it.dueTime }.toSet())
        call(s,"3층 타설은 네 시에 하기로 했어요","create",null,"3층 타설 일정 확인",null,"16:00")
        assertEquals("which day is not known",setOf("2026-11-05" to null,"2026-11-06" to "15:00"),s.openItems().map { it.due to it.dueTime }.toSet())
    }

    @Test fun anotherCompanysAppointmentLeavesTheItemAlone() = store().use { s ->
        fun of(company:String,quote:String,due:String,time:String) { calls++;now=started+calls*600_000L
            val c=CallTranscript("rec$calls",1,"a".repeat(64),now,60_000,"010-5555-6666","$company $quote",emptyList(),"m","b".repeat(64),true)
            s.insert(c);val rid=CallRecordStore.recordId(c)
            s.applyAnalysis(rid,ClaudeCallAnalysis("요약",emptyList(),null,null,emptyList(),listOf(ClaudeCallAnalysis.Task("create",null,"현장 회의 참석 확인",due,quote,company=company,dueTime=time)))) }
        of("△△철강","회의는 내일 두 시에 하기로 했어요","2026-11-05","14:00")
        of("□□콘크리트","회의는 내일 네 시에 하기로 했어요","2026-11-05","16:00");assertEquals("2026-11-05" to "14:00",s.only())
        of("△△철강","회의는 내일 세 시에 하기로 했어요","2026-11-05","15:00");assertEquals("the same company","2026-11-05" to "15:00",s.only())
    }

    /** A finished one of the same title is found first: the open one of another day is still left as it is. */
    @Test fun aFinishedTwinDoesNotOpenTheWayToTheOneAhead() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00");val first=s.openItems().single()
        call(s,"3층 타설은 다음 주 목요일 세 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-12","15:00")
        s.completeItem(first.id,first.revision)
        call(s,"3층 타설은 그다음 주 네 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-19","16:00")
        assertTrue(s.openItems().toString(),s.openItems().any { it.due=="2026-11-12" && it.dueTime=="15:00" })
    }

    @Test fun withoutACompanyTheNumberTells() = store().use { s ->
        fun from(number:String,quote:String,time:String) { calls++;now=started+calls*600_000L
            val c=CallTranscript("rec$calls",1,"a".repeat(64),now,60_000,number,quote,emptyList(),"m","b".repeat(64),true)
            s.insert(c);s.applyAnalysis(CallRecordStore.recordId(c),ClaudeCallAnalysis("요약",emptyList(),null,null,emptyList(),listOf(ClaudeCallAnalysis.Task("create",null,"현장 회의 참석 확인","2026-11-05",quote,dueTime=time)))) }
        from("010-5555-6666","회의는 내일 두 시에 하기로 했어요","14:00");from("010-7777-8888","회의는 내일 네 시에 하기로 했어요","16:00")
        assertEquals("someone else's","2026-11-05" to "14:00",s.only())
        from("010-5555-6666","회의는 내일 세 시에 하기로 했어요","15:00");assertEquals("2026-11-05" to "15:00",s.only())
    }

    @Test fun anAppointmentMadeAgainIsOpenAgain() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00");val id=s.openItems().single().id
        call(s,"3층 타설은 없던 걸로 하기로 했어요","done_suggested",id,"3층 타설 일정 확인",null,null)
        call(s,"3층 타설은 금요일 세 시에 다시 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-06","15:00")
        assertEquals("open",s.openItems().single().status);assertEquals("2026-11-06" to "15:00",s.only())
    }

    /** The new date cannot be (before the call) and no time came with it: the job moved, so the old time is wrong too. */
    @Test fun aDateThatCannotBeTakesTheOldTimeAway() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00");val id=s.openItems().single().id
        call(s,"3층 타설은 월요일로 옮기기로 했어요","update",id,"3층 타설 일정 확인","2026-11-02",null);assertEquals("2026-11-05" to null,s.only())
    }

    @Test fun anItemSaidToBeDoneShowsNoTime() = store().use { s ->
        call(s,"3층 타설은 내일 두 시에 하기로 했어요","create",null,"3층 타설 일정 확인","2026-11-05","14:00");val id=s.openItems().single().id
        call(s,"3층 타설은 없던 걸로 하기로 했어요","done_suggested",id,"3층 타설 일정 확인",null,null)
        assertEquals("needs_confirmation",s.openItems().single().status)
        assertTrue(s.tidyState(true,now).getJSONArray("tasks").getJSONObject(0).isNull("dueTime"))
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
        assertEquals("v6.7: never asked, no agreed time","오늘 요청",CallCardView.Content.statusWords(t.copy(status="needs_confirmation"),started))
        val card=ContactCard("k",emptyList(),null,null,null,emptyList(),listOf(t),emptyList(),emptyList(),started)
        assertEquals("14:00",ContactCard.parse("k",card.toJson()).openTasks.single().dueTime)
    }
}
