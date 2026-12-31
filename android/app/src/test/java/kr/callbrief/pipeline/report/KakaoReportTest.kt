package kr.callbrief.pipeline.report

import android.content.Context
import android.graphics.BitmapFactory
import kotlinx.coroutines.runBlocking
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.CallRecord
import kr.callbrief.pipeline.CallRecordStore
import kr.callbrief.pipeline.ClaudeCallAnalysis
import kr.callbrief.pipeline.ClaudeCallAnalyzerTest
import kr.callbrief.pipeline.OpenItem
import kr.callbrief.pipeline.PhoneStatus
import kr.callbrief.pipeline.PipelineSettingsKeys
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
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/** v3.5 r15-1 (DESIGN_V5 2.1-5): compose (six fixed cases), every text 200 characters at most, the picture's height and
 * words, no phone number anywhere, the upload failing (four texts), one day sent once, 404 to the retries to the phone
 * report, a token error taking the link down, and the heartbeat's kakao/report keys. The Kakao SDK is never called: a fake
 * [KakaoReport.Sender] stands in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KakaoReportTest:ProtectedTextHostTestBase() {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val day=LocalDate.of(2026,11,7)
    private val at530=ReportFetch.target(day).toEpochMilli()
    private val minute=60_000L
    private val phone=Regex("01[016789][- ]?\\d{3,4}[- ]?\\d{4}|0(2|[3-6]\\d)[- ]?\\d{3,4}[- ]?\\d{4}")

    /** Records every message; [failUpload], [failFeed], [failText] (how many text sends fail) and [error] shape the answers. */
    private class FakeSender(val failUpload:Boolean=false,val failFeed:Boolean=false,var failText:Int=0,val error:String="SEND_API_InternalError"):KakaoReport.Sender {
        val sent=mutableListOf<KakaoReport.Message>();var uploads=0;var tries=0
        override suspend fun uploadImage(png:ByteArray):String? { uploads++;return if(failUpload) null else "https://k.kakaocdn.net/img/1.png" }
        override suspend fun send(message:KakaoReport.Message,imageUrl:String?):String? {
            tries++
            if(message is KakaoReport.Message.Feed) { if(failFeed) return error;assertNotNull(imageUrl);sent+=message;return null }
            if(failText>0) { failText--;return error }
            sent+=message;return null
        }
    }
    private var fake=FakeSender()

    @Before fun setup() {
        KakaoReport.appKey={ "abc123" };KakaoReport.pause={};KakaoReport.clock={ at530 };ReportFetch.clock={ at530 }
        KakaoReport.senderFactory={ fake }
        KakaoReport.coverageOf={ _,_,_ -> null } // the report's own count unless a test sets one
        ReportFetch.scheduler={ _,p -> plans+=p }
        // v4.5 r26-1: the morning's forecast never reaches the network in a test (here: no answer, the report goes without it).
        Weather.sourceFactory={ object:Weather.Source { override fun get(url:String)=Weather.Response(503,null) } }
        link(true)
        // The tests below this line were written for the picture report (v3.5 to v3.6); the chat report's own tests turn it off.
        SecureSettings(app).update { it.put(KakaoReport.PICTURE,true) }
    }
    @After fun reset() {
        KakaoReport.appKey={ kr.callbrief.BuildConfig.KAKAO_APP_KEY };KakaoReport.pause={ kotlinx.coroutines.delay(it) }
        KakaoReport.clock={ System.currentTimeMillis() };ReportFetch.clock={ System.currentTimeMillis() }
        KakaoReport.senderFactory=null;ReportFetch.sourceFactory=null;ReportFetch.scheduler=null;KakaoReport.linker=null;KakaoReport.coverageOf=null
        Weather.sourceFactory=null
        KakaoReport.listTemplateId={ kr.callbrief.BuildConfig.KAKAO_LIST_TEMPLATE_ID };KakaoReport.webBase={ kr.callbrief.BuildConfig.KAKAO_WEB_BASE }
        KakaoReport.tagPng=realTagPng
    }
    private val realTagPng=KakaoReport.tagPng
    private val plans=mutableListOf<ReportFetch.Plan>()
    private fun link(on:Boolean)=SecureSettings(app).update { it.put(PipelineSettingsKeys.KAKAO_LINKED,on) }
    private fun settings()=SecureSettings(app).snapshot()

    // ---- report fixtures ----
    private fun y(who:String,what:String)=JSONObject().put("who",who).put("what",what)
    private fun t(what:String,who:String,since:String="어제 요청",status:String="")=JSONObject().put("id","t_$what").put("what",what).put("who",who)
        .put("since",since).put("status",status).put("check",false)
    private fun report(yesterday:List<JSONObject> =emptyList(),today:List<JSONObject> =emptyList(),inProgress:List<String> =emptyList(),
                       check:List<Pair<String,String>> =emptyList(),calls:Int=yesterday.size)=JSONObject().put("day",day.toString())
        .put("generatedMs",at530-40*minute).put("tidyRev",12)
        .put("head",JSONObject().put("calls",calls).put("newChecks",3).put("todayChecks",today.size).put("issues",inProgress.size))
        .put("yesterday",JSONArray(yesterday)).put("today",JSONArray(today))
        .put("inProgress",JSONArray(inProgress.map { JSONObject().put("what",it) }))
        .put("check",JSONArray(check.map { (w,who) -> JSONObject().put("what",w).put("who",who) }))
    private val one=report(listOf(y("△△철강 김민수 대표","철근 단가 재협의, 견적서 금요일까지 보내기로")),listOf(t("견적서 보내기","△△철강")))
    private fun eight()=report((1..8).map { y("업체$it 담당자","자재 입고 일정 확인하고 검수 입회 요청, 금요일 오전 10시 현장 도착 예정") },
        (1..8).map { t("체크할 일 $it 서류 정리해서 보내기","본사 박과장","${it}일 전 요청",if(it%2==0) "메일 발송 확인 완료" else "") },
        listOf("철근 단가 재견적: 업체 회신 대기, 금요일 계약 예정","타설 일정 조정"),listOf("13층/30층 중 어느 쪽인지" to "△△철강"))
    private fun texts(c:KakaoReport.Composed)=listOfNotNull(c.todayText)+c.fallback
    private fun assertFits(c:KakaoReport.Composed) {
        for(m in texts(c)) {
            assertTrue("over 200: ${m.text.length}",KakaoReport.length(m.text)<=KakaoReport.LIMIT)
            assertFalse("phone number in ${m.text}",phone.containsMatchIn(m.text))
            assertFalse(m.text.contains('·'));assertFalse(m.text.contains('…'))
        }
        c.feed?.let { assertFalse(phone.containsMatchIn(it.title+it.body));assertTrue(KakaoReport.length(it.title)<=40) }
    }

    // ---- compose: the six fixed cases (0건, 1건, 8건, 넘침 "외 n건", 확인 필요, 폴백) ----
    @Test fun composeNoCalls() {
        val c=KakaoReport.compose(report(calls=0))
        assertFits(c)
        assertNotNull(c.feed);assertNull("nothing to check: no second text",c.todayText)
        assertEquals("one fallback text only",1,c.fallback.size)
        assertTrue(c.fallback[0].text.startsWith("[이음 아침 보고] 11/7(토)"))
        assertTrue(c.fallback[0].text.contains("어제 정리한 통화가 없어요"));assertTrue(c.fallback[0].text.contains("어제 업무 통화 없음"))
        assertEquals("[이음 아침 보고] 11/7(토)",c.feed!!.title);assertEquals("어제 정리한 통화가 없어요\n새 체크 3개, 오늘 챙길 일 0개",c.feed!!.body)
    }
    @Test fun composeOneCall() {
        val c=KakaoReport.compose(one)
        assertFits(c)
        assertEquals("[오늘 챙길 일] 11/7(토)\n1. 견적서 보내기 (△△철강, 어제 요청)",c.todayText!!.text)
        assertEquals(KakaoReport.TASKS_LINK,c.todayText!!.link)
        assertEquals(2,c.fallback.size)
        assertEquals("[이음 아침 보고] 11/7(토)\n어제 통화 1건을 정리했어요\n새 체크 3개, 오늘 챙길 일 1개\n어제 정리\n1. △△철강 김민수 대표: 철근 단가 재협의, 견적서 금요일까지 보내기로",c.fallback[0].text)
        // The calls button opens yesterday's calls.
        val dayMs=LocalDate.of(2026,11,6).atStartOfDay(CallRecordStore.KST).toInstant().toEpochMilli()
        assertEquals("screen=calls&dayMs=$dayMs",c.fallback[0].link);assertEquals(c.fallback[0].link,c.feed!!.link)
    }
    @Test fun composeEightCallsSplitsIntoFourTextsWithMore() {
        val c=KakaoReport.compose(eight())
        assertFits(c)
        assertEquals("① ② ③ ④",4,c.fallback.size)
        assertTrue(c.fallback[1].text.startsWith("[어제 정리 계속]"))
        assertTrue(c.fallback[2].text.startsWith("[오늘 챙길 일]"));assertTrue(c.fallback[3].text.startsWith("[진행 중과 확인 필요]"))
        assertTrue(c.fallback[3].text.contains("확인 필요: 13층/30층 중 어느 쪽인지 (△△철강)"))
        // 8 long lines do not fit in ① and ②: what is left is told as "외 n건", and nothing is lost from the count.
        val shown=c.fallback.take(2).sumOf { m -> m.text.lines().count { Regex("^\\d+\\. ").containsMatchIn(it) } }
        val more=c.fallback[1].text.lines().last().let { Regex("^외 (\\d+)건$").find(it)?.groupValues?.get(1)?.toInt() ?: 0 }
        assertEquals(8,shown+more)
    }
    @Test fun composeTodayTextIsTopFourAndTellsTheRest() {
        val c=KakaoReport.compose(eight())
        val lines=c.todayText!!.text.lines()
        assertEquals("[오늘 챙길 일] 11/7(토)",lines.first())
        assertTrue(lines.any { it.startsWith("1. 체크할 일 1") })
        assertFalse(lines.any { it.startsWith("5. ") })
        assertTrue("4 left out at least",Regex("^외 (\\d+)건$").find(lines.last())!!.groupValues[1].toInt()>=4)
        assertTrue(lines.any { it.contains("메일 발송 확인 완료") })
    }
    @Test fun composeCheckAndNumbersMasked() {
        val r=report(listOf(y("○○전기 010-1234-5678","배선 자재 내일 입고, 02-123-4567로 연락 달라고 함")),
            listOf(t("견적서 보내기 kim@steel.co.kr","△△철강","오늘 요청","확인 필요")),check=listOf("13층/30층 중 어느 쪽인지" to "031 123 4567"))
        val c=KakaoReport.compose(r)
        assertFits(c)
        val all=texts(c).joinToString("\n") { it.text }
        assertTrue(all.contains("[번호]"));assertFalse(all.contains("1234"));assertFalse(all.contains("@steel"))
        assertTrue(all.contains("확인 필요: 13층/30층 중 어느 쪽인지"))
        val drawn=KakaoReport.renderFull(r).lines.joinToString("\n") { it.text }
        assertFalse(phone.containsMatchIn(drawn));assertTrue(drawn.contains("확인 필요"))
    }
    @Test fun composePhoneFallbackIsOneText() {
        val open=(1..6).map { OpenItem("i$it","서류 $it 보내기","","open",1,"",null,"업체$it",at530-it*86_400_000L) }
        val r=ReportFetch.phoneReport(day,open)
        val c=KakaoReport.compose(r,phoneFallback=true)
        assertFits(c)
        assertNull(c.feed);assertTrue(c.fallback.isEmpty())
        val lines=c.todayText!!.text.lines()
        assertEquals("[이음 아침 보고] 11/7(토) (새벽 정리 없이 폰에서 만든 보고)",lines[0])
        assertEquals("오늘 챙길 일 6개",lines[1])
        assertEquals("1. 서류 1 보내기 (업체1, 어제 요청)",lines[2])
        assertEquals("외 2건",lines.last())
        assertEquals(4,lines.count { Regex("^\\d\\. ").containsMatchIn(it) })
    }
    @Test fun aVeryLongLineIsCutNotDropped() {
        val r=report(listOf(y("업체","가".repeat(300))),listOf(t("나".repeat(300),"본사")))
        val c=KakaoReport.compose(r)
        assertFits(c)
        assertTrue(c.todayText!!.text.contains("1. 나"))
        assertTrue(c.fallback[0].text.contains("1. 업체: 가"))
    }

    // ---- render ----
    @Test fun renderIsTallWideAndReadable() {
        val r=KakaoReport.renderFull(eight(),app)
        val b=BitmapFactory.decodeByteArray(r.png,0,r.png.size)
        assertEquals(1080,b.width);assertEquals(r.height,b.height)
        assertTrue(b.height<=KakaoReport.MAX_HEIGHT);assertTrue(r.png.size<=KakaoReport.MAX_PNG)
        assertTrue(KakaoReport.BODY_SP>=20f)
        val words=r.lines.map { it.text }
        assertEquals("11/7(토) 아침 보고",words[0])
        listOf("어제 정리","오늘 챙길 일","진행 중","확인 필요").forEach { assertTrue(it,words.contains(it)) }
        assertTrue(words.any { it.startsWith("1. 업체1 담당자: ") })
        // Deterministic: the same lines and size each time.
        val again=KakaoReport.renderFull(eight(),app)
        assertEquals(r.lines,again.lines);assertEquals(r.height,again.height)
    }
    @Test fun renderShrinksSectionsToFitAndTellsTheRest() {
        val big=report((1..8).map { y("업체$it 담당자 이름이 꽤 긴 사람","가나다라마바사 ".repeat(9)) },(1..8).map { t("라마바사 ".repeat(12),"본사 박과장") },
            listOf("가".repeat(60),"나".repeat(60),"다".repeat(60)),listOf("라".repeat(50) to "업체","마".repeat(50) to "업체","바".repeat(50) to "업체"))
        val r=KakaoReport.renderFull(big,app)
        assertTrue(r.height<=KakaoReport.MAX_HEIGHT)
        assertTrue(r.lines.any { it.kind==KakaoReport.Kind.NOTE && Regex("^외 \\d+건$").matches(it.text) })
        assertTrue(r.lines.count { it.kind==KakaoReport.Kind.ITEM }>=4)
    }
    @Test fun renderZeroCalls() {
        val r=KakaoReport.renderFull(report(calls=0),app)
        assertTrue(r.lines.any { it.text=="어제 업무 통화 없음" });assertTrue(r.lines.any { it.text=="새로 챙길 일 없음" })
        assertTrue(r.height in 300..1200)
    }

    // ---- send ----
    @Test fun sendsFeedThenTextAndCounts() = runBlocking {
        assertNull(KakaoReport.send(app,eight(),KakaoReport.SOURCE_ROUTINE))
        assertEquals(1,fake.uploads)
        assertEquals(2,fake.sent.size);assertTrue(fake.sent[0] is KakaoReport.Message.Feed);assertTrue(fake.sent[1] is KakaoReport.Message.Text)
        val s=settings()
        assertEquals(day.toString(),s.getString(PipelineSettingsKeys.REPORT_DAY));assertEquals("routine",s.getString(PipelineSettingsKeys.REPORT_SOURCE))
        assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT));assertEquals(at530,s.getLong(PipelineSettingsKeys.KAKAO_LAST_SENT_MS))
        assertTrue(KakaoReport.sentToday(app,at530+minute))
        assertFalse(KakaoReport.sentToday(app,at530+86_400_000L))
    }
    @Test fun sameDayIsNeverSentTwice() = runBlocking {
        assertNull(KakaoReport.send(app,one,KakaoReport.SOURCE_ROUTINE))
        val n=fake.sent.size
        assertEquals(KakaoReport.ALREADY_SENT,KakaoReport.send(app,one,KakaoReport.SOURCE_ROUTINE))
        assertEquals(n,fake.sent.size);assertEquals(1L,settings().getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT))
    }
    /** r15-4 (M1): [지금 보내 보기] is a test send: once a day by its own key, and the 05:30 report, its counters and the
     * morning notice's "sent today" stay untouched. */
    @Test fun aTestSendLeavesTheMorningReportAlone() = runBlocking {
        val before=settings()
        assertNull(KakaoReport.sendNow(app))
        assertTrue(fake.sent.isNotEmpty())
        val s=settings()
        assertFalse(s.has(PipelineSettingsKeys.REPORT_DAY));assertFalse(s.has(PipelineSettingsKeys.KAKAO_LAST_SENT_MS))
        assertEquals(before.optLong(PipelineSettingsKeys.KAKAO_SENT_COUNT,0),s.optLong(PipelineSettingsKeys.KAKAO_SENT_COUNT,0))
        assertEquals(day.toString(),s.getString(KakaoReport.TEST_SENT_DAY))
        assertFalse("the app notice is not covered by a test",KakaoReport.sentToday(app,at530))
        // Once a day.
        val n=fake.sent.size
        assertEquals(KakaoReport.ALREADY_SENT,KakaoReport.sendNow(app));assertEquals(n,fake.sent.size)
        // The 05:30 report still goes in full that day.
        assertNull(KakaoReport.send(app,one,KakaoReport.SOURCE_ROUTINE))
        assertTrue(KakaoReport.sentToday(app,at530+minute));assertEquals(1L,settings().getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT))
        // The next day the test button works again.
        KakaoReport.clock={ at530+86_400_000L }
        assertNull(KakaoReport.sendNow(app))
    }
    @Test fun aTestSendWithADeadTokenTakesTheLinkDown() = runBlocking {
        fake=FakeSender(failFeed=true,failText=9,error="TOKEN_INVALID")
        assertEquals("TOKEN_INVALID",KakaoReport.sendNow(app))
        val s=settings()
        assertFalse(s.getBoolean(PipelineSettingsKeys.KAKAO_LINKED));assertFalse(s.has(KakaoReport.TEST_SENT_DAY))
        assertFalse(s.has(PipelineSettingsKeys.KAKAO_FAILED_COUNT))
        assertEquals(KakaoReport.Link.BROKEN,KakaoReport.linkState(app))
    }
    /** r15-4 (L5): a cancelled try (the work stopped) is not swallowed as FAILED, and queues nothing. */
    @Test fun aCancelledTryIsCancelledNotFailed() {
        ReportFetch.sourceFactory={ object:ReportFetch.Source {
            override fun get(path:String,etag:String?):ReportFetch.Response = throw kotlinx.coroutines.CancellationException("stopped") } }
        plans.clear()
        try { runBlocking { ReportFetch.run(app,day,0) };fail("expected the cancellation") } catch(_:kotlinx.coroutines.CancellationException) {}
        assertTrue(plans.isEmpty())
    }
    @Test fun aHeartbeatTellsTheSwitch() {
        assertTrue(PhoneStatus.v35(settings()).kakaoOn)
        SecureSettings(app).update { it.put(PipelineSettingsKeys.MORNING_KAKAO,false) }
        val o=PhoneStatus.build(PhoneStatus.Input(1_000L,"v3.5",1050,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(settings())))
        assertFalse(o.getJSONObject("kakao").getBoolean("on"))
    }
    @Test fun uploadFailureSendsTheFourTexts() = runBlocking {
        fake=FakeSender(failUpload=true)
        assertNull(KakaoReport.send(app,eight(),KakaoReport.SOURCE_ROUTINE))
        assertEquals(4,fake.sent.size);assertTrue(fake.sent.all { it is KakaoReport.Message.Text })
        assertTrue(fake.sent.all { KakaoReport.length((it as KakaoReport.Message.Text).text)<=200 })
        assertEquals(1L,settings().getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT))
    }
    @Test fun feedFailureFallsBackAndAFailedTextIsTriedOnceMore() = runBlocking {
        fake=FakeSender(failFeed=true,failText=1)
        assertNull(KakaoReport.send(app,eight(),KakaoReport.SOURCE_ROUTINE))
        assertEquals(4,fake.sent.size)
        assertEquals("feed + 4 texts + 1 retry",6,fake.tries)
    }
    @Test fun aTextFailingTwiceIsCountedAsFailed() = runBlocking {
        fake=FakeSender(failUpload=true,failText=2)
        assertEquals("SEND_API_InternalError",KakaoReport.send(app,eight(),KakaoReport.SOURCE_ROUTINE))
        assertEquals("the other three still go",3,fake.sent.size)
        val s=settings()
        assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_FAILED_COUNT));assertEquals("SEND_API_InternalError",s.getString(PipelineSettingsKeys.KAKAO_LAST_ERROR))
        assertFalse(KakaoReport.sentToday(app,at530));assertEquals("some went: the day is not sent again",day.toString(),s.getString(PipelineSettingsKeys.REPORT_DAY))
        assertTrue(s.getBoolean(PipelineSettingsKeys.KAKAO_LINKED))
    }
    @Test fun tokenFailureTakesTheLinkDown() = runBlocking {
        fake=FakeSender(failFeed=true,error="TOKEN_INVALID")
        assertEquals("TOKEN_INVALID",KakaoReport.send(app,eight(),KakaoReport.SOURCE_ROUTINE))
        assertTrue("no fallback on a dead token",fake.sent.isEmpty())
        val s=settings()
        assertFalse(s.getBoolean(PipelineSettingsKeys.KAKAO_LINKED));assertFalse(s.has(PipelineSettingsKeys.REPORT_DAY))
        assertEquals(KakaoReport.Link.BROKEN,KakaoReport.linkState(app))
        assertEquals(KakaoReport.NOT_LINKED,KakaoReport.send(app,eight(),KakaoReport.SOURCE_ROUTINE))
    }
    @Test fun linkStatesAndLogin() = runBlocking {
        assertEquals(KakaoReport.Link.LINKED,KakaoReport.linkState(app))
        KakaoReport.linker={ null };link(false)
        assertEquals(KakaoReport.Link.NOT_LINKED,KakaoReport.linkState(app))
        assertNull(KakaoReport.link(app));assertEquals(KakaoReport.Link.LINKED,KakaoReport.linkState(app))
        KakaoReport.linker={ "CANCELLED" };link(false)
        assertEquals("CANCELLED",KakaoReport.link(app));assertEquals(KakaoReport.Link.NOT_LINKED,KakaoReport.linkState(app))
        KakaoReport.linker={ "LOGIN_AUTH_Misconfigured" }
        assertEquals("LOGIN_AUTH_Misconfigured",KakaoReport.link(app))
        assertEquals(KakaoReport.Link.NOT_LINKED,KakaoReport.linkState(app))
        assertEquals("LINK_LOGIN_AUTH_Misconfigured",settings().getString(PipelineSettingsKeys.KAKAO_LAST_ERROR))
        KakaoReport.linker={ "TOKEN_NOTREGISTEREDUSER" };KakaoReport.link(app)
        assertEquals(KakaoReport.Link.NOT_LINKED,KakaoReport.linkState(app))
        KakaoReport.appKey={ "" }
        assertFalse(KakaoReport.available());assertEquals(KakaoReport.Link.UNAVAILABLE,KakaoReport.linkState(app))
        assertEquals(KakaoReport.UNAVAILABLE,KakaoReport.send(app,one,KakaoReport.SOURCE_ROUTINE))
    }

    // ---- ReportFetch: 05:30, 404 → 05:35, 05:45, 06:00 → the phone's report ----
    private class Inbox(var answer:(String,String?)->ReportFetch.Response):ReportFetch.Source {
        val asked=mutableListOf<Pair<String,String?>>()
        override fun get(path:String,etag:String?):ReportFetch.Response { asked+=path to etag;return answer(path,etag) }
    }
    @Test fun fetchedReportIsSentAndTheETagKept() = runBlocking {
        val inbox=Inbox { _,etag -> if(etag=="\"e1\"") ReportFetch.Response(304,null,"\"e1\"") else ReportFetch.Response(200,eight().toString(),"\"e1\"") }
        ReportFetch.sourceFactory={ inbox }
        assertEquals(ReportFetch.Outcome.SENT,ReportFetch.run(app,day,0))
        assertEquals("report/2026-11-07.json" to null,inbox.asked[0])
        assertEquals(2,fake.sent.size)
        assertEquals("tomorrow's 05:30",ReportFetch.plan(day.plusDays(1),0),plans.last())
        // A second read asks with the ETag and takes the kept copy on 304.
        assertTrue(ReportFetch.fetch(app,day) is ReportFetch.Fetch.Found);assertEquals("\"e1\"",inbox.asked.last().second)
        assertNotNull(ReportFetch.today(app,day))
    }
    @Test fun missingReportRetriesThenSendsThePhoneReport() = runBlocking {
        ReportFetch.sourceFactory={ Inbox { _,_ -> ReportFetch.Response(404,null,null) } }
        for(attempt in 0..2) {
            ReportFetch.clock={ ReportFetch.plan(day,attempt).atMs }
            assertEquals(ReportFetch.Outcome.RETRY_LATER,ReportFetch.run(app,day,attempt))
            assertEquals(ReportFetch.plan(day,attempt+1),plans.last())
        }
        assertEquals(listOf(0L,5L,15L,30L),(0..3).map { (ReportFetch.plan(day,it).atMs-at530)/minute })
        assertTrue(fake.sent.isEmpty())
        ReportFetch.clock={ ReportFetch.plan(day,3).atMs };KakaoReport.clock={ ReportFetch.plan(day,3).atMs }
        assertEquals(ReportFetch.Outcome.PHONE_SENT,ReportFetch.run(app,day,3))
        assertEquals(1,fake.sent.size)
        assertTrue((fake.sent[0] as KakaoReport.Message.Text).text.contains("새벽 정리 없이 폰에서 만든 보고"))
        assertEquals("phone",settings().getString(PipelineSettingsKeys.REPORT_SOURCE))
        assertEquals(ReportFetch.plan(day.plusDays(1),0),plans.last())
    }
    @Test fun reportOfAnotherDayCountsAsMissing() {
        ReportFetch.sourceFactory={ Inbox { _,_ -> ReportFetch.Response(200,one.put("day","2026-11-06").toString(),"\"x\"") } }
        assertEquals(ReportFetch.Fetch.Missing,ReportFetch.fetch(app,day))
    }
    @Test fun nothingAfterNineAndNothingWhenOff() = runBlocking {
        ReportFetch.sourceFactory={ Inbox { _,_ -> ReportFetch.Response(200,one.toString(),null) } }
        ReportFetch.clock={ at530+3*60*minute+30*minute }
        assertEquals(ReportFetch.Outcome.TOO_LATE,ReportFetch.run(app,day,1))
        ReportFetch.clock={ at530 }
        SecureSettings(app).update { it.put(PipelineSettingsKeys.MORNING_KAKAO,false) }
        assertEquals(ReportFetch.Outcome.OFF,ReportFetch.run(app,day,0))
        assertTrue(fake.sent.isEmpty())
    }
    @Test fun ensureQueuesTheNextHalfPastFive() {
        ReportFetch.clock={ at530-minute }
        ReportFetch.ensure(app);assertEquals(ReportFetch.plan(day,0),plans.last())
        ReportFetch.clock={ at530+minute }
        ReportFetch.ensure(app);assertEquals(ReportFetch.plan(day.plusDays(1),0),plans.last())
        KakaoReport.appKey={ "" };plans.clear()
        ReportFetch.ensure(app);assertTrue(plans.isEmpty())
        assertEquals("ieum.report.morning",ReportFetch.NAME)
    }
    @Test fun phoneReportRanksLikeHome() {
        val open=listOf(OpenItem("a","오래된 일","","open",1,"",null,"업체A",at530-5*86_400_000L),
            OpenItem("b","확인할 일","","needs_confirmation",1,"","김과장",null,at530-3*86_400_000L),
            OpenItem("c","오늘 일","","open",1,"",null,"업체C",at530-minute))
        val today=ReportFetch.phoneReport(day,open).getJSONArray("today")
        assertEquals(listOf("오늘 일","오래된 일","확인할 일"),(0 until today.length()).map { today.getJSONObject(it).getString("what") })
        // v6.7: the one that looks finished comes last, with no words asking about it.
        assertEquals("",today.getJSONObject(2).getString("status"));assertEquals("optional",today.getJSONObject(2).getString("tag"));assertEquals("김과장",today.getJSONObject(2).getString("who"))
        assertEquals("5일 전 요청",today.getJSONObject(1).getString("since"))
        val doubt=ReportFetch.phoneReport(day,listOf(open[0].copy(tentative=true))).getJSONArray("today").getJSONObject(0)
        assertEquals("확인 필요",doubt.getString("status"));assertEquals("confirm",doubt.getString("tag"))
        assertEquals("optional even when due","optional",ReportFetch.tag(open[1].copy(due="2026-11-07"),day))
    }

    // ---- heartbeat ----
    @Test fun heartbeatKakaoAndReportKeys() = runBlocking {
        KakaoReport.send(app,one,KakaoReport.SOURCE_ROUTINE)
        val o=PhoneStatus.build(PhoneStatus.Input(1_000L,"v3.5",1050,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(settings())))
        val k=o.getJSONObject("kakao");val r=o.getJSONObject("report")
        assertTrue(k.getBoolean("linked"));assertEquals(1L,k.getLong("sent"));assertEquals(0L,k.getLong("failed"))
        assertEquals(at530,k.getLong("lastSentMs"));assertTrue(k.isNull("error"));assertTrue(k.getBoolean("on"))
        assertEquals("2026-11-07",r.getString("day"));assertEquals("routine",r.getString("source"))
        assertFalse(Regex("[가-힣]").containsMatchIn(o.getJSONObject("kakao").toString()+r.toString()))
    }
    // ---- v3.7 r17-2 (DESIGN_V7 3.2 M3, M4): what the report leaves out, and the calls summed up late ----
    private fun withV8(r:JSONObject,pending:Int,late:List<JSONObject> =emptyList(),texting:Int=pending)=r.apply {
        getJSONObject("head").put("pendingCalls",pending).put("untranscribedCalls",texting);put("late",JSONArray(late)) }
    @Test fun theFirstLineSaysHowManyStillWait() {
        val c=KakaoReport.compose(withV8(report((1..3).map { y("업체$it","자재 입고") },calls=14),9))
        assertFits(c)
        assertEquals("어제 통화 14건을 정리했어요. 9건은 아직 글자로 바꾸는 중이에요\n새 체크 3개, 오늘 챙길 일 0개",c.feed!!.body)
        assertEquals("어제 통화 14건을 정리했어요. 9건은 아직 글자로 바꾸는 중이에요",c.fallback[0].text.lines()[1])
        assertEquals("nothing waiting: no second sentence","어제 통화 14건을 정리했어요",KakaoReport.headLine(KakaoReport.read(withV8(report(calls=14),0),false)))
        val drawn=KakaoReport.renderFull(withV8(report(calls=14),9),app).lines
        assertEquals(KakaoReport.Kind.HEAD,drawn[1].kind);assertEquals("어제 통화 14건을 정리했어요. 9건은 아직 글자로 바꾸는 중이에요",drawn[1].text)
        // A v7 report (no pendingCalls, no late) reads as nothing waiting.
        assertEquals(0,KakaoReport.read(one,false).pending);assertTrue(KakaoReport.read(one,false).late.isEmpty())
        // v6.6: the calls that have their text and wait for the analysis are told apart; not known which: the words true of both.
        fun line(pending:Int,texting:Int)=KakaoReport.headLine(KakaoReport.read(withV8(report(calls=14),pending,texting=texting),false))
        assertEquals("어제 통화 14건을 정리했어요. 4건은 아직 글자로 바꾸는 중이에요. 5건은 아직 정리하지 못했어요",line(9,4))
        assertEquals("어제 통화 14건을 정리했어요. 9건은 아직 정리하지 못했어요",line(9,0))
        val unknown=report(calls=14).apply { getJSONObject("head").put("pendingCalls",9) }
        assertEquals("어제 통화 14건을 정리했어요. 9건은 아직 정리하지 못했어요",KakaoReport.headLine(KakaoReport.read(unknown,false)))
        assertFalse(KakaoReport.webData(unknown,false).getJSONObject("head").has("untranscribedCalls"))
        assertEquals(4,KakaoReport.webData(withV8(report(calls=14),9,texting=4),false).getJSONObject("head").getInt("untranscribedCalls"))
        // The phone's own 06:00 report says it too, in the text of yesterday's calls.
        val phone=withV8(ReportFetch.phoneReport(day,emptyList()),2)
        assertTrue(KakaoReport.compose(phone,phoneFallback=true).yesterday!!.text.contains("어제 통화 2건은 아직 글자로 바꾸는 중이에요"))
    }
    @Test fun lateCallsAreTheLastBlock() {
        val late=(1..7).map { y("업체$it 담당자","도면 회신 받음, 다음 주 시공") }
        val r=KakaoReport.read(withV8(eight(),0,late),false)
        assertEquals("five at most",KakaoReport.LATE_ITEMS,r.late.size);assertEquals("업체1 담당자: 도면 회신 받음, 다음 주 시공",r.late[0])
        val c=KakaoReport.compose(withV8(eight(),0,late))
        assertFits(c)
        val last=c.fallback.last()
        assertTrue(last.text,last.text.startsWith("[뒤늦게 정리된 통화]"));assertTrue(last.text.contains("1. 업체1 담당자: 도면 회신 받음"))
        val words=KakaoReport.renderFull(withV8(eight(),0,late),app).lines
        val at=words.indexOfFirst { it.text==KakaoReport.LATE_TITLE && it.kind==KakaoReport.Kind.SECTION }
        assertTrue("the picture's last section",at>words.indexOfFirst { it.text=="확인 필요" })
        // A day with a short to-do list: the daily text ends with the late block.
        val small=KakaoReport.compose(withV8(one,0,late.take(2)))
        assertFits(small)
        assertTrue(small.todayText!!.text,small.todayText!!.text.contains("\n뒤늦게 정리된 통화\n1. 업체1 담당자"))
        // No to-do at all: the late block is the text, and it opens the calls.
        val only=KakaoReport.compose(withV8(report(calls=0),0,late.take(1)))
        assertTrue(only.todayText!!.text.startsWith("[뒤늦게 정리된 통화] 11/7(토)"));assertEquals(KakaoReport.callsLink(day),only.todayText!!.link)
    }
    @Test fun theSendCountsAgainAndKeepsTheCoverage() = runBlocking {
        var asked:Pair<LocalDate,Long?>?=null
        KakaoReport.coverageOf={ _,d,by -> asked=d to by;CallRecordStore.DayCoverage(calls=20,analyzed=11,pending=6,pendingMin=40,untranscribed=6) }
        assertNull(KakaoReport.send(app,withV8(report((1..3).map { y("업체$it","자재 입고") },calls=11),9),KakaoReport.SOURCE_ROUTINE))
        assertEquals("yesterday, by the report's own time",LocalDate.of(2026,11,6) to (at530-40*minute),asked)
        val feed=fake.sent.first() as KakaoReport.Message.Feed
        assertTrue(feed.body,feed.body.startsWith("어제 통화 11건을 정리했어요. 6건은 아직 글자로 바꾸는 중이에요"))
        val cov=ReportCoverage.snapshot(settings())!!
        assertEquals("2026-11-07",cov.getString("day"));assertEquals(20,cov.getInt("yesterdayCalls"));assertEquals(11,cov.getInt("inReport"))
        assertEquals(6,cov.getInt("pending"));assertEquals(at530,cov.getLong("atMs"));assertEquals("routine",cov.getString("source"))
        assertTrue("v6.6: the message said so",cov.getBoolean("toldPending"))
        assertTrue(ReportCoverage.hasDay(settings(),day))
        assertFalse(Regex("[가-힣]").containsMatchIn(cov.toString()))
    }
    @Test fun theCoverageSnapshotIsPure() {
        assertNull(ReportCoverage.snapshot(null));assertNull(ReportCoverage.snapshot(JSONObject()))
        assertNull(ReportCoverage.snapshot(JSONObject().put(PipelineSettingsKeys.REPORT_COVERAGE,"{")))
        assertNull("no day",ReportCoverage.snapshot(JSONObject().put(PipelineSettingsKeys.REPORT_COVERAGE,JSONObject().put("yesterdayCalls",3).toString())))
        val o=JSONObject();ReportCoverage.note(o,day,CallRecordStore.DayCoverage(5,7,9,1),7,"phone",42)
        val c=ReportCoverage.snapshot(o)!!
        assertEquals("never more than the base",5,c.getInt("inReport"));assertEquals(5,c.getInt("pending"));assertEquals("phone",c.getString("source"))
        assertEquals(listOf("day","yesterdayCalls","inReport","pending","failed","atMs","source","toldPending","analyzed"),c.keys().asSequence().toList())
        assertEquals("never more than the base",5,c.getInt("analyzed"))
        assertFalse("not said unless told so",c.getBoolean("toldPending"))
        ReportCoverage.note(o,day,CallRecordStore.DayCoverage(5,5,0,0),5,"routine",42,told=true);assertFalse("nothing waited",ReportCoverage.snapshot(o)!!.getBoolean("toldPending"))
        assertFalse("a count from before v6.6 has no answer",ReportCoverage.snapshot(JSONObject().put(PipelineSettingsKeys.REPORT_COVERAGE,
            JSONObject().put("day","2026-11-07").toString()))!!.has("toldPending"))
        c.put("day","x");assertEquals("a new object each call","2026-11-07",ReportCoverage.snapshot(o)!!.getString("day"))
    }
    @Test fun sdkCodesAndLinks() {
        assertEquals(mapOf("screen" to "calls","dayMs" to "12"),KakaoSdkSender.params("screen=calls&dayMs=12"))
        assertEquals("ABC_1",KakaoReport.code("ABC_1 김 ★"))
        val png=KakaoReport.render(one,app)
        assertEquals(1080,KakaoSdkSender.pngSize(png).first)
    }

    // ---- v3.7 (user 11/12): the whole report as texts read inside KakaoTalk ----
    @Test fun theChatReportIsThreeTextsAtMostAndOnlyTheLastHasTheButton() {
        val c=KakaoReport.compose(eight(),picture=false)
        assertNull("no picture is drawn",c.feed)
        val chat=c.chat
        assertTrue("two or three texts: ${chat.size}",chat.size in 2..KakaoReport.MAX_TEXTS);assertEquals(3,KakaoReport.MAX_TEXTS)
        chat.forEach { assertTrue(it.text,KakaoReport.length(it.text)<=KakaoReport.LIMIT) }
        assertTrue(chat[0].text.startsWith("[이음 아침 보고] 11/7(토)\n"))
        // Read in the chat: no link but on the last text, which opens the to-dos.
        assertTrue(chat.dropLast(1).all { it.link==KakaoReport.NO_LINK });assertEquals(KakaoReport.TASKS_LINK,chat.last().link)
        val all=chat.joinToString("\n") { it.text }
        assertFalse(all.contains(KakaoReport.CHAT_MORE))
        // Every block is there under its title, the to-dos before yesterday's calls; what did not fit is counted.
        val r=KakaoReport.read(eight(),false)
        listOf("[오늘 챙길 일]","[진행 중]","[확인 필요]","[어제 정리]").forEach { assertTrue(it,all.contains(it)) }
        assertTrue(all.indexOf("[오늘 챙길 일]") in 0 until all.indexOf("[어제 정리]"))
        val numbered=all.lines().count { Regex("^\\d+\\. ").containsMatchIn(it) }
        val more=all.lines().sumOf { Regex("^외 (\\d+)건$").find(it)?.groupValues?.get(1)?.toInt() ?: 0 }
        val dots=all.lines().count { it.startsWith("· ") }
        assertEquals("shown and counted lines are all the lines",r.today.size+r.yesterday.size+r.inProgress.size+r.check.size,numbered+dots+more)
        assertTrue("at least one line of each block",numbered>=2 && dots>=2)
        chat.drop(1).forEach { assertTrue(it.text,it.text.startsWith("[")) }
        assertFalse("a title is never the last line of a text",chat.any { it.text.lines().last().startsWith("[") })
    }
    @Test fun aSmallReportIsOneTextWithTheButtonAndEveryLine() {
        val chat=KakaoReport.compose(report(calls=0),picture=false).chat
        assertEquals(1,chat.size);assertEquals(KakaoReport.TASKS_LINK,chat[0].link)
        assertTrue(chat[0].text,chat[0].text.contains("\n\n[어제 정리]\n어제 업무 통화 없음"))
        val few=KakaoReport.compose(one,picture=false).chat
        val all=few.joinToString("\n") { it.text }
        assertFalse("a report that fits loses nothing",Regex("외 \\d+건").containsMatchIn(all))
        KakaoReport.read(one,false).let { r -> (r.today+r.yesterday).forEach { assertTrue(it,all.contains(it)) } }
    }
    @Test fun aVeryLongReportStillFitsThreeTexts() {
        val long=(1..8).map { "아주 긴 일 ".repeat(8)+it }
        val r=KakaoReport.Report(day,40,8,8,long,long,long.take(3),long.take(3),false,0,long.take(5))
        val chat=KakaoReport.chat(r,"11/7(토)")
        assertTrue(chat.size<=KakaoReport.MAX_TEXTS)
        chat.forEach { assertTrue(KakaoReport.length(it.text)<=KakaoReport.LIMIT) }
        assertEquals(KakaoReport.TASKS_LINK,chat.last().link)
        val all=chat.joinToString("\n") { it.text }
        listOf("[오늘 챙길 일]","[어제 정리]","[${KakaoReport.LATE_TITLE}]").forEach { assertTrue(it,all.contains(it)) }
    }
    @Test fun aTextWithoutALinkThatDoesNotGoIsSentAgainWithTheAppLink() = runBlocking {
        val seen=mutableListOf<KakaoReport.Message>()
        val sender=object:KakaoReport.Sender {
            override suspend fun uploadImage(png:ByteArray):String?=null
            override suspend fun send(message:KakaoReport.Message,imageUrl:String?):String? {
                seen+=message;return if(message.link==KakaoReport.NO_LINK) "SEND_API_IllegalParams" else null }
        }
        val c=KakaoReport.compose(eight(),picture=false)
        val out=KakaoReport.deliver(sender,c.copy(feed=null,todayText=null,fallback=c.chat))
        assertNull(out.error);assertEquals(c.chat.size,out.sent);assertEquals(c.chat.size-1,out.plainRetried)
        assertEquals("each text without a link: once as it is, once with the app link",(c.chat.size-1)*2+1,seen.size)
    }
    @Test fun byDefaultTheMorningReportGoesAsTextsOnly() = runBlocking {
        SecureSettings(app).update { it.remove(KakaoReport.PICTURE) }
        // r18: one to-do only (two or more go as the list bubbles, below).
        val oneToDo=eight().apply { put("today",JSONArray().put(getJSONArray("today").getJSONObject(0)));getJSONObject("head").put("todayChecks",1) }
        assertNull(KakaoReport.send(app,oneToDo,KakaoReport.SOURCE_ROUTINE))
        assertEquals("no picture goes up",0,fake.uploads)
        assertTrue(fake.sent.size in 2..3);assertTrue(fake.sent.all { it is KakaoReport.Message.Text })
        assertEquals(KakaoReport.TASKS_LINK,fake.sent.last().link);assertTrue(fake.sent.dropLast(1).all { it.link==KakaoReport.NO_LINK })
        val s=settings()
        assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT));assertEquals(fake.sent.size.toLong(),s.getLong(KakaoReport.LAST_TEXTS))
        val k=PhoneStatus.build(PhoneStatus.Input(1_000L,"v3.7",1052,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(s))).getJSONObject("kakao")
        assertEquals(fake.sent.size.toLong(),k.getLong("texts"));assertEquals(0L,k.getLong("plainRetried"))
        assertEquals("text",k.getString("style"));assertEquals(0L,k.getLong("cards"))
    }

    // ---- r18 (user 11/13): the to-dos as list bubbles with a tag's thumbnail ----
    private fun tg(what:String,tag:String?,check:Boolean=false,since:String="어제 요청",who:String="△△철강")=
        t(what,who,since).put("check",check).apply { if(tag!=null) put("tag",tag) }
    private fun tagged(n:Int,todayChecks:Int=n)=report((1..3).map { y("업체$it 담당자","자재 입고 일정 확인") },
        (1..n).map { tg("일 $it",KakaoReport.TAGS[(n-it)%5]) },listOf("타설 일정 조정"),listOf("13층/30층 중 어느 쪽인지" to "△△철강"))
        .apply { getJSONObject("head").put("todayChecks",todayChecks) }
    /** Records the list bubbles and texts; [failCard] decides a bubble's answer (null = it goes), [uploadFails] the thumbnails. */
    private class ListSender(var failCard:(KakaoReport.Message.ListCard,Int)->String?={ _,_ -> null },var uploadFails:Boolean=false):KakaoReport.Sender {
        val sent=mutableListOf<KakaoReport.Message>();val tried=mutableListOf<KakaoReport.Message>();var uploads=0
        override suspend fun uploadImage(png:ByteArray):String? { uploads++;return if(uploadFails) throw KakaoReport.Failure("UPLOAD_API_Unknown") else "https://k.kakaocdn.net/img/t$uploads.png" }
        override suspend fun send(message:KakaoReport.Message,imageUrl:String?):String? {
            tried+=message
            if(message is KakaoReport.Message.ListCard) { val e=failCard(message,tried.count { it is KakaoReport.Message.ListCard });if(e!=null) return e }
            sent+=message;return null
        }
    }
    private fun listOn(sender:ListSender):ListSender { SecureSettings(app).update { it.remove(KakaoReport.PICTURE) };KakaoReport.senderFactory={ sender }
        KakaoReport.tagPng={ _,tag -> tag.toByteArray() };return sender }
    private fun cards(l:List<KakaoReport.Message>)=l.filterIsInstance<KakaoReport.Message.ListCard>()

    @Test fun theToDosAreSortedByTagAndAMissingTagIsConfirmOrRequest() {
        val r=KakaoReport.read(report(today=listOf(tg("선택 일","optional"),tg("요청 일",null),tg("확인 일",null,check=true),tg("옛 긴급","urgent"),
            tg("중요 일","important"),tg("정기 일","regular"),tg("또 중요","important"))),false)
        assertEquals(listOf("중요 일","또 중요","확인 일","요청 일","옛 긴급","정기 일","선택 일"),r.items.map { it.title })
        assertEquals(listOf("important","important","confirm","request","request","regular","optional"),r.items.map { it.tag })
        assertEquals("요청일, then who","어제 요청 · △△철강",r.items[0].desc)
        assertEquals(listOf("important","confirm","request","regular","optional"),KakaoReport.TAGS)
        // Ten to-dos are read now (eight before), and the words are masked like every bubble.
        assertEquals(10,KakaoReport.read(tagged(12),false).items.size)
        val masked=KakaoReport.read(report(today=listOf(tg("010-1234-5678로 회신","request",who="○○전기 02-123-4567"),tg("서류","request"))),false).items
        assertFalse(masked.joinToString { it.title+it.desc }.let { phone.containsMatchIn(it) })
    }
    @Test fun theSplitTableIsTheDesign() {
        val custom=mapOf(0 to listOf(),1 to listOf(),2 to listOf(2),3 to listOf(3),4 to listOf(2,2),5 to listOf(5),6 to listOf(3,3),
            7 to listOf(5,2),8 to listOf(5,3),9 to listOf(5,3),10 to listOf(5,5))
        val plain=mapOf(0 to listOf(),1 to listOf(),2 to listOf(2),3 to listOf(3),4 to listOf(2,2),5 to listOf(3,2),6 to listOf(3,3),
            7 to listOf(3,3),8 to listOf(3,3),9 to listOf(3,3),10 to listOf(3,3))
        custom.forEach { (n,want) -> assertEquals("custom $n",want,KakaoReport.split(n,true)) }
        plain.forEach { (n,want) -> assertEquals("plain $n",want,KakaoReport.split(n,false)) }
    }
    @Test fun theHeadsSayTheDayTheCountAndWhatIsLeftOut() {
        val plain=KakaoReport.compose(tagged(8),picture=false).list
        assertEquals(2,plain.size);assertEquals(listOf(3,3),plain.map { it.items.size })
        assertEquals("11/7(토) 챙길 일 8개",plain[0].header);assertEquals("11/7(토) 챙길 일 이어서 · 외 2개",plain[1].header)
        assertTrue(plain.all { it.templateId==0L && it.webUrl==null && it.link==KakaoReport.TASKS_LINK })
        assertEquals("important first",listOf("important","important","confirm"),plain[0].items.map { it.tag })
        val nine=KakaoReport.compose(tagged(9),picture=false,templateId=77L,webBase="https://example.github.io/ieum-app/report/").list
        assertEquals(listOf(5,3),nine.map { it.items.size });assertEquals(listOf(77L,0L),nine.map { it.templateId })
        assertEquals("11/7(토) 챙길 일 이어서 · 외 1개",nine[1].header)
        val ten=KakaoReport.compose(tagged(10),picture=false,templateId=77L,webBase="https://example.github.io/ieum-app/report/").list
        assertEquals("11/7(토) 챙길 일 이어서",ten[1].header);assertEquals(listOf(77L,77L),ten.map { it.templateId })
        // The head counts head.todayChecks (the phone's report counts every open to-do).
        assertEquals("11/7(토) 챙길 일 30개",KakaoReport.compose(tagged(6,todayChecks=30),picture=false).list[0].header)
        assertEquals("11/7(토) 챙길 일 이어서 · 외 24개",KakaoReport.compose(tagged(6,todayChecks=30),picture=false).list[1].header)
        val two=KakaoReport.compose(tagged(2),picture=false).list
        assertEquals(1,two.size);assertEquals("11/7(토) 챙길 일 2개",two[0].header)
        assertTrue("one to-do: no list",KakaoReport.compose(one,picture=false).list.isEmpty())
        assertTrue("none: no list",KakaoReport.compose(report(calls=0),picture=false).list.isEmpty())
    }
    @Test fun twoOrMoreToDosGoAsTheListAndTheHeartbeatSaysSo() = runBlocking {
        val sender=listOn(ListSender())
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        val c=cards(sender.sent)
        assertEquals("two bubbles and nothing else",2,sender.sent.size);assertEquals(2,c.size)
        assertTrue("every item has its thumbnail",c.flatMap { it.items }.all { it.imageUrl?.startsWith("https://")==true })
        val s=settings()
        assertEquals(day.toString(),s.getString(PipelineSettingsKeys.REPORT_DAY));assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT))
        val k=PhoneStatus.build(PhoneStatus.Input(1_000L,"v3.7",1054,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(s))).getJSONObject("kakao")
        assertEquals("list",k.getString("style"));assertEquals(2L,k.getLong("cards"));assertEquals(0L,k.getLong("listFallback"));assertFalse(k.getBoolean("web"))
        val tags=k.getJSONObject("tags")
        assertEquals(KakaoReport.TAGS,tags.keys().asSequence().toList())
        assertEquals(8,KakaoReport.TAGS.sumOf { tags.getInt(it) });assertEquals(2,tags.getInt("important"))
        assertFalse("numbers and codes only",Regex("[가-힣]").containsMatchIn(k.toString()))
        // The same day never goes twice.
        assertEquals(KakaoReport.ALREADY_SENT,KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE));assertEquals(2,sender.sent.size)
    }
    @Test fun oneToDoGoesAsTheTexts() = runBlocking {
        val sender=listOn(ListSender())
        assertNull(KakaoReport.send(app,one,KakaoReport.SOURCE_ROUTINE))
        assertTrue(sender.sent.isNotEmpty() && sender.sent.all { it is KakaoReport.Message.Text })
        assertEquals("text",settings().getString(KakaoReport.LAST_STYLE));assertEquals(0,sender.uploads)
    }
    @Test fun aListThatDoesNotGoIsSentAsTheTextsInstead() = runBlocking {
        val sender=listOn(ListSender(failCard={ _,_ -> "SEND_API_IllegalParams" }))
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        assertTrue("no bubble went",cards(sender.sent).isEmpty())
        assertEquals("the first bubble tried once (no web button to drop)",1,cards(sender.tried).size)
        val texts=sender.sent.filterIsInstance<KakaoReport.Message.Text>()
        assertEquals(KakaoReport.compose(tagged(8),picture=false).chat.map { it.text },texts.map { it.text })
        val s=settings()
        assertEquals("text",s.getString(KakaoReport.LAST_STYLE));assertEquals(1L,s.getLong(KakaoReport.LIST_FALLBACK))
        assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT))
        // The phone's 06:00 report: its one text in the list's place.
        val open=(1..4).map { OpenItem("i$it","서류 $it 보내기","","open",1,"",null,"업체$it",at530-it*86_400_000L) }
        KakaoReport.clock={ at530+86_400_000L };sender.sent.clear()
        assertNull(KakaoReport.send(app,ReportFetch.phoneReport(day.plusDays(1),open),KakaoReport.SOURCE_PHONE))
        assertEquals(1,sender.sent.size);assertTrue((sender.sent[0] as KakaoReport.Message.Text).text.contains("새벽 정리 없이 폰에서 만든 보고"))
        assertEquals(2L,settings().getLong(KakaoReport.LIST_FALLBACK))
    }
    @Test fun whenTheSecondBubbleFailsOnlyItIsTriedOnceMore() = runBlocking {
        val sender=listOn(ListSender(failCard={ _,n -> if(n==2) "SEND_API_Unknown" else null }))
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        assertEquals(2,cards(sender.sent).size);assertEquals(3,cards(sender.tried).size)
        assertTrue("no text on top of the list",sender.sent.none { it is KakaoReport.Message.Text })
        // It fails twice: an error, and still no text (the first bubble went).
        KakaoReport.clock={ at530+86_400_000L }
        val twice=listOn(ListSender(failCard={ _,n -> if(n>=2) "SEND_API_Unknown" else null }))
        val next=tagged(8).put("day",day.plusDays(1).toString())
        assertEquals("SEND_API_Unknown",KakaoReport.send(app,next,KakaoReport.SOURCE_ROUTINE))
        assertEquals(1,cards(twice.sent).size);assertEquals(3,cards(twice.tried).size);assertTrue(twice.sent.none { it is KakaoReport.Message.Text })
        val s=settings()
        assertEquals("some went: the day is not sent again",day.plusDays(1).toString(),s.getString(PipelineSettingsKeys.REPORT_DAY))
        assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_FAILED_COUNT));assertEquals(1L,s.getLong(KakaoReport.LAST_CARDS))
        assertEquals(0L,s.optLong(KakaoReport.LIST_FALLBACK,0))
    }
    @Test fun aDeadTokenStopsTheListAndTakesTheLinkDown() = runBlocking {
        val sender=listOn(ListSender(failCard={ _,_ -> "TOKEN_INVALID" }))
        assertEquals("TOKEN_INVALID",KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        assertTrue("nothing else is tried",sender.sent.isEmpty());assertEquals(1,sender.tried.size)
        val s=settings()
        assertFalse(s.getBoolean(PipelineSettingsKeys.KAKAO_LINKED));assertFalse(s.has(PipelineSettingsKeys.REPORT_DAY))
        assertEquals(0L,s.optLong(KakaoReport.LIST_FALLBACK,0))
    }
    @Test fun aThumbnailThatDoesNotGoUpLeavesThePictureOut() = runBlocking {
        val sender=listOn(ListSender(uploadFails=true))
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        val c=cards(sender.sent)
        assertEquals(2,c.size);assertTrue(c.flatMap { it.items }.all { it.imageUrl==null })
        assertFalse("nothing kept",settings().optString(KakaoReport.TAG_IMAGES).contains("https"))
        // The tag's picture that cannot be read: also no picture, the report still goes.
        KakaoReport.clock={ at530+86_400_000L }
        val unread=listOn(ListSender());KakaoReport.tagPng={ _,_ -> throw IllegalStateException("gone") }
        assertNull(KakaoReport.send(app,tagged(8).put("day",day.plusDays(1).toString()),KakaoReport.SOURCE_ROUTINE))
        assertEquals(2,cards(unread.sent).size);assertEquals(0,unread.uploads)
    }
    @Test fun thumbnailsAreKeptAndGoUpAgainAfterTenDays() = runBlocking {
        val sender=listOn(ListSender())
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        // Only the tags of the six shown (2 important, 2 confirm, 2 request), once each.
        assertEquals(3,sender.uploads)
        val kept=JSONObject(settings().getString(KakaoReport.TAG_IMAGES))
        assertEquals(setOf("important","confirm","request"),kept.keys().asSequence().toSet());assertEquals(at530,kept.getJSONObject("confirm").getLong("atMs"))
        // Nine days on: the kept ones.
        KakaoReport.clock={ at530+9*86_400_000L }
        assertNull(KakaoReport.send(app,tagged(8).put("day",day.plusDays(9).toString()),KakaoReport.SOURCE_ROUTINE))
        assertEquals(3,sender.uploads)
        assertEquals(kept.getJSONObject("request").getString("url"),cards(sender.sent).last().items.first { it.tag=="request" }.imageUrl)
        // Ten days on: up again.
        KakaoReport.clock={ at530+10*86_400_000L }
        assertNull(KakaoReport.send(app,tagged(8).put("day",day.plusDays(10).toString()),KakaoReport.SOURCE_ROUTINE))
        assertEquals(6,sender.uploads)
        // Only the tags a day needs.
        KakaoReport.clock={ at530+30*86_400_000L }
        assertNull(KakaoReport.send(app,report(today=listOf(tg("가","request"),tg("나","request"))).put("day",day.plusDays(30).toString()),KakaoReport.SOURCE_ROUTINE))
        assertEquals(7,sender.uploads)
        assertEquals(10L,KakaoReport.TAG_IMAGE_DAYS)
    }
    @Test fun theTagPicturesAreThereAndSquare() {
        KakaoReport.TAGS.forEach { tag ->
            val png=KakaoReport.tagPng(app,tag)!!
            assertEquals(tag,400 to 400,KakaoSdkSender.pngSize(png))
        }
        assertNull(KakaoReport.tagPng(app,"urgent"))
    }
    @Test fun theWebViewCarriesTheMaskedReportInTheFragment() = runBlocking {
        val base="https://example.github.io/ieum-app/report/"
        val r=withV8(tagged(8),2,listOf(y("○○전기 010-1234-5678","도면 회신 받음")))
        val url=KakaoReport.webUrl(base,r,false)!!
        assertTrue(url.startsWith(base+"#d="));assertTrue(Regex("#d=[A-Za-z0-9_-]+$").containsMatchIn(url))
        val back=JSONObject(KakaoReport.unpackWeb(url.substringAfter("#d=")))
        assertEquals(KakaoReport.webData(r,false).toString(),back.toString())
        assertEquals("2026-11-07",back.getString("day"));assertEquals("11/7(토)",back.getString("label"))
        assertEquals(8,back.getJSONArray("today").length());assertEquals("important",back.getJSONArray("today").getJSONObject(0).getString("tag"))
        assertEquals(1,back.getJSONArray("late").length());assertEquals(2,back.getJSONObject("head").getInt("pendingCalls"))
        assertFalse("masked",phone.containsMatchIn(back.toString()));assertFalse(back.has("cut"))
        // What the page's own decoder reads (tools/test_report_page.py makes this with Python's zlib).
        assertEquals("{\"v\":1,\"day\":\"2026-11-07\",\"today\":[{\"what\":\"견적서 보내기\",\"tag\":\"important\"}]}",
            KakaoReport.unpackWeb("eNqrVipTsjLUUUpJrFSyUjIyMDLTNTTUNTBX0lEqyQcLRlcrlWcklgBlX21a82ZB45uWOQqvN2953bTl1Y4NIGWJ6UC5zNyC_KKSxLwSpdrYWgDQ3iB2"))
        assertNull("no base, no web view",KakaoReport.webUrl("",r,false))
        // A long report: the last blocks give up lines, the URL stays short enough and the page says the rest is in the app.
        // Syllables that do not repeat, so the deflate cannot make them short (5,400 characters before the cut).
        fun line(i:Int,j:Int)=(0 until 60).joinToString("") { k -> String(Character.toChars(0xAC00+((i*7919+j*1543+k*104729)%11172))) }
        val long=report((1..8).map { i -> y("업체$i 담당자",line(i,1)) },(1..10).map { i -> tg(line(i,2),"request",who="업체$i") },
            (1..3).map { line(it,3) },(1..3).map { line(it,4) to "업체$it" }).let { withV8(it,0,(1..5).map { i -> y("업체$i",line(i,5)) }) }
        val cut=KakaoReport.webUrl(base,long,false)!!
        assertTrue(cut.substringAfter("#d=").length<=KakaoReport.WEB_FRAGMENT_MAX)
        val shown=JSONObject(KakaoReport.unpackWeb(cut.substringAfter("#d=")))
        assertTrue(shown.getBoolean("cut"));assertTrue("late gives way first",shown.getJSONArray("late").length()<5)
        // On the bubbles: [웹으로 보기] with that address.
        KakaoReport.webBase={ base }
        val sender=listOn(ListSender())
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        assertTrue(cards(sender.sent).all { it.webUrl?.startsWith(base+"#d=")==true })
        assertTrue(settings().getBoolean(KakaoReport.LAST_WEB))
    }
    @Test fun aBubbleKakaoDoesNotTakeWithTheWebButtonGoesOnceMoreWithoutIt() = runBlocking {
        KakaoReport.webBase={ "https://example.github.io/ieum-app/report/" }
        val sender=listOn(ListSender(failCard={ c,_ -> if(c.webUrl!=null) "SEND_API_IllegalParams" else null }))
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        assertEquals(2,cards(sender.sent).size);assertTrue(cards(sender.sent).all { it.webUrl==null })
        assertEquals(4,cards(sender.tried).size);assertTrue(sender.sent.none { it is KakaoReport.Message.Text })
        assertFalse(settings().getBoolean(KakaoReport.LAST_WEB))
    }
    @Test fun theOwnTemplateTakesFiveWithItsArguments() = runBlocking {
        KakaoReport.listTemplateId={ 12345L }
        // Without the web view the own template is not used (its two buttons are fixed in the console).
        assertTrue(KakaoReport.compose(tagged(10),picture=false).list.all { it.templateId==0L })
        KakaoReport.webBase={ "https://example.github.io/ieum-app/report/" }
        val sender=listOn(ListSender())
        assertNull(KakaoReport.send(app,tagged(9),KakaoReport.SOURCE_ROUTINE))
        val c=cards(sender.sent)
        assertEquals(listOf(5,3),c.map { it.items.size });assertEquals(listOf(12345L,0L),c.map { it.templateId })
        val args=KakaoReport.customArgs(c[0])
        assertEquals(listOf("H")+(1..5).flatMap { listOf("T$it","D$it","I$it") }+"WEB",args.keys.toList())
        assertEquals(c[0].header,args["H"]);assertEquals(c[0].items[4].title,args["T5"]);assertEquals(c[0].items[0].desc,args["D1"])
        assertTrue(args["I1"]!!.startsWith("https://"))
        assertTrue(args["WEB"]!!.startsWith("ieum-app/report/#d="))
        assertEquals("a/b/#d=x",KakaoReport.webPath("https://h.example/a/b/#d=x"));assertEquals("",KakaoReport.webPath("https://h.example"))
        // Fewer than five in a bubble: the arguments are empty, never "null".
        assertEquals("",KakaoReport.customArgs(c[1])["T5"]);assertEquals("",KakaoReport.customArgs(c[1].copy(webUrl=null))["WEB"])
    }
    @Test fun thePhoneReportTagsAndGoesAsTheListToo() = runBlocking {
        val open=listOf(OpenItem("a","오늘 마감 서류","2026-11-07","open",1,"",null,"업체A",at530-5*86_400_000L),
            OpenItem("b","확인할 일","","needs_confirmation",1,"","김과장",null,at530-3*86_400_000L),
            OpenItem("c","보통 일","","open",1,"",null,"업체C",at530-minute),
            OpenItem("d","다음 주 일","2026-11-20","open",1,"",null,"업체D",at530-2*minute))
        val r=ReportFetch.phoneReport(day,open)
        val tags=(0 until r.getJSONArray("today").length()).associate { r.getJSONArray("today").getJSONObject(it).let { t -> t.getString("what") to t.getString("tag") } }
        assertEquals(mapOf("오늘 마감 서류" to "important","확인할 일" to "optional","보통 일" to "request","다음 주 일" to "request"),tags)
        val many=ReportFetch.phoneReport(day,(1..14).map { OpenItem("i$it","서류 $it","","open",1,"",null,"업체$it",at530-it*minute) })
        assertEquals(10,many.getJSONArray("today").length());assertEquals("v6.6: the lines it carries",10,many.getJSONObject("head").getInt("todayChecks"))
        val sender=listOn(ListSender())
        assertNull(KakaoReport.send(app,r,KakaoReport.SOURCE_PHONE))
        assertEquals(listOf(2,2),cards(sender.sent).map { it.items.size });assertEquals("important",cards(sender.sent)[0].items[0].tag)
        assertEquals("phone",settings().getString(PipelineSettingsKeys.REPORT_SOURCE))
    }
    // ---- v6.6: the morning the tidy did not come, from what the phone has ----
    private val open4=(1..4).map { OpenItem("i$it","서류 $it 보내기","","open",1,"",null,"업체$it",at530-it*86_400_000L) }
    private fun rec(i:Int,company:String?="업체$i",summary:String?="자재 $i 입고 일정을 정했다. 다음 주에 다시 통화한다.")=CallRecord("r$i","rec$i",at530-86_400_000L-i*minute,60_000,"010-2000-30$i","KEY$i","글",
        CallRecordStore.ANALYZED,summary,company?.let { c -> ClaudeCallAnalysis.parse(ClaudeCallAnalyzerTest.analysis().put("counterpartCompany",c)) },emptyList(),null,at530,at530)
    private fun covered(calls:Int,analyzed:Int,pending:Int,untranscribed:Int=0,failed:Int=0) {
        KakaoReport.coverageOf={ _,_,_ -> CallRecordStore.DayCoverage(calls,analyzed,pending,pending,untranscribed,failed) } }
    private fun texts(s:ListSender)=s.sent.filterIsInstance<KakaoReport.Message.Text>().map { it.text }
    /** 12/1's shape: every call analysed, no tidy at dawn. */
    @Test fun aDayAnalysedWithoutATidyIsToldAfterTheBubbles() = runBlocking {
        covered(calls=27,analyzed=27,pending=0)
        val sender=listOn(ListSender())
        val r=ReportFetch.phoneReport(day,open4,(1..27).map { rec(it) })
        assertEquals(27,r.getJSONObject("head").getInt("calls"));assertEquals(ReportFetch.PHONE_YESTERDAY,r.getJSONArray("yesterday").length())
        assertNull(KakaoReport.send(app,r,KakaoReport.SOURCE_PHONE))
        assertEquals("the bubbles first",listOf(true,true,false),sender.sent.map { it is KakaoReport.Message.ListCard })
        val text=texts(sender).single();val lines=text.lines()
        assertTrue(KakaoReport.length(text)<=KakaoReport.LIMIT)
        assertEquals("[어제 정리] 새벽 정리 없이 폰에서 만든 보고",lines[0]);assertEquals("어제 통화 27건을 정리했어요",lines[1])
        assertEquals("1. 업체1: 자재 1 입고 일정을 정했다.",lines[2])
        val shown=lines.count { Regex("^\\d\\. ").containsMatchIn(it) }
        assertTrue("three lines or more: $text",shown>=3);assertEquals("외 ${27-shown}건",lines.last())
        assertEquals(KakaoReport.callsLink(day),(sender.sent.last() as KakaoReport.Message.Text).link)
        val cov=ReportCoverage.snapshot(settings())!!
        assertEquals("the lines that went, not the calls analysed",shown,cov.getInt("inReport"));assertEquals("phone",cov.getString("source"));assertFalse(cov.getBoolean("toldPending"))
        assertEquals(2L,settings().getLong(KakaoReport.LAST_CARDS));assertEquals("list",settings().getString(KakaoReport.LAST_STYLE))
    }
    /** 12/16's shape: the texts are there, the analysis stopped. Counts only: nobody knows yet whether such a call is personal. */
    @Test fun aDayWithoutAnalysisIsToldAsCountsOnly() = runBlocking {
        covered(calls=21,analyzed=0,pending=20,untranscribed=3,failed=1)
        val sender=listOn(ListSender())
        assertNull(KakaoReport.send(app,ReportFetch.phoneReport(day,open4),KakaoReport.SOURCE_PHONE))
        assertEquals("11/7(토) 챙길 일 4개 · 어제 못 정리한 통화 21건",cards(sender.sent)[0].header)
        assertEquals("[어제 정리] 새벽 정리 없이 폰에서 만든 보고\n어제 통화 3건은 아직 글자로 바꾸는 중이에요\n어제 통화 17건은 아직 정리하지 못했어요\n어제 글자로 못 바꾼 통화가 1건 있어요",texts(sender).single())
        val cov=ReportCoverage.snapshot(settings())!!
        assertEquals(0,cov.getInt("inReport"));assertTrue(cov.getBoolean("toldPending"))
    }
    @Test fun thePhonesTextsGoTogetherWhenTheListDoesNot() = runBlocking {
        covered(calls=3,analyzed=2,pending=1)
        val sender=listOn(ListSender(failCard={ _,_ -> "SEND_API_IllegalParams" }))
        assertNull(KakaoReport.send(app,ReportFetch.phoneReport(day,open4,listOf(rec(1),rec(2))),KakaoReport.SOURCE_PHONE))
        assertEquals("both, once each",listOf("[이음 아침 보고]","[어제 정리] 새벽"),texts(sender).map { it.take(10) })
        assertEquals(1L,settings().getLong(KakaoReport.LIST_FALLBACK));assertEquals(2,ReportCoverage.snapshot(settings())!!.getInt("inReport"))
        // One to-do: no list, both texts.
        KakaoReport.clock={ at530+86_400_000L }
        val few=listOn(ListSender())
        assertNull(KakaoReport.send(app,ReportFetch.phoneReport(day.plusDays(1),open4.take(1),listOf(rec(1))),KakaoReport.SOURCE_PHONE))
        assertEquals(2,texts(few).size);assertTrue(texts(few)[1].contains("1. 업체1: 자재 1"));assertTrue(texts(few)[1].contains("어제 통화 1건은 아직 정리하지 못했어요"))
        // No call at all: only the to-dos.
        KakaoReport.clock={ at530+2*86_400_000L };covered(0,0,0)
        val none=listOn(ListSender())
        assertNull(KakaoReport.send(app,ReportFetch.phoneReport(day.plusDays(2),open4.take(1)),KakaoReport.SOURCE_PHONE))
        assertEquals(1,none.sent.size)
    }
    @Test fun theTextAfterTheBubblesGoesAlsoWhenTheSecondBubbleDidNot() = runBlocking {
        covered(calls=2,analyzed=2,pending=0)
        val sender=listOn(ListSender(failCard={ _,n -> if(n>=2) "SEND_API_Unknown" else null }))
        assertEquals("still an error","SEND_API_Unknown",KakaoReport.send(app,ReportFetch.phoneReport(day,open4,listOf(rec(1),rec(2))),KakaoReport.SOURCE_PHONE))
        assertEquals(1,cards(sender.sent).size);assertEquals(1,texts(sender).size);assertEquals("bubbles only",1L,settings().getLong(KakaoReport.LAST_CARDS))
        // A dead token: nothing after it.
        KakaoReport.clock={ at530+86_400_000L }
        val dead=listOn(ListSender(failCard={ _,n -> if(n>=2) "TOKEN_INVALID" else null }))
        assertEquals("TOKEN_INVALID",KakaoReport.send(app,ReportFetch.phoneReport(day.plusDays(1),open4,listOf(rec(1))),KakaoReport.SOURCE_PHONE))
        assertTrue(texts(dead).isEmpty());assertEquals("no line went",0,ReportCoverage.snapshot(settings())!!.getInt("inReport"))
    }
    // ---- v7.1.2: the calls summed up late, in a text after the bubbles ----
    /** Four to-dos (two bubbles) and one late line for each of [n] (null: without the key). */
    private fun lateOn(vararg n:Any?,todos:Int=4,what:String="자재 반입 날짜 정함")=tagged(todos).put("late",JSONArray(n.mapIndexed { i,v -> y("가나건설$i",what).apply { if(v!=null) put("n",v) } }))
    private fun lateTexts(l:List<KakaoReport.Message>)=l.filterIsInstance<KakaoReport.Message.Text>().filter { KakaoReport.LATE_TITLE in it.text }
    @Test fun fiveLateCallsMakeATextAfterTheBubblesAndFourDoNot() = runBlocking {
        val few=listOn(ListSender())
        assertNull(KakaoReport.send(app,lateOn(3,1),KakaoReport.SOURCE_ROUTINE))
        assertEquals("the bubbles alone",listOf(true,true),few.sent.map { it is KakaoReport.Message.ListCard })
        SecureSettings(app).update { it.remove(PipelineSettingsKeys.REPORT_DAY) }
        val five=listOn(ListSender())
        assertNull(KakaoReport.send(app,lateOn(3,2),KakaoReport.SOURCE_ROUTINE))
        assertEquals(listOf(true,true,false),five.sent.map { it is KakaoReport.Message.ListCard })
        val t=five.sent.last() as KakaoReport.Message.Text
        assertEquals("[뒤늦게 정리된 통화]\n1. 가나건설0: 자재 반입 날짜 정함\n2. 가나건설1: 자재 반입 날짜 정함",t.text);assertEquals(KakaoReport.HOME_LINK,t.link)
        assertEquals("how the heartbeat shows it",1L,settings().getLong(KakaoReport.LAST_TEXTS)-settings().getLong(KakaoReport.LAST_CARDS));assertEquals("list",settings().getString(KakaoReport.LAST_STYLE))
    }
    @Test fun aLateLineWithoutAGoodCountIsOneCall() {
        for((v,n) in listOf(null to 1,0 to 1,-3 to 1,true to 1,"2" to 1,2.5 to 1,1 to 1,7 to 7)) assertEquals("$v",n,KakaoReport.lateCount(JSONObject().apply { if(v!=null) put("n",v) }))
        assertEquals("as read from the file",listOf(1,2),KakaoReport.read(JSONObject(lateOn(null,2).toString()),false).lateCounts)
        assertNull(KakaoReport.compose(lateOn(null,null,null,null),picture=false).late);assertNotNull("five lines of a report before tidy 21",KakaoReport.compose(lateOn(null,null,null,null,null),picture=false).late)
        assertNull(KakaoReport.compose(lateOn(true,"9",0),picture=false).late)
        assertNull("the phone's own report has none",KakaoReport.compose(lateOn(9),phoneFallback=true).late)
    }
    @Test fun whatDoesNotFitIsToldInCallsNotLines() {
        val n=listOf(9,8,7,6,5)
        val t=KakaoReport.compose(lateOn(*n.toTypedArray(),what="자재 반입 날짜와 검수 방법을 다시 정하고 도면을 새로 받아 보기로 함"),picture=false).late!!.text
        val shown=t.lines().count { Regex("^\\d\\. ").containsMatchIn(it) }
        assertTrue(t,shown in 1..4);assertEquals("외 ${n.drop(shown).sum()}건",t.lines().last());assertTrue(KakaoReport.length(t)<=KakaoReport.LIMIT)
    }
    @Test fun aLateTextThatDoesNotGoIsNoFailedMorning() = runBlocking {
        val sender=clientOn(ClientSender { if(KakaoReport.LATE_TITLE in it.text) "SEND_API_X" else null })
        assertNull(KakaoReport.send(app,lateOn(6).put("client",client(*said)),KakaoReport.SOURCE_ROUTINE))
        assertEquals("tried twice",2,lateTexts(sender.tried).size);val s=settings()
        assertEquals(at530,s.getLong(PipelineSettingsKeys.KAKAO_LAST_SENT_MS));assertEquals("",s.getString(PipelineSettingsKeys.KAKAO_LAST_ERROR));assertEquals(0L,s.optLong(PipelineSettingsKeys.KAKAO_FAILED_COUNT,0))
        assertTrue("no sound for it",KakaoReport.sentToday(app,at530));assertEquals(2L,s.getLong(KakaoReport.LAST_TEXTS));assertEquals("the draft still goes",2,beat().getInt("texts"))
        // A dead token is one, and takes the link down.
        SecureSettings(app).update { it.remove(PipelineSettingsKeys.REPORT_DAY) }
        clientOn(ClientSender { "TOKEN_INVALID" })
        assertEquals("TOKEN_INVALID",KakaoReport.send(app,lateOn(6),KakaoReport.SOURCE_ROUTINE));assertFalse(settings().getBoolean(PipelineSettingsKeys.KAKAO_LINKED))
    }
    @Test fun aBubbleThatDidNotGoIsStillAnErrorWithTheLateTextAfterIt() = runBlocking {
        val sender=listOn(ListSender(failCard={ _,n -> if(n>=2) "SEND_API_Unknown" else null }))
        assertEquals("SEND_API_Unknown",KakaoReport.send(app,lateOn(6),KakaoReport.SOURCE_ROUTINE));assertEquals(1,lateTexts(sender.sent).size)
    }
    @Test fun thePhonesOwnTextAfterTheBubblesIsStillPartOfItsReport() = runBlocking {
        covered(calls=1,analyzed=1,pending=0);clientOn(ClientSender { "SEND_API_X" })
        assertEquals("SEND_API_X",KakaoReport.send(app,ReportFetch.phoneReport(day,open4,listOf(rec(1))),KakaoReport.SOURCE_PHONE))
    }
    @Test fun theLateCallsAreToldOnceWhenTheReportIsTexts() = runBlocking {
        val one=listOn(ListSender())
        assertNull(KakaoReport.send(app,lateOn(6,todos=1),KakaoReport.SOURCE_ROUTINE));assertEquals("one to-do: no bubbles",1,lateTexts(one.sent).size)
        SecureSettings(app).update { it.remove(PipelineSettingsKeys.REPORT_DAY) }
        val texts=listOn(ListSender(failCard={ _,_ -> "SEND_API_IllegalParams" }))
        assertNull(KakaoReport.send(app,lateOn(6),KakaoReport.SOURCE_ROUTINE));assertTrue(cards(texts.sent).isEmpty());assertEquals(1,lateTexts(texts.sent).size)
    }
    @Test fun aSecondReportCarriesTheLateTextToo() = runBlocking {
        val sender=clientOn(ClientSender());phoneWent(1);now(7,48);inbox(lateOn(6))
        assertTrue(ReportFetch.late(app));assertEquals(1,lateTexts(sender.sent).size)
    }
    @Test fun whoOfAPhoneLineIsNeverANumberAndABlankSummaryIsLeftOut() {
        val r=ReportFetch.phoneReport(day,emptyList(),listOf(rec(1,company=null),rec(2,summary=" "),rec(3)))
        val y=r.getJSONArray("yesterday")
        assertEquals(2,y.length());assertEquals("",y.getJSONObject(0).getString("who"));assertEquals("업체3",y.getJSONObject(1).getString("who"))
        assertEquals("the count keeps it",3,r.getJSONObject("head").getInt("calls"));assertFalse(r.toString().contains("2000"))
        val c=KakaoReport.compose(r,phoneFallback=true)
        assertTrue(c.yesterday!!.text,c.yesterday!!.text.contains("1. 자재 1 입고"));assertEquals(2,c.yesterdayLines);assertTrue(c.yesterday!!.text.endsWith("외 1건"))
    }
    @Test fun thePictureSettingKeepsThePictureForTheTidysReport() = runBlocking {
        // PICTURE=true (setup): the picture and its text, as before; no list.
        assertNull(KakaoReport.send(app,tagged(8),KakaoReport.SOURCE_ROUTINE))
        assertTrue(fake.sent[0] is KakaoReport.Message.Feed);assertTrue(fake.sent.none { it is KakaoReport.Message.ListCard })
        assertEquals("picture",settings().getString(KakaoReport.LAST_STYLE))
    }

    // ---- v4.4 r25-2: the board (tidy.md v12) in the web view, its cut, the header's tail and the heartbeat ----
    private val firms=listOf("가나건설","다라전기","마바설비","사아철강","자차레미콘","카타도장","파하조경","거너창호","더러방수","머버타일")
    private val people=listOf("박하늘 과장","최서준 대리","이도윤 소장","정하린 부장","한지우 실장","오세린 대리","윤태오 과장","강민재 팀장","서유나 주임","임도현 기사")
    private val works=listOf("거푸집 반입 시간","배선 자재 견적서","수정 도면","레미콘 배합표","도장 샘플","조경 수목 목록","창호 제작 일정","방수 시험 성적서","타일 시공 범위","안전 교육 명단")
    /** A board as big as 11/22's (7 to call, 14 waiting, 5 days of the week, 20 issues), every word made up. */
    private fun withBoard(r:JSONObject,calls:Int=7,waiting:Int=14,days:Int=5,issues:Int=20,changed:Int=5)=r.apply {
        put("calls",JSONArray((0 until calls).map { i -> JSONObject().put("who",people[i%10]).put("company",firms[i%10])
            .put("what","${works[(i+3)%10]} 다시 묻기, 회신 약속 확인").put("since","11/${(i%9)+10}") }))
        put("waiting",JSONArray((0 until waiting).map { i -> JSONObject().put("who",people[(i+2)%10]).put("company",firms[(i+5)%10])
            .put("what","${works[i%10]} 보내 주기로 함").put("since","11/${(i%20)+1}").put("days",19-i) }))
        put("week",JSONArray((0 until days).map { d -> JSONObject().put("date",day.plusDays(d.toLong()).toString())
            .put("items",JSONArray((0..d%3).map { k -> "${firms[(d+k)%10]} ${works[(d*3+k)%10]} 현장 반입" })) }))
        put("inProgress",JSONArray((0 until issues).map { i -> JSONObject().put("what","${(i%7)+2}층 ${works[i%10]} 협의")
            .put("status","${firms[(i+1)%10]} 회신 대기, 다음 주 결정 예정").put("days",(i*3)%25+1).apply { if(i==2) put("unsure",true) } }))
        put("changed",JSONArray((0 until changed).map { i -> "${firms[(i+4)%10]} ${works[(i+1)%10]} 날짜가 11/${25+i%5}로 바뀜" }))
    }
    /** v6.7: the first morning after the update may still bring a v17 report with doneCheck[]: the rest is drawn as it is. */
    @Test fun aReportWithTheOldDoneCheckIsDrawnWithoutIt() {
        fun r():JSONObject=withBoard(tagged(8))
        val old=r().put("doneCheck",JSONArray(listOf(JSONObject().put("what","안전 교육 일지 제출").put("who","본사"))))
        assertEquals(KakaoReport.webData(r(),false).toString(),KakaoReport.webData(old,false).toString());assertEquals(MorningBoard.read(r(),day),MorningBoard.read(old,day))
        assertEquals(KakaoReport.compose(r(),picture=false).let { c -> c.chat to c.list },KakaoReport.compose(old,picture=false).let { c -> c.chat to c.list })
    }
    @Test fun aV11ReportGivesTheSameWebDataAsBefore() {
        val d=KakaoReport.webData(tagged(8),false)
        assertEquals(setOf("v","day","label","phone","head","today","inProgress","check","yesterday","late").filter { d.has(it) }.toSet(),d.keys().asSequence().toSet())
        assertEquals("{\"what\":\"타설 일정 조정\"}",d.getJSONArray("inProgress").getJSONObject(0).toString())
        val b=MorningBoard.read(tagged(8),day)
        assertTrue(b.calls.isEmpty() && b.waiting.isEmpty() && b.week.isEmpty() && b.changed.isEmpty())
        assertEquals(0,KakaoReport.read(tagged(8),false).waiting)
    }
    @Test fun theBoardIsReadAndABrokenBlockIsDroppedAlone() {
        val r=withBoard(tagged(8))
        val b=MorningBoard.read(r,day)
        assertEquals(7,b.calls.size);assertEquals("가나건설 박하늘 과장",b.calls[0].name);assertEquals("11/10",b.calls[0].since)
        assertEquals(14,b.waiting.size);assertEquals(19,b.waiting[0].days);assertEquals(listOf(19,18),b.waiting.take(2).map { it.days })
        assertEquals(5,b.week.size);assertEquals(day,b.week[0].date);assertEquals(20,b.inProgress.size);assertTrue(b.inProgress[2].unsure)
        assertEquals("가나건설 회신 대기, 다음 주 결정 예정".replace("가나건설",firms[1]),b.inProgress[0].status);assertEquals(5,b.changed.size)
        // One block of the wrong shape, a row without words, a day out of the week, a wait out of order: only those go.
        r.put("week",JSONObject().put("date",day.toString()))
        r.getJSONArray("calls").put(0,JSONObject().put("who","빈 줄"))
        r.getJSONArray("waiting").put(JSONObject().put("who","늦게 넣은").put("what","견적").put("since","11/6").put("days",30))
        r.getJSONArray("waiting").put(JSONObject().put("who","이상한 날").put("what","도면").put("since","어제").put("days","사흘"))
        r.put("changed","바뀐 것")
        val broken=MorningBoard.read(r,day)
        assertTrue(broken.week.isEmpty());assertTrue(broken.changed.isEmpty());assertEquals(6,broken.calls.size);assertEquals(20,broken.inProgress.size)
        assertEquals("oldest first",30,broken.waiting[0].days);assertNull(broken.waiting.last().days);assertEquals(16,broken.waiting.size)
        val week=withBoard(tagged(2)).apply { put("week",JSONArray(listOf(JSONObject().put("date",day.minusDays(1).toString()).put("items",JSONArray(listOf("어제 일"))),
            JSONObject().put("date",day.plusDays(7).toString()).put("items",JSONArray(listOf("다음 주 일"))),
            JSONObject().put("date",day.plusDays(2).toString()).put("items",JSONArray((1..9).map { "모레 일 $it" }+listOf(""))),
            JSONObject().put("date",day.toString()).put("items",JSONArray(listOf("오늘 일","010-1234-5678 연락")))))) }
        val w=MorningBoard.read(week,day).week
        assertEquals(listOf(day,day.plusDays(2)),w.map { it.date });assertEquals(MorningBoard.WEEK_ITEMS,w[1].items.size)
        assertFalse("masked",phone.containsMatchIn(w[0].items.joinToString()))
        assertEquals("오늘",MorningBoard.near(day,day));assertEquals("내일",MorningBoard.near(day.plusDays(1),day));assertEquals("",MorningBoard.near(day.plusDays(2),day))
        assertNull(MorningBoard.read(null,day).calls.firstOrNull())
    }
    @Test fun theWebViewCarriesTheBoardAndCutsTheLeastNeededFirst() {
        val base="https://example.github.io/ieum-app/report/"
        val r=withBoard(withV8(tagged(10),0,(1..2).map { y("업체$it","늦게 정리됨") }))
        val full=KakaoReport.web(base,r,false,Int.MAX_VALUE)!!
        val capped=KakaoReport.web(base,r,false)!!
        println("R25_MEASURE full=${full.length} capped=${capped.length} cut=${capped.cut} v11=${KakaoReport.web(base,withV8(tagged(10),0,(1..2).map { y("업체$it","늦게 정리됨") }),false,Int.MAX_VALUE)!!.length}")
        assertEquals(0,full.cut)
        val d=JSONObject(KakaoReport.unpackWeb(full.url.substringAfter("#d=")))
        assertEquals(7,d.getJSONArray("calls").length());assertEquals(14,d.getJSONArray("waiting").length());assertEquals(19,d.getJSONArray("waiting").getJSONObject(0).getInt("days"))
        assertEquals("오늘",d.getJSONArray("week").getJSONObject(0).getString("near"));assertEquals("11/7(토)",d.getJSONArray("week").getJSONObject(0).getString("label"))
        assertEquals(20,d.getJSONArray("inProgress").length());assertTrue(d.getJSONArray("inProgress").getJSONObject(2).getBoolean("unsure"))
        // Just over: only 달라진 것 gives way.
        val one=KakaoReport.web(base,r,false,full.length-1)!!
        val od=JSONObject(KakaoReport.unpackWeb(one.url.substringAfter("#d=")))
        assertEquals(1,one.cut);assertTrue(od.getBoolean("cut"));assertTrue(od.getJSONArray("changed").length()<5)
        assertEquals(20,od.getJSONArray("inProgress").length());assertEquals(2,od.getJSONArray("late").length())
        // Far under: the order of WEB_CUTS (changed, late, yesterday, the back of 진행 중 down to 3, the newest waits down to 5).
        val small=KakaoReport.web(base,r,false,full.length*8/10)!!
        val sd=JSONObject(KakaoReport.unpackWeb(small.url.substringAfter("#d=")))
        assertEquals(0,sd.getJSONArray("changed").length());assertEquals(0,sd.getJSONArray("late").length());assertEquals(0,sd.getJSONArray("yesterday").length())
        assertTrue(sd.getJSONArray("inProgress").length()>=3);assertEquals(10,sd.getJSONArray("today").length());assertEquals(7,sd.getJSONArray("calls").length())
        if(sd.getJSONArray("waiting").length()<14) assertEquals("the inProgress back went first",3,sd.getJSONArray("inProgress").length())
        assertEquals("the oldest waits stay",19,sd.getJSONArray("waiting").getJSONObject(0).getInt("days"))
        assertTrue(small.length<=full.length*8/10)
        // The default cap.
        assertTrue(capped.length<=KakaoReport.WEB_FRAGMENT_MAX)
    }
    @Test fun theFirstHeaderTellsTheAwaitedAnswersWhenThereIsRoom() {
        assertEquals("11/23(월) 챙길 일 10개 · 기다리는 답 14건",KakaoReport.firstHeader("11/23(월)",10,0,14))
        assertEquals("the failed calls first","11/23(월) 챙길 일 10개 · 어제 글자로 못 바꾼 통화 2건",KakaoReport.firstHeader("11/23(월)",10,2,14))
        assertEquals("11/23(월) 챙길 일 10개",KakaoReport.firstHeader("11/23(월)",10,0,0))
        for(f in listOf(0,1,100)) for(w in listOf(0,1,20)) for(label in listOf("1/1(월)","12/31(목)"))
            for(p in listOf(0,1,100)) assertTrue(KakaoReport.length(KakaoReport.firstHeader(label,100,f,w,p))<=KakaoReport.HEADER_MAX)
        // v6.6: calls still waiting come first, and the failed ones are among them.
        assertEquals("11/23(월) 챙길 일 10개 · 어제 못 정리한 통화 9건",KakaoReport.firstHeader("11/23(월)",10,2,14,7))
        val c=KakaoReport.list(KakaoReport.read(withBoard(tagged(8)),false),"11/7(토)",0,null)
        assertEquals("11/7(토) 챙길 일 8개 · 기다리는 답 14건",c[0].header);assertEquals("11/7(토) 챙길 일 이어서 · 외 2개",c[1].header)
    }
    @Test fun theHeartbeatTellsTheWebLengthAndTheCut() = runBlocking {
        val base="https://example.github.io/ieum-app/report/"
        KakaoReport.webBase={ base }
        listOn(ListSender())
        assertNull(KakaoReport.send(app,withBoard(tagged(8)),KakaoReport.SOURCE_ROUTINE))
        val s=settings()
        val len=s.getLong(KakaoReport.LAST_WEB_LEN);assertTrue(len in 1..KakaoReport.WEB_FRAGMENT_MAX.toLong())
        val k=PhoneStatus.build(PhoneStatus.Input(1_000L,"v4.4",1070,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(s))).getJSONObject("kakao")
        assertEquals(len,k.getLong("webLen"));assertEquals(s.getLong(KakaoReport.LAST_WEB_CUT),k.getLong("webCut"))
        assertEquals(0L,PhoneStatus.build(PhoneStatus.Input(1_000L,"v4.4",1070,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(JSONObject()))).getJSONObject("kakao").getLong("webLen"))
    }

    // ---- r25 review ----
    @Test fun aV12IssueReadsTitleAndStateInTheTextsAndAV11OneAsBefore() {
        val v11=KakaoReport.read(report(inProgress=listOf("철근 단가 재견적: 업체 회신 대기")),false)
        assertEquals(listOf("철근 단가 재견적: 업체 회신 대기"),v11.inProgress)
        val v12=report().put("inProgress",JSONArray(listOf(JSONObject().put("what","철근 단가 재견적").put("status","업체 회신 대기").put("days",12),
            JSONObject().put("what","3층 타설").put("status","13톤").put("unsure",true),JSONObject().put("what","도면 협의").put("status",JSONObject.NULL))))
        val r=KakaoReport.read(v12,false)
        assertEquals(listOf("철근 단가 재견적: 업체 회신 대기","3층 타설: 13톤 (확인 필요)","도면 협의"),r.inProgress)
        assertTrue(KakaoReport.chat(r,"11/7(토)").joinToString("\n") { it.text }.contains("· 철근 단가 재견적: 업체 회신 대기"))
        assertTrue(KakaoReport.renderFull(v12,app).lines.any { it.text=="3층 타설: 13톤 (확인 필요)" })
    }
    @Test fun aNullIsNoWordOnTheBoard() {
        val r=report().put("calls",JSONArray(listOf(JSONObject().put("who",JSONObject.NULL).put("company",JSONObject.NULL).put("what","견적 독촉").put("since",JSONObject.NULL))))
            .put("check",JSONArray(listOf(JSONObject().put("what","서류").put("who",JSONObject.NULL))))
        val b=MorningBoard.read(r,day)
        assertEquals("",b.calls[0].who);assertEquals("",b.calls[0].name);assertEquals("",b.calls[0].since);assertEquals("",b.check[0].who)
        assertFalse(KakaoReport.webData(r,false).toString().contains("null"))
        val t=report().put("today",JSONArray(listOf(JSONObject().put("id","a").put("what","견적서").put("who",JSONObject.NULL).put("since",JSONObject.NULL).put("status",JSONObject.NULL))))
            .put("yesterday",JSONArray(listOf(JSONObject().put("who",JSONObject.NULL).put("what","단가 이야기"))))
        assertFalse(KakaoReport.webData(t,false).toString().contains("null"))
        assertFalse(KakaoReport.compose(t,picture=false).chat.any { "null" in it.text })
    }
    @Test fun theWebCapComesFromTheConfigAndStaysInRange() = runBlocking {
        assertEquals(2000,KakaoReport.WEB_FRAGMENT_MAX);assertEquals(2000,KakaoReport.webMaxIn(null))
        assertEquals(3500,KakaoReport.webMaxIn(JSONObject().put(KakaoReport.WEB_MAX_KEY,3500)))
        for(bad in listOf<Any>(999,6001,"3500",3500.5,true)) assertEquals(2000,KakaoReport.webMaxIn(JSONObject().put(KakaoReport.WEB_MAX_KEY,bad)))
        assertEquals(3000,kr.callbrief.pipeline.KakaoConfig.webMaxOf("""{"kakao":{"webMax":3000}}"""))
        assertNull(kr.callbrief.pipeline.KakaoConfig.webMaxOf("""{"kakao":{"webMax":500}}"""));assertNull(kr.callbrief.pipeline.KakaoConfig.webMaxOf(null))
        val st=SecureSettings(app)
        kr.callbrief.pipeline.KakaoConfig.apply(st,"""{"power":{"budgetMin":40},"kakao":{"webMax":4000}}""")
        assertEquals(4000,KakaoReport.webMaxIn(st.snapshot()))
        val beat=PhoneStatus.build(PhoneStatus.Input(1_000L,"v4.4",1070,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(st.snapshot()))).getJSONObject("kakao")
        assertEquals(4000,beat.getInt("webMax"))
        // The send uses it: a big board fits a 4,000 cap uncut.
        KakaoReport.webBase={ "https://example.github.io/ieum-app/report/" };listOn(ListSender())
        assertNull(KakaoReport.send(app,withBoard(tagged(8)),KakaoReport.SOURCE_ROUTINE))
        assertEquals(0L,settings().getLong(KakaoReport.LAST_WEB_CUT))
        kr.callbrief.pipeline.KakaoConfig.apply(st,"""{"power":{"budgetMin":40}}""")
        assertEquals("no block, the default",2000,KakaoReport.webMaxIn(st.snapshot()));assertFalse(st.snapshot().has(KakaoReport.WEB_MAX_KEY))
    }

    // ---- v7.1 (user 12/28): the draft for the client's meeting ----
    private fun client(vararg lines:String,at:String="10:00")=JSONObject().put("at",at)
        .put("lines",JSONArray(lines.map { JSONObject().put("text",it).put("src",JSONArray(listOf("changed[0]"))) }))
    private val said=arrayOf("전면 색판은 다시 시공합니다.","승강기 검사는 11월 27~29일이 목표입니다.")
    private fun meeting(n:Int=8)=tagged(n).put("client",client(*said))
    /** Answers a text by [fail] (null: it goes). */
    private class ClientSender(val fail:(KakaoReport.Message.Text)->String?={ null }):KakaoReport.Sender {
        val sent=mutableListOf<KakaoReport.Message>();val tried=mutableListOf<KakaoReport.Message>()
        override suspend fun uploadImage(png:ByteArray):String?="https://k.kakaocdn.net/img/t.png"
        override suspend fun send(message:KakaoReport.Message,imageUrl:String?):String? {
            tried+=message
            if(message is KakaoReport.Message.Text) fail(message)?.let { return it }
            sent+=message;return null
        }
    }
    private fun clientOn(sender:ClientSender,mode:String?=null):ClientSender {
        SecureSettings(app).update { it.remove(KakaoReport.PICTURE);if(mode!=null) it.put(ClientDraft.SWITCH,mode) }
        KakaoReport.senderFactory={ sender };KakaoReport.tagPng={ _,tag -> tag.toByteArray() };return sender }
    private fun textsOf(l:List<KakaoReport.Message>)=l.filterIsInstance<KakaoReport.Message.Text>()
    private fun beat()=PhoneStatus.build(PhoneStatus.Input(1_000L,"v7.1",1103,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(settings()))).getJSONObject("kakao").getJSONObject("client")

    @Test fun theClientDraftIsReadOrLeftOutWhole() {
        fun drop(vararg l:String)=ClientDraft.read(JSONObject().put("client",client(*said,*l))).let { assertNull(it.draft);it.drop }
        assertEquals(said.toList(),ClientDraft.read(meeting()).draft!!.lines)
        assertEquals(ClientDraft.Read(null),ClientDraft.read(tagged(3)));assertEquals(ClientDraft.Read(null),ClientDraft.read(null))
        assertEquals("SHAPE",ClientDraft.read(JSONObject().put("client","글")).drop);assertEquals("SHAPE",ClientDraft.read(JSONObject().put("client",client())).drop)
        assertEquals("SHAPE",drop("시공 예정"));assertEquals("SHAPE",drop("가".repeat(69)+"니다"));assertEquals("SHAPE",drop(*Array(5) { "시공합니다." }))
        assertEquals("three texts","SHAPE",ClientDraft.read(JSONObject().put("client",client(*Array(5) { "가".repeat(65)+"합니다." }))).drop)
        for(l in listOf("비용은 1,450만 원입니다.","10% 늘어납니다.","천만 원이 더 듭니다.","기성을 정리했습니다.","추가 비용은 천오백 정도입니다.","비용이 두 배로 늘어납니다.")) assertEquals(l,"MONEY",drop(l))
        assertEquals("REASON",drop("실이 달라 다시 시공합니다."));assertEquals("NUMBER",drop("두께는 1450입니다."))
        assertEquals("MASK",drop("010-1234-5678로 연락합니다."))
        for(l in listOf("자재 차가 하루 5대 들어옵니다.","검사는 2월 초입니다.","10시 30분에 시작합니다.","1/27~29 검사입니다.","색이 달라집니다.","색상을 확인해 주시면 시공합니다.","2단계 공사를 시작합니다.","14:00에 시작합니다.","두 배관을 다시 시공합니다."))
            assertNotNull(l,ClientDraft.read(JSONObject().put("client",client(l))).draft)
        assertEquals("a time it cannot read is left out","",ClientDraft.read(JSONObject().put("client",client(*said,at="10시"))).draft!!.at)
    }
    @Test fun theDraftIsPackedInWholeNumberedLines() {
        val d=ClientDraft.Draft("",List(4) { "가".repeat(60)+"합니다." })
        val t=ClientDraft.texts(d)
        assertEquals(2,t.size);assertTrue(t.all { KakaoReport.length(it)<=KakaoReport.LIMIT })
        assertEquals(d.numbered,t.flatMap { it.split("\n") });assertTrue(t[1].startsWith("3. ") || t[1].startsWith("4. "))
        for(mode in listOf(ClientDraft.ON,ClientDraft.GUIDE)) {
            val g=ClientDraft.guide(day,d.copy(at="10:00"),mode)
            assertTrue(g.startsWith("[발주처 회의 11/7(토) 10:00] 말씀드릴 것 초안\n"));assertTrue(ClientDraft.LEFT_OUT in g);assertTrue(KakaoReport.length(g)<=KakaoReport.LIMIT) }
        assertTrue(ClientDraft.guide(day,d,ClientDraft.ON).startsWith("[발주처 회의 11/7(토)] "))
    }
    @Test fun theDraftFollowsTheReportWithoutAButton() = runBlocking {
        val sender=clientOn(ClientSender())
        assertNull(KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE))
        assertEquals("two bubbles, the guide, the draft",4,sender.sent.size)
        val (guide,draft)=textsOf(sender.sent)
        assertEquals(KakaoReport.HOME_LINK,guide.link);assertEquals(KakaoReport.NO_LINK,draft.link)
        assertEquals("1. ${said[0]}\n2. ${said[1]}",draft.text)
        val s=settings()
        assertEquals("the report's own count",2L,s.getLong(KakaoReport.LAST_TEXTS));assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT))
        val b=beat();assertEquals(day.toString(),b.getString("day"));assertEquals(2,b.getInt("texts"));assertEquals("on",b.getString("mode"))
        assertTrue(b.isNull("error") && b.isNull("drop"));assertFalse(Regex("[가-힣]").containsMatchIn(b.toString()))
        // Once a day, and the test send never carries it.
        assertEquals(KakaoReport.ALREADY_SENT,KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE));assertEquals(4,sender.sent.size)
    }
    @Test fun aDraftThatDoesNotGoIsNoFailedMorning() = runBlocking {
        val sender=clientOn(ClientSender { if(it.link==KakaoReport.NO_LINK) "SEND_API_X" else null })
        assertNull(KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE))
        val drafts=textsOf(sender.tried).filter { it.text.startsWith("1. ") }
        assertEquals("tried twice, never with the app's button",listOf(KakaoReport.NO_LINK,KakaoReport.NO_LINK),drafts.map { it.link })
        val s=settings()
        assertEquals(1L,s.getLong(PipelineSettingsKeys.KAKAO_SENT_COUNT));assertEquals(0L,s.optLong(PipelineSettingsKeys.KAKAO_FAILED_COUNT,0))
        assertEquals("",s.getString(PipelineSettingsKeys.KAKAO_LAST_ERROR));assertEquals(0L,s.optLong(KakaoReport.PLAIN_RETRIED,0))
        assertEquals(1,beat().getInt("texts"));assertEquals("SEND_API_X",beat().getString("error"))
        assertTrue(s.getBoolean(PipelineSettingsKeys.KAKAO_LINKED))
    }
    @Test fun withoutTheGuideThereIsNoDraftAndADeadTokenTakesTheLinkDown() = runBlocking {
        val sender=clientOn(ClientSender { "TOKEN_INVALID" })
        assertNull(KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE))
        assertEquals(1,textsOf(sender.tried).size);assertEquals(0,beat().getInt("texts"));assertFalse(settings().getBoolean(PipelineSettingsKeys.KAKAO_LINKED))
    }
    @Test fun aDraftCutOffHalfWayIsNotSentAgain() = runBlocking {
        val sender=clientOn(ClientSender { if(it.link==KakaoReport.NO_LINK) throw kotlinx.coroutines.CancellationException("stopped") else null })
        assertTrue(runCatching { KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(ClientDraft.CUT_OFF,beat().getString("error"));val n=sender.tried.size
        assertEquals(KakaoReport.ALREADY_SENT,KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE));assertEquals(n,sender.tried.size)
    }
    @Test fun aMorningThatDidNotGoTakesTheDraftWithTheNextTry() = runBlocking {
        // One to-do: the report itself is texts. Nothing goes the first time.
        var up=false
        val sender=clientOn(ClientSender { if(up) null else "SEND_API_X" })
        assertNotNull(KakaoReport.send(app,JSONObject(one.toString()).put("client",client(*said)),KakaoReport.SOURCE_ROUTINE))
        assertTrue(textsOf(sender.tried).none { it.text.startsWith("[발주처 회의") });assertTrue(beat().isNull("day"))
        up=true
        assertNull(KakaoReport.send(app,JSONObject(one.toString()).put("client",client(*said)),KakaoReport.SOURCE_ROUTINE))
        assertEquals(1,textsOf(sender.sent).count { it.text.startsWith("[발주처 회의") });assertEquals(2,beat().getInt("texts"))
    }
    @Test fun whereTheDraftDoesNotGo() = runBlocking {
        val phone=clientOn(ClientSender())
        assertNull(KakaoReport.send(app,meeting(),KakaoReport.SOURCE_PHONE));assertTrue(textsOf(phone.sent).none { "발주처" in it.text })
        SecureSettings(app).update { it.remove(PipelineSettingsKeys.REPORT_DAY) }
        val off=clientOn(ClientSender(),ClientDraft.OFF)
        assertNull(KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE));assertTrue(textsOf(off.sent).isEmpty());assertEquals("off",beat().getString("mode"))
        SecureSettings(app).update { it.remove(PipelineSettingsKeys.REPORT_DAY) }
        val guide=clientOn(ClientSender(),ClientDraft.GUIDE)
        assertNull(KakaoReport.send(app,meeting(),KakaoReport.SOURCE_ROUTINE));assertEquals(listOf(KakaoReport.HOME_LINK),textsOf(guide.sent).map { it.link })
        SecureSettings(app).update { it.remove(PipelineSettingsKeys.REPORT_DAY) }
        val bad=clientOn(ClientSender(),ClientDraft.ON)
        assertNull(KakaoReport.send(app,tagged(8).put("client",client("비용은 1,450만 원입니다.")),KakaoReport.SOURCE_ROUTINE))
        assertTrue(textsOf(bad.sent).isEmpty());assertEquals("MONEY",beat().getString("drop"))
        ReportFetch.sourceFactory=null
        assertEquals("the web view knows nothing of it",KakaoReport.webData(tagged(8),false).toString(),KakaoReport.webData(meeting(),false).toString())
    }
    @Test fun homeReadsTodaysDraftUnlessItIsOff() {
        val s=JSONObject().put(ReportFetch.REPORT_BODY,meeting().toString())
        assertEquals("10:00",ClientDraft.today(s,day)!!.at);assertNull(ClientDraft.today(s,day.plusDays(1)))
        assertNotNull(ClientDraft.today(s.put(ClientDraft.SWITCH,ClientDraft.GUIDE),day));assertNull(ClientDraft.today(s.put(ClientDraft.SWITCH,ClientDraft.OFF),day))
        assertNull(ClientDraft.today(JSONObject().put(ReportFetch.REPORT_BODY,"{broken"),day))
    }

    // ---- v7.1.1: a tidy that ended after the phone's own report ----
    private fun at(h:Int,m:Int)=day.atTime(h,m).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
    private fun now(h:Int,m:Int) { val t=at(h,m);KakaoReport.clock={ t };ReportFetch.clock={ t } }
    private fun inbox(body:JSONObject?)=Inbox { _,_ -> if(body==null) ReportFetch.Response(404,null,null) else ReportFetch.Response(200,body.toString(),"\"l\"") }
        .also { i -> ReportFetch.sourceFactory={ i } }
    /** 06:00: the phone's own report went, with [told] of [calls] calls analysed (and room for five lines). */
    private fun phoneWent(told:Int,calls:Int=35) {
        now(6,0)
        SecureSettings(app).update { it.put(PipelineSettingsKeys.REPORT_DAY,day.toString()).put(PipelineSettingsKeys.REPORT_SOURCE,"phone")
            ReportCoverage.note(it,day,CallRecordStore.DayCoverage(calls,told,calls-told,0,0),minOf(told,5),"phone",at(6,0),true) }
    }
    @Test fun aLateReportFillsHomeAndGoesOnceMoreWhenThePhoneFellShort() = runBlocking {
        val sender=clientOn(ClientSender());phoneWent(1);now(6,48)
        val none=inbox(null);assertFalse(ReportFetch.late(app));assertEquals(1,none.asked.size);assertTrue(sender.sent.isEmpty())
        now(8,48);inbox(meeting());assertTrue(ReportFetch.late(app))
        assertNotNull(ReportFetch.today(app,day));assertNotNull(ClientDraft.today(settings(),day))
        val t=textsOf(sender.sent)
        assertEquals(KakaoReport.LATE_LINE,(sender.sent.first() as KakaoReport.Message.Text).text)
        assertEquals("the draft goes once, with the report",1,t.count { it.text.startsWith("1. ${said[0]}") })
        assertEquals("routine",settings().getString(PipelineSettingsKeys.REPORT_SOURCE));assertEquals(2,beat().getInt("texts"))
        val r=PhoneStatus.build(PhoneStatus.Input(1_000L,"v7.1.1",1104,0,null,5,6,"READY","","",12,v35=PhoneStatus.v35(settings()))).getJSONObject("report")
        assertEquals(at(8,48),r.getLong("lateMs"))
        // Never again that day: neither read nor sent.
        val n=sender.tried.size;val again=inbox(meeting());assertFalse(ReportFetch.late(app));assertTrue(again.asked.isEmpty());assertEquals(n,sender.tried.size)
    }
    @Test fun aLateReportAfterAFullPhoneReportSendsTheDraftAlone() = runBlocking {
        val sender=clientOn(ClientSender());phoneWent(24,24);now(7,48);inbox(meeting())
        assertTrue(ReportFetch.late(app))
        assertEquals("the guide and the draft",2,sender.sent.size);assertEquals("phone",settings().getString(PipelineSettingsKeys.REPORT_SOURCE))
        assertEquals(2,beat().getInt("texts"))
    }
    @Test fun afterNineOrOnceTheMeetingBeganItStandsOnHomeOnly() = runBlocking {
        val sender=clientOn(ClientSender());phoneWent(1);now(9,48);inbox(meeting())
        assertTrue(ReportFetch.late(app));assertTrue(sender.tried.isEmpty())
        assertNotNull(ClientDraft.today(settings(),day));assertEquals(ClientDraft.LATE,beat().getString("error"));assertEquals("phone",settings().getString(PipelineSettingsKeys.REPORT_SOURCE))
        SecureSettings(app).update { it.remove(ReportFetch.REPORT_BODY);it.remove(ClientDraft.LAST) }
        phoneWent(24,24);now(8,48);inbox(tagged(8).put("client",client(*said,at="08:30")))
        assertTrue(ReportFetch.late(app));assertTrue(sender.tried.isEmpty());assertEquals(ClientDraft.LATE,beat().getString("error"))
    }
    @Test fun aLateReportThatDoesNotGoStillFillsHome() = runBlocking {
        val sender=clientOn(ClientSender { "SEND_API_X" });phoneWent(1);now(8,48);inbox(tagged(8))
        assertTrue(ReportFetch.late(app));assertTrue(sender.sent.isEmpty());assertEquals("only the first text was tried",2,sender.tried.size)
        assertNotNull(ReportFetch.today(app,day));assertEquals("phone",settings().getString(PipelineSettingsKeys.REPORT_SOURCE))
        assertEquals("SEND_API_X",settings().getString(PipelineSettingsKeys.KAKAO_LAST_ERROR))
        // Nothing went, so the next look before 09:00 tries again; one that went is not made twice.
        val up=clientOn(ClientSender());now(8,58);assertTrue(ReportFetch.late(app));assertEquals(KakaoReport.LATE_LINE,(up.sent.first() as KakaoReport.Message.Text).text)
        assertEquals("routine",settings().getString(PipelineSettingsKeys.REPORT_SOURCE));assertFalse(ReportFetch.late(app))
    }
    @Test fun aLateReportThatDiesHalfWayIsNotMadeTwice() = runBlocking {
        clientOn(ClientSender { throw kotlinx.coroutines.CancellationException("stopped") });phoneWent(1);now(7,48);inbox(meeting())
        assertTrue(runCatching { ReportFetch.late(app) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        val sender=clientOn(ClientSender());now(8,3);assertFalse(ReportFetch.late(app));assertTrue(sender.tried.isEmpty());assertNotNull(ReportFetch.today(app,day))
    }
    @Test fun aLateReportAfterTheMeetingBeganGoesWithoutTheDraft() = runBlocking {
        val sender=clientOn(ClientSender());phoneWent(1);now(8,48);inbox(tagged(8).put("client",client(*said,at="08:30")))
        assertTrue(ReportFetch.late(app));assertEquals("routine",settings().getString(PipelineSettingsKeys.REPORT_SOURCE))
        assertTrue(textsOf(sender.sent).none { it.text.startsWith("[발주처 회의") });assertEquals(ClientDraft.LATE,beat().getString("error"))
    }
    @Test fun whenALateReportIsLookedFor() {
        val s=JSONObject().put(PipelineSettingsKeys.KAKAO_LINKED,true)
        assertNull("the chain still runs",ReportFetch.lateDue(s,at(6,30)));assertEquals("nothing went all morning",day,ReportFetch.lateDue(s,at(9,0)))
        s.put(PipelineSettingsKeys.REPORT_DAY,day.toString()).put(PipelineSettingsKeys.REPORT_SOURCE,"phone")
        assertEquals(day,ReportFetch.lateDue(s,at(6,30)));assertNull(ReportFetch.lateDue(s,at(18,0)))
        assertNull("the next day is its own",ReportFetch.lateDue(s,at(6,30)+86_400_000L))
        assertNull(ReportFetch.lateDue(JSONObject(s.toString()).put(ReportFetch.REPORT_BODY,meeting().toString()),at(9,30)))
        assertEquals("read, KakaoTalk still to come",day,ReportFetch.lateDue(JSONObject(s.toString()).put(ReportFetch.REPORT_BODY,meeting().toString()),at(6,30)))
        assertNull(ReportFetch.lateDue(JSONObject(s.toString()).put(ReportFetch.REPORT_BODY,meeting().toString()).put(ReportFetch.LATE_DAY,day.toString()),at(6,30)))
        assertNull(ReportFetch.lateDue(JSONObject(s.toString()).put(PipelineSettingsKeys.MORNING_KAKAO,false),at(6,30)))
        assertNull(ReportFetch.lateDue(JSONObject(s.toString()).put(PipelineSettingsKeys.KAKAO_LINKED,false),at(6,30)))
    }
}
