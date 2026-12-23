package kr.callbrief.pipeline

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.co.callsummary.core.android.AndroidSqlPort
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
import java.time.LocalTime

/** v6.4 (design v6.1-v6.5, 약속 시각 전 한 줄): when it tells, what it leaves alone, one alarm at a time, and that it goes out
 * counting only. Made-up jobs only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RemindTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private lateinit var settings:SecureSettings
    private val day=LocalDate.of(2026,11,4)
    private fun at(time:String,d:LocalDate=day)=d.atTime(LocalTime.parse(time)).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
    private var alarms=ArrayList<Long?>()
    private var shown=ArrayList<List<Remind.Appt>>()
    private var dropped=ArrayList<String>()
    private var exact=true
    private fun <T> sql(work:(AndroidSqlPort)->T):T=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use(work)
    @Before fun setup() {
        context=RuntimeEnvironment.getApplication();settings=SecureSettings(context)
        sql { p -> p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision) VALUES('rec1',?,'g1','d1','d1.wav','audio/wav',1,1,1,1,1,1)",GeneralLocalStore.OWNER)
            null } }
        store { } // the columns
        Remind.alarm={ _,t -> alarms+=t;exact };Remind.show={ _,g -> shown+=g;true };Remind.drop={ _,k -> dropped+=k }
    }
    @After fun tearDown() { Remind.resetForTest() }
    private fun <T> store(work:(CallRecordStore)->T):T=CallRecordStore(context){ at("06:00") }.use(work)
    private fun item(id:String,title:String,time:String?,due:String=day.toString(),status:String="open")=sql { p -> p.transaction {
        p.execute("INSERT OR REPLACE INTO workflow_items(id,recording_id,case_id,kind,title,edition,due_text,status,revision,source_key,evidence_quote,created_ms,due_time) VALUES(?,'rec1',NULL,'TODO',?,'',?,?,1,NULL,'q',1,?)",id,title,due,status,time);null } }
    private fun check(time:String,inCall:Boolean=false,d:LocalDate=day,fired:Boolean=false)=store { Remind.check(context,it,at(time,d),fired) { inCall } }
    private fun missed()=beat().getJSONObject("missed").let { it.getInt("inCall") to it.getInt("late") }
    private fun allow()=shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    private fun mode(m:String)=Remind.apply(settings,"""{"remind":{"mode":"$m"}}""")
    private fun beat()=Remind.heartbeat(settings.snapshot())
    private fun titles()=shown.map { g -> g.map { it.title } }

    // ---- pure -------------------------------------------------------------------------------------------------------
    private fun a(id:String,time:String)=Remind.Appt(id,id,null,at(time))
    @Test fun theMomentIsTheLeadBeforeAndNeverBeforeSeven() {
        assertEquals(at("13:00"),Remind.tellAt(at("14:00"),60));assertEquals(at("12:30"),Remind.tellAt(at("14:00"),90));assertEquals(at("07:00"),Remind.tellAt(at("07:30"),60))
        val s=Remind.step(listOf(a("x","14:00"),a("y","16:00")),emptySet(),emptySet(),at("08:00"),60)
        assertTrue(s.groups.isEmpty());assertEquals(at("13:00"),s.next)
        assertEquals("a@2026-11-04 14:00",a("a","14:00").key)
    }
    @Test fun firstHeardInsideTheHourOnlyWithMoreThanTwentyMinutes() {
        val x=a("x","14:00")
        assertEquals(1,Remind.step(listOf(x),emptySet(),emptySet(),at("13:39"),60).groups.size)
        assertEquals(0,Remind.step(listOf(x),emptySet(),emptySet(),at("13:40"),60).groups.size)
        assertEquals("known before: up to the time",1,Remind.step(listOf(x),emptySet(),setOf(x.key),at("13:55"),60).groups.size)
        assertEquals("never after it",0,Remind.step(listOf(x),emptySet(),setOf(x.key),at("14:00"),60).groups.size)
        assertEquals("once",0,Remind.step(listOf(x),setOf(x.key),setOf(x.key),at("13:00"),60).groups.size)
    }
    @Test fun withinAnHourOneNotice() {
        val l=listOf(a("x","14:00"),a("y","15:00"),a("z","15:01"));val s=Remind.step(l,emptySet(),l.map { it.key }.toSet(),at("13:00"),60)
        assertEquals(listOf(listOf("x","y")),s.groups.map { g -> g.map { it.id } });assertEquals(at("14:01"),s.next)
    }
    @Test fun theWordsAndTheLockedScreen() {
        val one=Remind.words(listOf(Remind.Appt("i","3층 타설 일정 확인 010-1234-5678","가나건재",at("14:00"))))
        assertEquals("14:00 3층 타설 일정 확인",one.title);assertEquals("가나건재",one.text);assertEquals("14:00 약속이 있어요",one.locked)
        val two=Remind.words(listOf(Remind.Appt("i","타설 확인","가나건재",at("14:00")),Remind.Appt("j","계약서 작성",null,at("14:30"))))
        assertEquals("14:00부터 약속 2건",two.title);assertEquals(listOf("14:00 타설 확인, 가나건재","14:30 계약서 작성"),two.lines);assertEquals("14:00 약속이 있어요",two.locked)
    }

    // ---- with the store -----------------------------------------------------------------------------------------------
    @Test fun itGoesOutCountingAndShowsNothing() {
        item("i1","타설 확인","14:00");check("08:00")
        assertEquals(listOf<Long?>(at("13:00")),alarms);assertEquals("count",beat().getString("mode"))
        check("13:00");assertTrue(shown.isEmpty());assertEquals(1,beat().getInt("would"));assertEquals(0,beat().getInt("shown"));assertEquals(0,beat().getInt("late"))
        assertNull("nothing ahead: the alarm goes",alarms.last());check("13:10");assertEquals("once",1,beat().getInt("would"))
        assertFalse(Regex("[가-힣]").containsMatchIn(settings.snapshot().optString(Remind.STATE)+beat()))
    }
    @Test fun onItShowsOnceAndSetsTheNext() {
        mode("on");item("i1","타설 확인","14:00");item("i2","계약서 작성","17:00");check("08:00");check("13:00")
        assertEquals(listOf(listOf("타설 확인")),titles());assertEquals(at("16:00"),alarms.last());assertEquals(1,beat().getInt("shown"))
        item("i1","타설 확인","18:30");check("13:05");assertEquals("moved: told again at its new time",1,shown.size)
        check("16:00");check("17:30");assertEquals(listOf("타설 확인","계약서 작성","타설 확인"),titles().flatten())
    }
    @Test fun whatIsNotToldOf() {
        mode("on")
        item("c","끝났다고 한 일","14:00",status="needs_confirmation");item("d","끝난 일","14:00",status="done");item("n","시각 없는 일",null)
        item("e","이른 일","07:29");item("l","늦은 일","21:01");item("p","지난 일","14:00",due="2026-11-03");item("w","옛 날짜 글","14:00",due="내일")
        item("h","감춘 일","14:00");settings.update { it.put(AutoClose.SWITCH,"on").put(AutoHide.RULES,"""{"rules":["r1"]}""").put(AutoHide.KEY,"""{"ids":{"h":"r1"}}""") }
        check("06:00");check("13:00");check("20:01")
        assertTrue(titles().toString(),shown.isEmpty());assertTrue(alarms.all { it==null });assertEquals(0,beat().getInt("would"))
    }
    @Test fun finishedBeforeItRingsIsSilentAndTheNextIsSet() {
        mode("on");item("i1","타설 확인","14:00");item("i2","계약서 작성","17:00");check("08:00")
        item("i1","타설 확인","14:00",status="done");check("13:00")
        assertTrue(shown.isEmpty());assertEquals(at("16:00"),alarms.last())
    }
    @Test fun duringACallItWaitsAndOnlyUntilTheTime() {
        mode("on");item("i1","타설 확인","14:00");check("08:00")
        check("13:00",inCall=true);assertTrue(shown.isEmpty());assertEquals(at("13:03"),alarms.last())
        check("13:03",inCall=true);assertEquals("one wait, however long",1,beat().getInt("inCall"))
        check("13:30");assertEquals(1,shown.size);assertEquals("held by the call, not late",0,beat().getInt("late"))
        item("i2","계약서 작성","17:00");check("14:30");check("16:00",inCall=true);check("17:00");assertEquals("past its time",1,shown.size)
    }
    @Test fun wokenLateIsCounted() {
        item("i1","타설 확인","14:00");item("i2","계약서 작성","17:00");check("08:00")
        check("13:10");assertEquals(0,beat().getInt("late"));check("16:11");assertEquals(1,beat().getInt("late"));assertEquals(2,beat().getInt("would"))
    }
    @Test fun fiveADay() {
        mode("on");for(h in 8..19 step 2) item("i$h","일 $h","%02d:00".format(h))
        check("06:00");for(h in 7..18) check("%02d:00".format(h))
        assertEquals(5,shown.size);assertEquals(5,beat().getInt("would"));assertEquals(1,beat().getInt("capped"))
        val next=day.plusDays(1);item("n1","다음 날 일","10:00",due=next.toString());check("06:00",d=next);check("09:00",d=next);assertEquals(6,shown.size)
    }
    @Test fun offTakesTheAlarmAwayAndLooseOnesAreCounted() {
        exact=false;item("i1","타설 확인","14:00");check("08:00");check("09:00");assertEquals("the same alarm counts once",1,beat().getInt("inexact"))
        mode("off");check("10:00");assertNull(alarms.last());check("13:00");assertEquals(0,beat().getInt("would"));assertEquals("off",beat().getString("mode"))
    }

    /** What decides whether it is switched on: an appointment that came and was not told of. */
    @Test fun aMissedOneIsCountedOnceAndWhy() {
        item("i1","타설 확인","14:00");check("08:00");check("14:05");check("14:10");assertEquals("never woken","0 to 1","${missed().first} to ${missed().second}");assertEquals(0,beat().getInt("would"))
        item("i2","계약서 작성","17:00");check("14:30");check("16:00",inCall=true);check("17:00");check("17:03");assertEquals(1 to 1,missed())
        // Known at the last look of a day that is over.
        item("i3","검측","20:00");check("18:00");val next=day.plusDays(1);check("06:00",d=next);check("07:00",d=next);assertEquals(1 to 2,missed())
        // Finished or moved in between: nothing was missed.
        item("n1","레미콘 확인","14:00",due=next.toString());check("08:00",d=next);item("n1","레미콘 확인","14:00",due=next.toString(),status="done");check("14:05",d=next);assertEquals(1 to 2,missed())
    }
    @Test fun wokenByTheAlarmTooShortAndChangedAfterwardsAreCounted() {
        mode("on");item("i1","타설 확인","14:00");check("08:00");check("13:00",fired=true);assertEquals(1,beat().getInt("fired"));assertEquals(1,shown.size)
        item("i2","계약서 작성","13:25");check("13:10");check("13:12");assertEquals("20 minutes or less",1,beat().getInt("short"));assertEquals(1,shown.size)
        item("i1","타설 확인","16:00");check("13:15");assertEquals(1,beat().getInt("changedAfter"));assertEquals(listOf("i1@2026-11-04 14:00"),dropped)
        check("15:00");assertEquals("told at its new time",2,shown.size);check("16:05");assertEquals("past its hour: not changed",1,beat().getInt("changedAfter"));assertEquals(0 to 0,missed())
    }
    @Test fun oneHeardOfOnlyAfterItsHourIsCountedApart() {
        check("08:00");item("i1","타설 확인","14:00");check("14:34");check("15:34");assertEquals(1,beat().getInt("afterHour"));assertEquals(0 to 0,missed());assertEquals(0,beat().getInt("would"))
        item("i2","계약서 작성","17:00");check("15:40");check("16:00");check("17:05");assertEquals("told in time",1,beat().getInt("afterHour"))
    }
    @Test fun countingAlsoSaysWhetherItCouldBeShown() {
        item("i1","타설 확인","14:00");check("08:00");check("13:00");assertEquals(1,beat().getInt("blocked"))
        allow();item("i2","계약서 작성","17:00");check("14:30");check("16:00");assertEquals(1,beat().getInt("blocked"));assertEquals(2,beat().getInt("would"))
    }
    @Test fun aTentativeOneIsNotToldOf() {
        assertNull(Remind.appt(OpenItem("i","타설 확인",day.toString(),"open",1,"",null,tentative=true,dueTime="14:00")));assertNotNull(Remind.appt(OpenItem("i","타설 확인",day.toString(),"open",1,"",null,dueTime="14:00")))
    }

    // ---- Android -------------------------------------------------------------------------------------------------------
    @Test fun oneRealAlarmAndARealNotice() {
        Remind.resetForTest();mode("on")
        allow()
        item("i1","타설 확인","14:00");item("i2","계약서 작성","17:00");check("08:00");check("09:00")
        val am=shadowOf(context.getSystemService(AlarmManager::class.java)!!)
        assertEquals("one at a time",1,am.scheduledAlarms.size);assertEquals(at("13:00"),am.scheduledAlarms.single().triggerAtMs)
        check("13:00")
        val m=context.getSystemService(NotificationManager::class.java)!!;val n=m.activeNotifications.single { it.tag==Remind.TAG }.notification
        assertEquals("14:00 타설 확인",n.extras.getString("android.title"));assertEquals("14:00 약속이 있어요",n.publicVersion.extras.getString("android.title"))
        assertNull(n.publicVersion.extras.getString("android.text"));assertNull("no button to press",n.actions)
        assertTrue("sounds once",n.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE!=0)
        item("i1","타설 확인","15:30");check("13:05");assertTrue("moved: the notice goes",m.activeNotifications.none { it.tag==Remind.TAG })
        shadowOf(context.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(true)
        check("14:30");val l=m.activeNotifications.single { it.tag==Remind.TAG }.notification
        assertEquals("15:30 약속이 있어요",l.extras.getString("android.title"));assertNull(l.extras.getString("android.text"))
        assertEquals(2,beat().getInt("shown"));assertEquals(at("16:00"),am.scheduledAlarms.single().triggerAtMs)
    }
}
