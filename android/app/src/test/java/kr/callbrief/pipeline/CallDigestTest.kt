package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.co.callsummary.core.android.AndroidSqlPort
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.Instant
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CallDigestTest:ProtectedTextHostTestBase() {
    private fun kst(text:String)=Instant.parse(text+"+09:00").toEpochMilli()
    private fun transcript(id:String,startedMs:Long?,counterpart:String?)=
        CallTranscript(id,1,"c".repeat(64),startedMs,60_000,counterpart,"통화 내용",emptyList(),"m","d".repeat(64),false)

    @Test fun kstDayBoundariesAndEveningCounts() {
        val context:Context=RuntimeEnvironment.getApplication()
        val created=kst("2026-10-29T20:00:00")
        CallRecordStore(context) { created }.use { s ->
            s.insert(transcript("late",kst("2026-10-28T23:59:00"),"어제 상대"))
            s.insert(transcript("early",kst("2026-10-29T00:01:00"),"홍길동"))
            s.insert(transcript("noon",kst("2026-10-29T12:00:00"),"010-1111-2222"))
            s.insert(transcript("unknown",null,null)) // no start time: counted on the day it was stored
            assertEquals(listOf("late"),s.day(LocalDate.of(2026,10,28)).map { it.recordingId })
            assertEquals(listOf("unknown","noon","early"),s.day(LocalDate.of(2026,10,29)).map { it.recordingId })
            val m=CallDigestText.evening(s,LocalDate.of(2026,10,29))
            // v3.5 r15-0: by recording (three recorded calls, none summed up yet).
            assertEquals("녹음 3개 중 정리 0개, 새 체크할 일 0개",m.title)
            assertTrue(m.text,m.text.contains("상대 미상"));assertTrue(m.lines.any { it.contains("010-1111-2222") });assertTrue(m.lines.any { it.contains("홍길동") });assertFalse(m.text.contains("통화 내용"))
        }
        assertEquals(LocalDate.of(2026,10,28),CallRecordStore.kstDay(kst("2026-10-28T23:59:00")))
        assertEquals(LocalDate.of(2026,10,29),CallRecordStore.kstDay(kst("2026-10-29T00:01:00")))
    }

    @Test fun callsStoredWithoutTimeTakeItFromTheFilename() {
        val context:Context=RuntimeEnvironment.getApplication()
        CallRecordStore(context) { kst("2026-10-30T10:00:00") }.use { s ->
            s.insert(transcript("r1",null,"010-1111-2222"))
            s.insert(transcript("r2",null,"홍길동"))
        }
        AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use { p -> p.transaction {
            p.execute("CREATE TABLE IF NOT EXISTS local_files(recording_id TEXT PRIMARY KEY,filename_time_candidate_ms INTEGER)")
            p.execute("INSERT INTO local_files VALUES('r1',?)",kst("2026-10-29T09:30:00"))
            p.execute("INSERT INTO local_files VALUES('r2',NULL)");null
        } }
        CallRecordStore(context) { kst("2026-10-30T10:00:00") }.use { s ->
            assertEquals(listOf(kst("2026-10-29T09:30:00")),s.day(LocalDate.of(2026,10,29)).map { it.startedMs })
            assertEquals(listOf("r2"),s.day(LocalDate.of(2026,10,30)).map { it.recordingId })
        }
    }

    @Test fun eveningTextNamesAtMostTwo() {
        fun rec(name:String?)=CallRecord(name ?: "x",name ?: "x",0,0,name,null,"","TRANSCRIBED",null,null,emptyList(),null,0,null)
        val m=CallDigestText.evening(listOf(rec("가"),rec("나"),rec("다"),rec(null)),2)
        assertEquals("녹음 4개 중 정리 0개, 새 체크할 일 2개",m.title);assertEquals(4,m.lines.size);assertTrue(m.text.startsWith(m.lines.first()))
        assertTrue(m.text.endsWith("아직 정리 중인 통화가 4건 있어요"))
    }

    @Test fun aCallWaitingForHoursSaysItIsLate() {
        val now=kst("2026-10-29T15:00:00")
        fun rec(createdMs:Long,state:String="TRANSCRIBED")=CallRecord("x","x",null,0,null,null,"",state,null,null,emptyList(),null,createdMs,null)
        assertEquals(CallUi.state("TRANSCRIBED"),CallUi.state(rec(now-3_600_000L),now))
        assertEquals(if(CallInboxConfig.enabled) "정리가 늦어지고 있어요, 순서대로 정리해요" else CallUi.state("TRANSCRIBED"),CallUi.state(rec(now-5*3_600_000L),now))
        assertEquals(CallUi.state("TRANSCRIBED"),CallUi.state(rec(kst("2026-10-28T23:30:00")),kst("2026-10-29T07:30:00")))
        assertEquals(CallUi.state("FAILED"),CallUi.state(rec(0,"FAILED"),now))
    }

    @Test fun morningCountsDueTodayAndOverdue() {
        val context:Context=RuntimeEnvironment.getApplication()
        AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use { p -> CallRecordStore(context).close();p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision) VALUES('r','${GeneralLocalStore.OWNER}','g1','d','n','audio/wav',1,0,0,1,1,1)")
            listOf("i1" to "2026-10-29" to "open","i2" to "2026-10-27" to "needs_confirmation","i3" to "2026-10-30" to "open","i4" to "2026-10-20" to "done","i5" to "내일" to "open").forEach { (a,status) ->
                p.execute("INSERT INTO workflow_items(id,recording_id,case_id,kind,title,edition,due_text,status,revision,source_key,evidence_quote,created_ms) VALUES(?,'r',NULL,'TODO',?,'',?,?,1,NULL,'',0)",a.first,"할 일 ${a.first}",a.second,status)
            };null
        } }
        CallRecordStore(context).use { s ->
            // v7.0.3: i2 looks finished and its day is over: in no list.
            assertEquals(listOf("i1"),s.dueItems(LocalDate.of(2026,10,29)).map { it.id })
            // The morning report lists every open item (round 2), not only those with a date.
            val m=CallDigestText.morning(s,LocalDate.of(2026,10,29))
            // v6.7: the title is the first thing to do.
            assertEquals("할 일 i1",m.title);assertEquals(3,m.lines.size);assertFalse(m.text,m.text.contains("할 일 i2"))
            assertTrue(m.lines.none { it.contains("지남") || it.contains("까지") || it.contains("—") })
            assertTrue((m.lines+m.text+m.title).none { it.contains("끝났는지") || it.contains("지금 할 일") })
        }
    }

    /** v6.7: the title is the first item itself, never one that looks finished; the locked screen never shows it. */
    @Test fun theMorningTitleIsTheFirstThingToDoAndTheLockScreenHidesIt() {
        val today=CallUi.today();val at=today.minusDays(1).atTime(10,0).atZone(CallRecordStore.KST).toInstant().toEpochMilli() // "어제 요청" goes by the real day
        fun item(id:String,title:String,status:String="open",company:String?=null,tentative:Boolean=false,ms:Long=at)=CallTodoItem(id,title,"",status,1,company,ms,null,tentative)
        val m=CallDigestText.morning(listOf(item("a","끝난 듯한 일","needs_confirmation",ms=at+2),item("b","견적서 보내기",company="가나건설",ms=at+1),item("c","도면 받기")),today)
        assertEquals("견적서 보내기, 가나건설",m.title);assertEquals("도면 받기, 어제 요청",m.text)
        assertEquals(listOf("견적서 보내기, 가나건설, 어제 요청","도면 받기, 어제 요청","끝난 듯한 일, 어제 요청"),m.lines)
        assertEquals("the title says the first one already","어제 요청",m.big().toString().replace('\u00A0',' ').lines().first())
        assertEquals("오늘 챙길 일이 있어요",CallDigestText.publicTitle(CallDigestSchedule.MORNING,m))
        val one=CallDigestText.morning(listOf(item("b","30톤 반입 확인",tentative=true)),today)
        assertEquals("30톤 반입 확인",one.title);assertEquals("어제 요청, 확인 필요",one.text)
        val finished=CallDigestText.morning(listOf(item("a","끝난 듯한 일","needs_confirmation")),today)
        assertEquals(CallDigestText.NOTHING_TITLE,finished.title);assertEquals(CallDigestText.ONLY_FINISHED,finished.text);assertEquals(listOf(CallDigestText.ONLY_FINISHED),finished.lines)
        val none=CallDigestText.morning(emptyList(),today)
        assertEquals("오늘 새로 챙길 일은 없어요",none.title);assertEquals("체크할 일이 없어요",none.text);assertTrue(none.lines.isEmpty())
        assertEquals(none.title,CallDigestText.publicTitle(CallDigestSchedule.MORNING,none))
        assertEquals("the evening's is a count","녹음 3개",CallDigestText.publicTitle(CallDigestSchedule.EVENING,CallDigestText.Message("녹음 3개","가")))
    }

    /** v7.0: a title too long for the phone's one line is said whole in the first line; what to do is bold, never the company, the
     * day, "외 n개" or the work under way; the words of one group stay on one line. */
    @Test fun theMorningNoticeSetsWhatToDoInBold() {
        val today=CallUi.today();val at=today.minusDays(1).atTime(10,0).atZone(CallRecordStore.KST).toInstant().toEpochMilli() // "어제 요청" goes by the real day
        fun item(id:String,title:String,company:String?=null,tentative:Boolean=false,ms:Long)=CallTodoItem(id,title,"","open",1,company,ms,null,tentative)
        fun bold(c:CharSequence)=(c as android.text.Spanned).let { s -> s.getSpans(0,s.length,android.text.style.StyleSpan::class.java).sortedBy(s::getSpanStart).map { s.substring(s.getSpanStart(it),s.getSpanEnd(it)) } }
        val long="지하 2층 분전반 도면 수정본 받기"
        val m=CallDigestText.morning(listOf(item("a",long,"가나건설",ms=at+2),item("b","30톤 반입 확인","다라철강",ms=at+1)),today,listOf(Issue("철근 단가","회신 대기",emptyList())))
        assertEquals("$long, 가나건설",m.title)
        assertEquals(listOf("$long, 가나건설, 어제 요청","30톤 반입 확인, 다라철강, 어제 요청","진행 중, 철근 단가: 회신 대기"),m.lines)
        assertEquals(listOf(long,"30톤 반입 확인"),bold(m.big()))
        assertEquals("$long, 가나건설, 어제\u00A0요청",m.big().lines().first())
        val short=CallDigestText.morning(List(9) { item("i$it","일 $it",ms=at-it) },today)
        assertEquals("어제\u00A0요청",short.big().lines().first());assertEquals((1..5).map { "일 $it" },bold(short.big()));assertTrue(short.lines.last().startsWith("외 "))
        // On a KakaoTalk day another line stands first: the item is said whole again, and what is bold does not slip a line.
        val sent=CallDigestKakao.withSentLine(short).big()
        assertEquals(listOf(CallDigestKakao.SENT_LINE,"일 0, 어제\u00A0요청"),sent.lines().take(2));assertEquals((0..5).map { "일 $it" },bold(sent))
        val updated=CallDigestText.withUpdate(short,true);assertEquals(CallDigestText.UPDATE_LINE,updated.big().lines().last());assertEquals((1..5).map { "일 $it" },bold(updated.big()))
    }

    @Test fun nextRunIsTheNextKstHour() {
        assertEquals(Instant.parse("2026-10-29T10:00:00Z"),CallDigestTime.next(Instant.parse("2026-10-29T09:59:00Z"),19))
        assertEquals(Instant.parse("2026-10-30T10:00:00Z"),CallDigestTime.next(Instant.parse("2026-10-29T10:00:00Z"),19))
        assertEquals(Instant.parse("2026-10-29T21:00:00Z"),CallDigestTime.next(Instant.parse("2026-10-29T10:00:00Z"),6))
    }
    @Test fun aLateRunKeepsTheDayOfItsTargetAndAVeryLateOneIsSkipped() {
        val target=Instant.parse("2026-10-29T10:00:00Z") // 19:00 KST on the 29th
        // Ran at 00:30 KST on the 30th (5.5 hours late): still the 29th.
        val late=CallDigestTime.plan(Instant.parse("2026-10-29T15:30:00Z"),target)
        assertEquals(java.time.LocalDate.of(2026,10,29),late.day);assertFalse(late.skip)
        // 7 hours late: skipped.
        assertTrue(CallDigestTime.plan(Instant.parse("2026-10-29T17:00:01Z"),target).skip)
        assertFalse(CallDigestTime.plan(Instant.parse("2026-10-29T16:00:00Z"),target).skip)
        // Morning 06:00 KST target of the 30th, run on time.
        assertEquals(java.time.LocalDate.of(2026,10,30),CallDigestTime.plan(Instant.parse("2026-10-29T21:05:00Z"),Instant.parse("2026-10-29T21:00:00Z")).day)
        assertEquals(Instant.parse("2026-10-29T10:00:00Z"),CallDigestTime.previous(Instant.parse("2026-10-29T15:30:00Z"),19))
        assertEquals(Instant.parse("2026-10-28T10:00:00Z"),CallDigestTime.previous(Instant.parse("2026-10-29T09:00:00Z"),19))
        assertEquals("2026-10-29T10:00:00Z",java.time.Instant.ofEpochMilli(CallDigestSchedule.request("evening",Instant.parse("2026-10-29T09:00:00Z"),19).workSpec.input.getLong("targetMs",0)).toString())
    }
}
