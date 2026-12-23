package kr.callbrief.pipeline.report

import kotlinx.coroutines.runBlocking
import kr.callbrief.GeneralLocalStore
import kr.callbrief.IeumApplication
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.CallRecordStore
import kr.callbrief.pipeline.CallTranscript
import kr.callbrief.pipeline.ClaudeCallAnalysis
import kr.callbrief.pipeline.ContactCards
import kr.callbrief.pipeline.PipelineSettingsKeys
import kr.co.callsummary.core.android.AndroidSqlPort
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDate

/** v6.6: the morning without the tidy's report, all the way from the call store to the messages that went: [ReportFetch.run]'s last
 * try, its own store read and its own count. Made-up calls only; each carries a word of its own, so what must not go is found. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PhoneReportFromStoreTest:ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val day=LocalDate.of(2026,11,10);private val yesterday=day.minusDays(1)
    private fun kst(h:Int,m:Int=0,d:LocalDate=yesterday)=d.atTime(h,m).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
    private val quote="견적서는 내일까지 메일로 보내드릴게요"
    private val sent=mutableListOf<KakaoReport.Message>()
    private fun store()=IeumApplication.store(app)
    private fun port()=AndroidSqlPort(app,GeneralLocalStore.DATABASE,app.assets.open("call_core_schema.sql"))

    @Before fun setup() {
        port().use { p -> p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            (0..9).forEach { i -> p.execute("""INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,
                mime_type,byte_count,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision,original_started_at_ms) VALUES(?,?,'g1',?,'x.m4a','audio/mp4',600000,0,0,1,1,1,?)""",
                "rec$i",GeneralLocalStore.OWNER,"rec$i",kst(12)) }
            null
        } }
        SecureSettings(app).update { it.put(PipelineSettingsKeys.KAKAO_LINKED,true) }
        val at=ReportFetch.plan(day,ReportFetch.TRIES.lastIndex).atMs
        KakaoReport.appKey={ "abc123" };KakaoReport.pause={};KakaoReport.clock={ at };ReportFetch.clock={ at }
        KakaoReport.coverageOf=null;KakaoReport.tagPng={ _,tag -> tag.toByteArray() };KakaoReport.webBase={ "" }
        KakaoReport.senderFactory={ object:KakaoReport.Sender {
            override suspend fun uploadImage(png:ByteArray):String?="https://k.kakaocdn.net/img/t.png"
            override suspend fun send(message:KakaoReport.Message,imageUrl:String?):String? { sent+=message;return null }
        } }
        ReportFetch.scheduler={ _,_ -> }
        ReportFetch.sourceFactory={ object:ReportFetch.Source { override fun get(path:String,etag:String?)=ReportFetch.Response(404,null,null) } }
        Weather.sourceFactory={ object:Weather.Source { override fun get(url:String)=Weather.Response(503,null) } }
    }
    private val realTagPng=KakaoReport.tagPng
    @After fun reset() {
        KakaoReport.appKey={ kr.callbrief.BuildConfig.KAKAO_APP_KEY };KakaoReport.pause={ kotlinx.coroutines.delay(it) }
        KakaoReport.clock={ System.currentTimeMillis() };ReportFetch.clock={ System.currentTimeMillis() }
        KakaoReport.senderFactory=null;ReportFetch.sourceFactory=null;ReportFetch.scheduler=null;Weather.sourceFactory=null
        KakaoReport.tagPng=realTagPng;KakaoReport.webBase={ kr.callbrief.BuildConfig.KAKAO_WEB_BASE }
        IeumApplication.shutdown();ContactCards.clearPending()
    }

    private fun insert(i:Int,at:Long):String {
        val t=CallTranscript("rec$i",1,"a".repeat(64),at,60_000,"010-2000-30${i}0",quote,listOf(CallTranscript.Segment(0,5000,quote)),"m","b".repeat(64),true)
        store().insert(t);return CallRecordStore.recordId(t)
    }
    private fun analyzed(i:Int,at:Long,summary:String,company:String,vararg tasks:String)=insert(i,at).also { id ->
        store().applyAnalysis(id,ClaudeCallAnalysis(summary,emptyList(),null,company,emptyList(),tasks.map { ClaudeCallAnalysis.Task("create",null,it,null,quote) })) }
    private fun words()=sent.joinToString("\n") { m -> when(m) {
        is KakaoReport.Message.Text -> m.text;is KakaoReport.Message.Feed -> m.title+"\n"+m.body
        is KakaoReport.Message.ListCard -> m.header+"\n"+m.items.joinToString("\n") { it.title+" "+it.desc } } }
    private fun run()=runBlocking { assertEquals(ReportFetch.Outcome.PHONE_SENT,ReportFetch.run(app,day,ReportFetch.TRIES.lastIndex)) }
    private fun coverage()=ReportCoverage.snapshot(SecureSettings(app).snapshot())!!

    @Test fun theAnalysedCallsGoAndNoPersonalOneDoes() {
        analyzed(0,kst(10),"자재 반입 날짜를 정했다. 다시 통화한다.","가나건설","견적서 회신 확인")
        analyzed(1,kst(11),"배선 도면을 받기로 했다.","다라전기","도면 받기 확인")
        // Found personal by its analysis.
        val personal=insert(2,kst(12));store().applyAnalysis(personal,ClaudeCallAnalysis("비밀하나 이야기를 했다.",emptyList(),null,"비밀둘",emptyList(),emptyList(),business=false))
        // A work-like summary of a number the user marked as personal.
        val marked=analyzed(3,kst(13),"비밀셋 약속을 했다.","비밀넷");store().run { rememberPersonal(record(marked)!!.counterpartKey!!) }
        // The day before, and a text message of yesterday.
        analyzed(4,kst(10,0,yesterday.minusDays(1)),"그제하나 이야기를 했다.","그제둘")
        store().insertMessage("sms:x:1",kst(9),"010-2000-3999","문자하나 내용")
        run()
        val all=words()
        assertTrue(all,all.contains("어제 통화 2건을 정리했어요"));assertTrue(all,all.contains("1. 다라전기: 배선 도면을 받기로 했다."))
        assertTrue(all,all.contains("2. 가나건설: 자재 반입 날짜를 정했다."));assertFalse("the first sentence only",all.contains("다시 통화한다"))
        listOf("비밀","그제","문자하나","2000","개인").forEach { assertFalse("$it in: $all",all.contains(it)) }
        assertTrue("the to-dos as bubbles, then the text",sent.first() is KakaoReport.Message.ListCard && sent.last() is KakaoReport.Message.Text)
        val c=coverage()
        assertEquals("phone",c.getString("source"));assertEquals(2,c.getInt("yesterdayCalls"));assertEquals(2,c.getInt("analyzed"));assertEquals(2,c.getInt("inReport"))
        assertEquals(0,c.getInt("pending"));assertFalse(c.getBoolean("toldPending"))
    }
    @Test fun callsWithoutAnAnalysisAreACountOnly() {
        insert(0,kst(10));insert(1,kst(11))
        // A recording whose text failed and is tried again by a later build: no record, nothing queued.
        IeumApplication.shutdown() // the app store closed first: two open copies of the sealed file would not see each other
        port().use { p ->
            p.execute("CREATE TABLE IF NOT EXISTS call_transcription_jobs(recording_id TEXT NOT NULL,source_version INTEGER NOT NULL,audio_sha TEXT NOT NULL,state TEXT NOT NULL,audio_ms INTEGER,reason TEXT,updated_ms INTEGER,permanent INTEGER NOT NULL DEFAULT 0,requeue_count INTEGER,PRIMARY KEY(recording_id,source_version,audio_sha))")
            p.execute("CREATE TABLE IF NOT EXISTS local_files(recording_id TEXT PRIMARY KEY,filename_time_candidate_ms INTEGER)")
            p.execute("INSERT INTO call_transcription_jobs(recording_id,source_version,audio_sha,state,audio_ms,reason,permanent,requeue_count) VALUES('rec5',1,'s','FAILED',60000,'STALLED',0,1)")
        }
        run()
        val all=words()
        assertTrue(all,all.contains("어제 통화 3건은 아직 정리하지 못했어요"));assertFalse(all,all.contains("정리했어요"))
        listOf("2000","견적서","60","10:00").forEach { assertFalse("$it in: $all",all.contains(it)) }
        val c=coverage()
        assertEquals(3,c.getInt("yesterdayCalls"));assertEquals(0,c.getInt("analyzed"));assertEquals(0,c.getInt("inReport"))
        assertEquals(3,c.getInt("pending"));assertTrue(c.getBoolean("toldPending"))
    }
}
