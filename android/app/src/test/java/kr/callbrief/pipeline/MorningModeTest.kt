package kr.callbrief.pipeline

import android.app.Notification
import android.app.NotificationManager
import kr.callbrief.IeumApplication
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.report.KakaoReport
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDate
import java.time.LocalTime

/** v6.9 (design v6.6-v7.0 section 7): out it goes as before; with morning.mode "new" the notice sounds only when it has something to
 * say. Made-up items only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MorningModeTest:ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val settings get()=SecureSettings(app)
    private val manager get()=app.getSystemService(NotificationManager::class.java)!!
    /** A Wednesday. */
    private val day=LocalDate.of(2026,11,4)
    private fun at(t:String,d:LocalDate=day)=d.atTime(LocalTime.parse(t)).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
    private val now get()=at("07:00")
    private fun item(id:String,title:String,created:LocalDate=day.minusDays(1),due:String="",time:String?=null,status:String="open",company:String?=null,tentative:Boolean=false)=
        OpenItem(id,title,due,status,1,"",null,company,at("10:00",created),null,tentative,dueTime=time)
    private fun morning(vararg i:OpenItem,d:LocalDate=day,late:Int=0,update:Boolean=false)=CallDigestText.morningNew(i.toList(),d,at("07:00",d),late,update)
    private var requeued=0
    private fun mode(m:String)=MorningMode.apply(app,settings,"""{"morning":{"mode":"$m"}}""") { requeued++ }
    @After fun tearDown() { KakaoReport.appKey={ "" };NotifLedger.resetForHost();IeumApplication.shutdown() }

    // ---- the switch -------------------------------------------------------------------------------------------------
    @Test fun itGoesOutAsBefore() {
        val s=JSONObject();assertFalse(MorningMode.isNew(s));assertEquals(6,MorningMode.hour(s));assertEquals(6,MorningMode.hour(null))
        assertEquals("""{"mode":"old","hour":6,"eveningRests":false}""",MorningMode.heartbeat(ledger(taps=0),now).toString())
        assertFalse(MorningMode.toldThisMorning(JSONObject().put(PipelineSettingsKeys.LAST_DIGEST_MS,at("06:00")),now))
        // The report's own words know nothing of the new rule.
        assertNull(CallDigestText.morning(emptyList(),day).loud);assertNull(CallDigestText.withLate(CallDigestText.morning(emptyList(),day),2).loud)
    }
    @Test fun onlyAnAllowedWordChangesItAndTheHourMovesWithIt() {
        for(bad in listOf(null,"no json","{}","""{"morning":{}}""","""{"morning":{"mode":"on"}}""","""{"morning":{"mode":true}}""")) MorningMode.apply(app,settings,bad) { requeued++ }
        assertFalse(settings.snapshot().has(MorningMode.SWITCH));mode("old");assertFalse(settings.snapshot().has(MorningMode.SWITCH));assertEquals(0,requeued)
        mode("new");assertEquals(7,MorningMode.hour(settings.snapshot()));assertEquals(1,requeued);mode("new");assertEquals(1,requeued)
        MorningMode.apply(app,settings,"{}") { requeued++ };assertTrue("a missing block keeps it",MorningMode.isNew(settings.snapshot()))
        mode("old");assertEquals(6,MorningMode.hour(settings.snapshot()));assertEquals(2,requeued)
        // An hour picked by hand stays.
        settings.update { it.put(PipelineSettingsKeys.MORNING_HOUR,6) };mode("new");assertEquals(6,MorningMode.hour(settings.snapshot()));assertEquals(2,requeued)
    }
    @Test fun theDayTheHourMovesItIsNotToldTwice() {
        val s=JSONObject().put(MorningMode.SWITCH,"new").put(PipelineSettingsKeys.LAST_DIGEST_MS,at("06:00"))
        assertTrue(MorningMode.toldThisMorning(s,now));assertFalse(MorningMode.toldThisMorning(s,at("07:00",day.plusDays(1))))
        assertFalse("last evening's",MorningMode.toldThisMorning(s.put(PipelineSettingsKeys.LAST_DIGEST_MS,at("19:00",day.minusDays(1))),now))
    }

    // ---- the words and the sound ------------------------------------------------------------------------------------
    @Test fun anAgreedTimeTodayLeads() {
        val m=morning(item("a","견적서 보내기"),item("b","3층 타설 일정 확인",due="2026-11-04",time="14:00",company="가나건설",created=day.minusDays(9)))
        assertEquals("오늘 14:00 3층 타설 일정 확인, 가나건설",m.title);assertEquals("v7.0: what comes next is bold",listOf<String?>("견적서 보내기"),m.names);assertEquals(listOf("견적서 보내기"),m.lines);assertEquals("견적서 보내기",m.text);assertEquals(true,m.loud)
        assertEquals("오늘 챙길 일이 있어요",CallDigestText.publicTitle(CallDigestSchedule.MORNING,m))
    }
    @Test fun elseTheLatestItemMadeSinceYesterday() {
        val m=morning(item("a","옛 견적서",created=day.minusDays(5)),item("b","도면 다시 받기"),item("c","철근 단가 묻기",created=day,tentative=true),item("d","끝난 듯한 일",status="needs_confirmation"))
        assertEquals("철근 단가 묻기, ${CallUi.UNSURE}",m.title);assertEquals(listOf("도면 다시 받기"),m.lines);assertEquals(true,m.loud)
        val one=morning(item("b","도면 다시 받기"));assertEquals("도면 다시 받기" to "챙길 일은 이 하나예요",one.title to one.text)
    }
    @Test fun withoutEitherItComesWithoutASound() {
        val old=morning(item("a","옛 견적서",created=day.minusDays(5)),late=2,update=true)
        assertEquals(CallDigestText.NOTHING_TITLE,old.title);assertEquals(listOf("옛 견적서",CallDigestText.UPDATE_LINE),old.lines);assertEquals(false,old.loud)
        assertEquals("calls summed up late alone",false,morning(late=2).loud);assertEquals(listOf("늦게 정리된 통화 2건"),morning(late=2).lines)
        assertEquals("looks finished",false,morning(item("d","끝난 듯한 일",status="needs_confirmation",due="2026-11-04",time="14:00")).loud)
        assertEquals(CallDigestText.ONLY_FINISHED,morning(item("d","끝난 듯한 일",status="needs_confirmation")).text);assertEquals("체크할 일이 없어요",morning().text)
        assertEquals("over already, asked for long ago",false,CallDigestText.morningNew(listOf(item("b","3층 타설",day.minusDays(9),"2026-11-04","14:00")),day,at("15:00")).loud)
    }
    @Test fun weekendsAndHolidaysAreQuiet() {
        for(d in listOf(LocalDate.of(2026,11,7),LocalDate.of(2026,11,8),LocalDate.of(2026,12,25))) {
            val m=morning(item("a","도면 다시 받기",created=d.minusDays(1)),d=d);assertEquals("$d","도면 다시 받기",m.title);assertEquals("$d",false,m.loud) }
        assertTrue(MorningMode.workday(day))
    }

    // ---- the notice -------------------------------------------------------------------------------------------------
    private fun posted():Notification=shadowOf(manager).allNotifications.single { it.channelId==CallDigestWork.CHANNEL }.also { manager.cancelAll() }
    private fun big(n:Notification)=n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
    @Test fun theSoundIsTheSameWithAndWithoutKakaoAndItsLineComesLast() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val loud=morning(item("a","도면 다시 받기"),item("b","견적서 보내기",created=day.minusDays(4)),late=2);val quiet=morning(late=2)
        assertTrue(CallDigestKakao.postMorning(app,loud));posted().let { assertNull(it.group);assertEquals("견적서 보내기\n늦게 정리된 통화 2건",big(it)) }
        assertTrue(CallDigestKakao.postMorning(app,quiet));assertEquals(CallDigestNotifier.QUIET_GROUP,posted().group)
        KakaoReport.appKey={ "abc123" }
        settings.update { it.put(PipelineSettingsKeys.KAKAO_LINKED,true).put(PipelineSettingsKeys.KAKAO_LAST_SENT_MS,System.currentTimeMillis()) }
        assertTrue(CallDigestKakao.postMorning(app,loud));posted().let { assertNull(it.group);assertEquals("견적서 보내기\n${CallDigestKakao.SENT_LINE}",big(it)) }
        assertTrue(CallDigestKakao.postMorning(app,quiet));assertEquals(CallDigestNotifier.QUIET_GROUP,posted().group)
    }

    /** v7.1.2: the draft for the client's meeting leads here too; this notice's own title is in none of its lines, so it comes below. */
    @Test fun theClientsDraftLeadsAndTheSoundStays() {
        val loud=morning(item("a","도면 다시 받기"),item("b","견적서 보내기",created=day.minusDays(4)));val d=kr.callbrief.pipeline.report.ClientDraft.Draft("10:00",listOf("시공합니다."))
        val m=CallDigestKakao.withDraft(loud,d,inKakao=false,sent=true)
        assertEquals("10:00 회의 초안 1줄",m.title);assertEquals(listOf(CallDigestKakao.DRAFT_HOME,"도면 다시 받기","견적서 보내기",CallDigestKakao.SENT_LINE),m.lines);assertEquals(true,m.loud)
        assertEquals(m.lines,m.big().toString().replace('\u00A0',' ').lines());assertEquals(CallDigestText.DRAFT_PUBLIC,CallDigestText.publicTitle(CallDigestSchedule.MORNING,m))
    }

    // ---- the evening ------------------------------------------------------------------------------------------------
    /** A ledger of [days] days before [day], the evening opened [taps] times. */
    private fun ledger(taps:Int,days:Int=14,mode:String?=null)=JSONObject().apply {
        val d=JSONObject();for(n in 1..days) d.put(day.minusDays(n.toLong()).toString(),JSONObject().put("evening",JSONObject().put("posted",1).put("tap",if(n<=taps) 1 else 0)))
        put(NotifLedger.KEY,JSONObject().put("days",d).toString());mode?.let { put(MorningMode.SWITCH,it) } }
    @Test fun theEveningRestsAfterTwoWeeksHardlyOpened() {
        assertTrue(MorningMode.eveningRests(ledger(2,mode="new"),now));assertFalse(MorningMode.eveningRests(ledger(3,mode="new"),now))
        assertFalse("not two weeks yet",MorningMode.eveningRests(ledger(0,days=13,mode="new"),now))
        assertFalse("no ledger",MorningMode.eveningRests(JSONObject().put(MorningMode.SWITCH,"new"),now));assertFalse("old",MorningMode.eveningRests(ledger(0),now))
        val z=java.time.ZonedDateTime.of(2026,11,4,9,0,0,0,CallRecordStore.KST)
        assertEquals("내일 아침 7시 (체크할 일)",CallUi.nextReport(19,7,z,evening=false));assertEquals("오늘 저녁 7시 (통화 정리)",CallUi.nextReport(19,7,z))
    }
}
