package kr.callbrief.pipeline

import android.app.Notification
import android.app.NotificationManager
import kotlinx.coroutines.runBlocking
import kr.callbrief.IeumApplication
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.report.ClientDraft
import kr.callbrief.pipeline.report.KakaoReport
import kr.callbrief.pipeline.report.ReportCoverage
import kr.callbrief.pipeline.report.ReportFetch
import kr.callbrief.pipeline.report.Weather
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDate

/** v7.1.2 (design 2-4): on the day of the client's meeting the morning notice tells of the draft: its words, the locked screen's, where a tap
 * goes, the wait for a draft on its way, and the one quiet notice more when the draft came after it. Made-up lines only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ClientNoticeTest:ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val manager get()=app.getSystemService(NotificationManager::class.java)!!
    private val day=LocalDate.of(2026,11,7)
    private fun at(h:Int,m:Int=0)=day.atTime(h,m).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
    private fun put(block:(JSONObject)->Unit)=SecureSettings(app).update(block)
    private fun settings()=SecureSettings(app).snapshot()
    private fun now(h:Int,m:Int=0) { val t=at(h,m);CallDigestKakao.clock={ t };KakaoReport.clock={ t };ReportFetch.clock={ t } }

    private class Sender(val fail:(KakaoReport.Message.Text)->String?={ null }):KakaoReport.Sender {
        val sent=mutableListOf<KakaoReport.Message>()
        override suspend fun uploadImage(png:ByteArray):String?="https://k.kakaocdn.net/img/1.png"
        override suspend fun send(message:KakaoReport.Message,imageUrl:String?):String? {
            if(message is KakaoReport.Message.Text) fail(message)?.let { return it }
            sent+=message;return null
        }
    }
    private fun report(at:String="10:00",lines:Int=5)=JSONObject().put("day",day.toString()).put("head",JSONObject().put("calls",0).put("todayChecks",0))
        .put("client",JSONObject().put("at",at).put("lines",JSONArray((1..lines).map { JSONObject().put("text","외벽 색판을 다시 시공합니다.") })))
    /** The report with the draft is on the phone; [error] and [texts] as its sending left them (null: nothing noted). */
    private fun drafted(texts:Int=2,error:String?="",at:String="10:00") = put { o ->
        o.put(ReportFetch.REPORT_BODY,report(at).toString())
        if(error!=null) o.put(ClientDraft.LAST,JSONObject().put("day",day.toString()).put("texts",texts).put("error",error).put("drop","").toString()) }
    private fun went()=put { it.put(PipelineSettingsKeys.KAKAO_LAST_SENT_MS,at(5,31)) }
    private fun posted():Notification?=shadowOf(manager).allNotifications.filter { it.channelId==CallDigestWork.CHANNEL }.let { assertTrue(it.size<=1);it.firstOrNull() }
    private fun title(n:Notification)=n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun text(n:Notification)=n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    private fun big(n:Notification)=n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().replace('\u00A0',' ').lines()
    private fun locked(n:Notification)=n.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun opens(n:Notification)=shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_SCREEN)
    private fun quiet(n:Notification)=n.group==CallDigestNotifier.QUIET_GROUP
    private val message=CallDigestText.Message("견적서 보내기","도면 받기, 어제 요청",listOf("견적서 보내기, 어제 요청","도면 받기, 어제 요청"),listOf("견적서 보내기","도면 받기"))

    @Before fun setup() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        KakaoReport.appKey={ "abc123" };KakaoReport.pause={};KakaoReport.coverageOf={ _,_,_ -> null };KakaoReport.senderFactory={ Sender() }
        Weather.sourceFactory={ object:Weather.Source { override fun get(url:String)=Weather.Response(503,null) } }
        CallDigestKakao.sending={ false };now(6);put { it.put(PipelineSettingsKeys.KAKAO_LINKED,true) }
    }
    @After fun reset() {
        KakaoReport.appKey={ kr.callbrief.BuildConfig.KAKAO_APP_KEY };KakaoReport.pause={ kotlinx.coroutines.delay(it) };KakaoReport.coverageOf=null;KakaoReport.senderFactory=null
        KakaoReport.clock={ System.currentTimeMillis() };ReportFetch.clock={ System.currentTimeMillis() };CallDigestKakao.clock={ System.currentTimeMillis() }
        Weather.sourceFactory=null;ReportFetch.sourceFactory=null;CallDigestKakao.sending=null
        manager.cancelAll();IeumApplication.shutdown()
    }

    // ---- the 06:00 notice --------------------------------------------------------------------------------------------
    @Test fun aDraftThatWentLeadsTheNoticeAndATapOpensHome() {
        drafted();went()
        assertTrue(CallDigestKakao.postMorning(app,message,waitForSend=true))
        val n=posted()!!
        assertEquals("10:00 회의 초안 5줄",title(n));assertTrue(title(n).length<=CallDigestText.TITLE_ROOM)
        assertEquals(CallDigestKakao.DRAFT_BOTH,text(n))
        assertEquals(listOf(CallDigestKakao.DRAFT_BOTH,CallDigestKakao.SENT_LINE)+message.lines,big(n))
        assertEquals("오늘 회의 초안이 있어요",locked(n));assertEquals("HOME",opens(n));assertTrue("as quiet as any morning whose report went",quiet(n))
        assertEquals("told",day.toString(),settings().getString(ClientDraft.NOTICE_DAY))
    }
    @Test fun itNeverSaysADraftWentThatDidNot() {
        went()
        for((texts,error) in listOf(0 to ClientDraft.CUT_OFF,1 to ClientDraft.CUT_OFF,1 to "",0 to ClientDraft.LATE,1 to "SEND_API_X",0 to null)) {
            put { it.remove(ClientDraft.LAST) };drafted(texts,error)
            assertTrue(CallDigestKakao.postMorning(app,message,waitForSend=true))
            assertEquals("$texts $error",CallDigestKakao.DRAFT_HOME,text(posted()!!));assertEquals("HOME",opens(posted()!!))
        }
        // Yesterday's went, today's is not noted.
        put { it.put(ClientDraft.LAST,JSONObject().put("day",day.minusDays(1).toString()).put("texts",2).put("error","").toString()) }
        assertTrue(CallDigestKakao.postMorning(app,message));assertEquals(CallDigestKakao.DRAFT_HOME,text(posted()!!))
    }
    @Test fun withoutADraftTheNoticeIsAsBefore() {
        went()
        fun same(why:String) { assertTrue(CallDigestKakao.postMorning(app,message,waitForSend=true));val n=posted()!!
            assertEquals(why,"견적서 보내기",title(n));assertEquals(why,CallDigestKakao.SENT_LINE,text(n));assertEquals(why,listOf(CallDigestKakao.SENT_LINE)+message.lines,big(n))
            assertEquals(why,"오늘 챙길 일이 있어요",locked(n));assertEquals(why,"TASKS",opens(n));assertFalse(why,settings().has(ClientDraft.NOTICE_DAY)) }
        same("no draft")
        drafted();put { it.put(ClientDraft.SWITCH,ClientDraft.OFF) };same("switched off")
        put { it.remove(ClientDraft.SWITCH) };now(10);same("the meeting has begun")
    }
    @Test fun itsSoundIsTheOneOfAnyOtherMorning() {
        drafted(error=null)
        assertTrue(CallDigestKakao.postMorning(app,message));assertFalse("nothing went over KakaoTalk",quiet(posted()!!));assertFalse(CallDigestKakao.SENT_LINE in big(posted()!!))
        went();assertTrue(CallDigestKakao.postMorning(app,CallDigestText.withLate(message,2)));assertFalse("calls summed up late",quiet(posted()!!))
        assertTrue(CallDigestKakao.postMorning(app,message));assertTrue(quiet(posted()!!))
    }
    /** The "new" morning's own word on its sound ([CallDigestText.Message.loud]) holds on the day of a draft, whether KakaoTalk went or not. */
    @Test fun theNewMorningKeepsItsOwnSound() {
        drafted(error=null)
        assertTrue(CallDigestKakao.postMorning(app,message.copy(loud=false)));assertEquals("10:00 회의 초안 5줄",title(posted()!!));assertTrue("nothing went, still quiet",quiet(posted()!!))
        manager.cancelAll();drafted();went()
        assertTrue(CallDigestKakao.postMorning(app,message.copy(loud=true)));assertEquals("10:00 회의 초안 5줄",title(posted()!!));assertFalse("it went, still with its sound",quiet(posted()!!))
    }
    @Test fun aMorningWithNothingToDoStillSaysSoBelow() {
        val d=ClientDraft.Draft("",listOf("시공합니다.","검사합니다."))
        val m=CallDigestKakao.withDraft(CallDigestText.morning(emptyList(),day),d,inKakao=true,sent=true)
        assertEquals("오늘 회의 초안 2줄",m.title);assertEquals(listOf(CallDigestKakao.DRAFT_BOTH,CallDigestKakao.SENT_LINE,CallDigestText.NOTHING_TITLE),m.lines)
        // What to do stays bold in its own line, however many lines came in above it.
        val s=CallDigestKakao.withDraft(message,d,inKakao=false,sent=true).big() as android.text.Spanned
        assertEquals(message.names,s.getSpans(0,s.length,android.text.style.StyleSpan::class.java).sortedBy(s::getSpanStart).map { s.substring(s.getSpanStart(it),s.getSpanEnd(it)) })
    }
    /** "Sent" is noted before the draft goes ([KakaoReport.send]): in between the notice waits, though the report is covered already. */
    @Test fun itWaitsForADraftOnItsWay() {
        var seen:Pair<Boolean,Boolean>?=null
        KakaoReport.senderFactory={ Sender { t -> if(t.link==KakaoReport.HOME_LINK && seen==null) seen=CallDigestKakao.covered(app) to ClientDraft.onItsWay(settings(),day);null } }
        put { it.put(ReportFetch.REPORT_BODY,report().toString()) }
        assertNull(runBlocking { KakaoReport.send(app,report(),KakaoReport.SOURCE_ROUTINE) })
        assertEquals("covered while the draft is still on its way",true to true,seen);assertTrue(ClientDraft.inKakao(settings(),day))
        // The same moment, seen by the notice: it reads the draft's state after the wait.
        drafted(0,ClientDraft.CUT_OFF);var polls=0
        CallDigestKakao.sending={ polls++;if(polls>=2) { drafted(2,"");false } else true }
        assertTrue(CallDigestKakao.postMorning(app,message,waitForSend=true))
        assertEquals(2,polls);assertEquals(CallDigestKakao.DRAFT_BOTH,text(posted()!!))
    }

    // ---- a draft that came after it ----------------------------------------------------------------------------------
    /** 06:00: the phone's own report went ([short]: with few of yesterday's calls), and the notice when [told]. */
    private fun phoneMorning(at:String="10:00",told:Boolean=true,short:Boolean=false) {
        put { it.put(PipelineSettingsKeys.REPORT_DAY,day.toString()).put(PipelineSettingsKeys.REPORT_SOURCE,KakaoReport.SOURCE_PHONE)
            if(told) it.put(PipelineSettingsKeys.LAST_DIGEST_MS,at(6,1))
            if(short) ReportCoverage.note(it,day,CallRecordStore.DayCoverage(30,1,29,0,0),1,KakaoReport.SOURCE_PHONE,at(6),true) }
        val body=report(at).toString()
        ReportFetch.sourceFactory={ object:ReportFetch.Source { override fun get(path:String,etag:String?)=ReportFetch.Response(200,body,"\"l\"") } }
    }
    private fun late()=runBlocking { ReportFetch.late(app) }
    @Test fun aDraftThatCameLateIsToldOnceWithoutASound() {
        phoneMorning();now(7,48);assertTrue(late())
        val n=posted()!!
        assertEquals("10:00 회의 초안 5줄",title(n));assertEquals(CallDigestKakao.DRAFT_BOTH,text(n));assertTrue(quiet(n));assertEquals("HOME",opens(n))
        assertTrue(CallDigestText.NOTHING_TITLE in big(n))
        manager.cancelAll();put { it.put(PipelineSettingsKeys.LAST_DIGEST_MS,at(6,1)) }
        assertFalse("once a day",CallDigestKakao.draftCame(app));assertNull(posted())
    }
    /** No network at 06:00: the notice went first, and the morning's own try (not [ReportFetch.late]) brings the report and its draft. */
    @Test fun aTryThatRanAfterTheNoticeTellsOfItsDraft() {
        phoneMorning();put { it.remove(PipelineSettingsKeys.REPORT_DAY);it.remove(PipelineSettingsKeys.REPORT_SOURCE) };now(6,40)
        KakaoReport.senderFactory={ Sender { "SEND_API_X" } }
        assertEquals(ReportFetch.Outcome.RETRY_LATER,runBlocking { ReportFetch.run(app,day,1) });assertNull("the next try will tell it",posted())
        KakaoReport.senderFactory={ Sender() }
        assertEquals(ReportFetch.Outcome.SENT,runBlocking { ReportFetch.run(app,day,3) })
        val n=posted()!!
        assertEquals("10:00 회의 초안 5줄",title(n));assertEquals(CallDigestKakao.DRAFT_BOTH,text(n));assertTrue(quiet(n));assertEquals("HOME",opens(n))
    }
    @Test fun afterNineItStandsOnHomeAndTheNoticeSaysSo() {
        phoneMorning();now(9,20);assertTrue(late())
        assertEquals(CallDigestKakao.DRAFT_HOME,text(posted()!!));assertTrue(quiet(posted()!!))
    }
    @Test fun whenALateDraftIsNotTold() {
        phoneMorning(told=false);now(7,48);assertTrue(late());assertNull("the 06:00 notice will tell it",posted())
        put { it.put(PipelineSettingsKeys.LAST_DIGEST_MS,at(0,30)) };assertFalse("an evening report after midnight",CallDigestKakao.draftCame(app))
        put { it.put(PipelineSettingsKeys.LAST_DIGEST_MS,at(6,1)) }
        now(10);assertFalse("the meeting has begun",CallDigestKakao.draftCame(app))
        drafted(at="");now(9);assertFalse("no time: until 09:00",CallDigestKakao.draftCame(app))
        now(8,59);put { it.put(ClientDraft.NOTICE_DAY,day.toString()) };assertFalse("the 06:00 notice told it",CallDigestKakao.draftCame(app));assertNull(posted())
        put { it.remove(ClientDraft.NOTICE_DAY) };assertTrue(CallDigestKakao.draftCame(app));assertEquals("오늘 회의 초안 5줄",title(posted()!!))
    }
    @Test fun aLateReportThatDidNotGoTellsNothingYet() {
        KakaoReport.senderFactory={ Sender { "SEND_API_X" } }
        phoneMorning(short=true);now(7,48);assertTrue(late());assertNull(posted())
        KakaoReport.senderFactory={ Sender() }
        now(8,3);assertTrue(late());assertEquals(CallDigestKakao.DRAFT_BOTH,text(posted()!!))
    }
}
