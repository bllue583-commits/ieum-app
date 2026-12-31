package kr.callbrief.pipeline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import kr.callbrief.IeumApplication
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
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

/** v6.7 (design v6.6-v7.0 5-2): each notice ends once, on the day it was posted; what is up for 6 hours is left; blocked ones are
 * not posted; and only sums go up. Made-up items only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotifLedgerTest:ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val manager get()=app.getSystemService(NotificationManager::class.java)!!
    private val hour=3_600_000L
    private val day=LocalDate.of(2026,11,4)
    private fun at(h:Int,m:Int=0,d:LocalDate=day)=d.atTime(h,m).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
    private var now=0L
    @Before fun setup() { now=at(8);NotifLedger.clock={ now } }
    @After fun tearDown() { NotifLedger.resetForHost();NotificationActions.resetForTest();TaskActions.resetIo();IeumApplication.shutdown() }

    // ---- the ledger -------------------------------------------------------------------------------------------------
    private fun JSONObject.count(kind:String,d:LocalDate=day)=optJSONObject("days")?.optJSONObject(d.toString())?.optJSONObject(kind)?.let { c ->
        listOf("posted","tap","dismiss","left","off").joinToString("/") { c.optLong(it).toString() } } ?: "none"
    private fun JSONObject.post(kind:String,slot:String,ms:Long,active:Set<String>?=emptySet(),shown:Boolean=true,lowered:Boolean=false,fresh:Boolean=false)=
        apply { NotifLedger.post(this,kind,slot,ms,shown,lowered,active,fresh) }

    @Test fun aNoticeEndsOnceByWhatComesFirst() {
        val o=JSONObject().post("evening","e#1",at(18))
        assertEquals("1/0/0/0/0",o.count("evening"))
        NotifLedger.end(o,"e#1",NotifLedger.TAP,at(18,5));NotifLedger.end(o,"e#1",NotifLedger.DISMISS,at(18,6))
        assertEquals("1/1/0/0/0",o.count("evening"))
        NotifLedger.end(o,"never#1",NotifLedger.TAP,at(18,7));assertEquals("1/1/0/0/0",o.count("evening"))
    }
    @Test fun sixHoursUnansweredIsLeftAndCountsOnTheDayItWasPosted() {
        val o=JSONObject().post("evening","e#1",at(20));val next=day.plusDays(1)
        NotifLedger.sweep(o,setOf("e#1"),at(20)+6*hour-1);assertEquals("1/0/0/0/0",o.count("evening"))
        NotifLedger.sweep(o,setOf("e#1"),at(20)+6*hour)
        assertEquals("1/0/0/1/0",o.count("evening"));assertEquals("none",o.count("evening",next))
        NotifLedger.end(o,"e#1",NotifLedger.TAP,at(8,0,next));assertEquals("a late tap adds nothing","1/0/0/1/0",o.count("evening"))
        // Tapped late with no sweep in between: left all the same.
        val p=JSONObject().post("evening","e#1",at(18));NotifLedger.end(p,"e#1",NotifLedger.TAP,at(8,0,next));assertEquals("1/0/0/1/0",p.count("evening"))
    }
    @Test fun oneTheAppTookAwayEndsAsNothing() {
        val o=JSONObject().post("remind","r#1",at(13))
        NotifLedger.sweep(o,emptySet(),at(13)+1_000);assertTrue("just posted",o.getJSONObject("up").has("r#1"))
        NotifLedger.sweep(o,emptySet(),at(14));assertFalse(o.getJSONObject("up").has("r#1"));assertEquals("1/0/0/0/0",o.count("remind"))
    }
    @Test fun anUpdateOfTheSameNoticeIsNoNewOneButTomorrowsIs() {
        val o=JSONObject().post("followup","f#7",at(9)).post("followup","f#7",at(9,10),setOf("f#7"));assertEquals("1/0/0/0/0",o.count("followup"))
        val next=day.plusDays(1);o.post("followup","f#7",at(9,0,next),setOf("f#7"))
        assertEquals("1/0/0/1/0",o.count("followup"));assertEquals("1/0/0/0/0",o.count("followup",next))
        val c=JSONObject().post("card","callcard#0",at(9),null,fresh=true).post("card","callcard#0",at(9,1),null,fresh=true);assertEquals("a new call","2/0/0/0/0",c.count("card"))
    }
    @Test fun aBlockedNoticeIsOffAndALoweredOneIsBoth() {
        val o=JSONObject().post("status","s#1",at(9),shown=false);assertEquals("0/0/0/0/1",o.count("status"));assertNull(o.optJSONObject("up"))
        o.post("status","s#1",at(10),lowered=true);assertEquals("1/0/0/0/2",o.count("status"))
    }
    @Test fun theHeartbeatIsSevenDaysOfSums() {
        val s=JSONObject().put(NotifLedger.KEY,JSONObject().post("evening","e#1",at(18)).post("evening","e#1",at(18,0,day.minusDays(6))+0,emptySet()).post("card","c#0",at(9,0,day.minusDays(7))).toString())
        assertEquals("""{"evening":{"posted":2,"tap":0,"dismiss":0,"left":0,"off":0}}""",NotifLedger.heartbeat(s,at(20)).toString())
        assertEquals("{}",NotifLedger.heartbeat(JSONObject(),now).toString());assertEquals("{}",NotifLedger.heartbeat(JSONObject().put(NotifLedger.KEY,"broken"),now).toString())
    }

    // ---- the app's notices ------------------------------------------------------------------------------------------
    private fun beat()=NotifLedger.heartbeat(SecureSettings(app).snapshot(),now)
    private fun sum(kind:String)=beat().optJSONObject(kind)?.let { c -> listOf("posted","tap","dismiss","left","off").joinToString("/") { c.getInt(it).toString() } } ?: "none"
    private fun evening()=CallDigestNotifier.post(app,CallDigestSchedule.EVENING,CallDigestText.Message("제목","글",emptyList()))
    private fun shown():Notification=shadowOf(manager).allNotifications.single()
    private fun allow()=shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

    @Test fun aReportSwipedAwayIsCountedAndItsKeepsNoWords() {
        allow();evening();assertEquals("1/0/0/0/0",sum("evening"))
        val swipe=shadowOf(shown().deleteIntent).savedIntent
        assertEquals(NotifLedger.ACTION_DISMISSED,swipe.action)
        assertTrue(NotificationActions.handle(app,swipe))
        assertEquals("1/0/1/0/0",sum("evening"))
        val kept=SecureSettings(app).snapshot().getString(NotifLedger.KEY);assertFalse(kept,kept.contains("제목"))
    }
    @Test fun aTapCarriesItsSlot() {
        allow();evening();val open=shadowOf(shown().contentIntent).savedIntent
        NotifLedger.tapped(app,open.getStringExtra(NotifLedger.EXTRA_SLOT)!!);assertEquals("1/1/0/0/0",sum("evening"))
    }
    @Test fun withoutThePermissionOrTheChannelItIsOff() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(evening());assertEquals("0/0/0/0/1",sum("evening"))
        allow();manager.createNotificationChannel(NotificationChannel("off","off",NotificationManager.IMPORTANCE_NONE))
        NotifLedger.posting(app,NotifLedger.REMIND,"r#1","off",NotificationManager.IMPORTANCE_DEFAULT);assertEquals("0/0/0/0/1",sum("remind"))
        manager.createNotificationChannel(NotificationChannel("low","low",NotificationManager.IMPORTANCE_LOW))
        NotifLedger.posting(app,NotifLedger.REMIND,"r#2","low",NotificationManager.IMPORTANCE_DEFAULT);assertEquals("1/0/0/0/2",sum("remind"))
    }
    @Test fun theHeartbeatEndsWhatWasLeft() {
        allow();evening();now+=6*hour;NotifLedger.settle(app);assertEquals("1/0/0/1/0",sum("evening"))
    }
    @Test fun loudAndQuietMorningsAreTwoKinds() {
        allow();val m=CallDigestText.Message("제목","글",emptyList())
        CallDigestNotifier.post(app,CallDigestSchedule.MORNING,m);assertEquals("1/0/0/0/0",sum("morningLoud"))
        shadowOf(manager).allNotifications;manager.cancelAll();now+=24*hour
        CallDigestNotifier.post(app,CallDigestSchedule.MORNING,m,quiet=true);assertEquals("1/0/0/0/0",sum("morningQuiet"));assertEquals("1/0/0/0/0",sum("morningLoud"))
    }
    /** v7.1.2: the morning notice told again when the client's draft came late. */
    @Test fun aMorningToldAgainOverTheOneStillUpIsNoNewOne() {
        allow();val m=CallDigestText.Message("제목","글",emptyList())
        fun again()=CallDigestNotifier.post(app,CallDigestSchedule.MORNING,m,quiet=true,screen=Screen.HOME)
        CallDigestNotifier.post(app,CallDigestSchedule.MORNING,m);now+=2*hour;again()
        assertEquals("1/0/0/0/0",sum("morningLoud"));assertEquals("none",sum("morningQuiet"))
        NotifLedger.dismissed(app,NotifLedger.slot(CallDigestNotifier.tag(CallDigestSchedule.MORNING),CallDigestNotifier.ID));manager.cancelAll();again()
        assertEquals("1/0/1/0/0",sum("morningLoud"));assertEquals("1/0/0/0/0",sum("morningQuiet"))
    }
}
