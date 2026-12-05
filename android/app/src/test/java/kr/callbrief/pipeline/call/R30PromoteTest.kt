package kr.callbrief.pipeline.call

import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import android.telephony.TelephonyManager
import android.view.WindowManager
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.ContactCard
import kr.callbrief.pipeline.ContactCards
import kr.callbrief.pipeline.PhoneStatus
import kr.callbrief.pipeline.PipelineSettingsKeys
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/** v4.9 r30-1, r30-2: on Android 16 (API 36) the card's notice asks to be a Live Update (the status bar's chip) with the
 * chip's words; below it nothing changes. The rest of the notice is the same, it goes with the call (either slot), and the
 * phone counts the calls that asked and the ones the system promoted. The host runs SDK 35: the SDK is given ([CallCardOverlay.sdk]).
 * Generated numbers, names and cards only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w360dp-h800dp-xxhdpi",shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R30PromoteTest:ProtectedTextHostTestBase() {
    private val app:android.app.Application get()=RuntimeEnvironment.getApplication()
    private val wm get()=app.getSystemService(WindowManager::class.java)
    private val windows get()=Shadow.extract<ShadowWindowManagerImpl>(wm).views.filterIsInstance<CallCardView>()
    private val nm get()=shadowOf(app.getSystemService(NotificationManager::class.java))
    private val notices get()=nm.allNotifications.filter { it.channelId==CallCardOverlay.CHANNEL }
    private val number="010-3333-4444";private val key="01033334444"
    private val now=System.currentTimeMillis()
    private val day=86_400_000L
    private val posts=mutableListOf<Notification>()
    private var asked=0;private var promoted=0
    private var systemPromotes=true

    private fun card()=ContactCard(key,listOf(ContactCard.Person("pe_3","나은솔","주임",false)),ContactCard.Company("co_3","마바상사","자재"),now-2*day,"in",
        listOf(ContactCard.Recent(now-2*day,"통화","철근은 목요일에 들어와요.")),
        listOf(ContactCard.Task("wf_1","견적서 보내기",now-day,"open",null),ContactCard.Task("wf_2","도면 받기",now-day,"open",null)),emptyList(),emptyList(),now)

    @Before fun setup() {
        CallSession.resetForHost();CallCardOverlay.resetForHost();CardStats.resetForHost()
        CallSession.isPrivate={ _,_ -> false };CallSession.afterCall={ true }
        CallCardOverlay.canDraw={ false };CallCardOverlay.locked={ false };CallCardOverlay.serviceUp={ false }
        CallCardOverlay.outcome={ _,_ -> };CallCardOverlay.onExpanded={};CallCardOverlay.onClosed={ _,_ -> }
        CallCardOverlay.drawnNow={ true };CallCardOverlay.probe={ CardStats.Probe(2,4242,30,false,false,null) }
        CallCardOverlay.onVerdict={ _,_ -> };CallCardOverlay.onFailure={ _,_ -> }
        CallCardOverlay.screenOn={ true };CallCardOverlay.lastExit={ null };CallCardOverlay.onNotice={}
        CallCardOverlay.noticeCheck={ _,_ -> true };CallCardOverlay.onFallbackSeen={};CallCardOverlay.onNoticeAgain={ _,_,_ -> }
        CallCardOverlay.displayOn={ true };CallCardOverlay.channelLoud={ false }
        CallCardOverlay.posted={ n -> synchronized(posts) { posts+=n } }
        CallCardOverlay.promotedCheck={ _,_ -> systemPromotes }
        CallCardOverlay.onPromoteAsked={ synchronized(posts) { asked++ } };CallCardOverlay.onPromoted={ synchronized(posts) { promoted++ } }
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ContactCards.shutdown();ContactCards.clearPending()
        ContactCards.write(app,mapOf(key to card()),replaceAll=true)
    }
    @After fun reset() { CallCardOverlay.resetForHost();CallSession.resetForHost();ContactCards.shutdown();ContactCards.clearPending();CardStats.resetForHost() }

    private fun settle(ms:Long=0) { CallCardOverlay.awaitIdle();shadowOf(Looper.getMainLooper()).idle();if(ms>0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));CallCardOverlay.awaitIdle() }
    private fun ring() { CallSession.onPhoneState(app,TelephonyManager.EXTRA_STATE_RINGING,number);CallCardOverlay.show(app,number,CallSession.State.RINGING) }
    private fun answer() { CallSession.onPhoneState(app,TelephonyManager.EXTRA_STATE_OFFHOOK,number);CallCardOverlay.show(app,number,CallSession.State.OFFHOOK) }
    private fun idle() { CallCardOverlay.show(app,null,CallSession.State.IDLE);CallSession.onPhoneState(app,TelephonyManager.EXTRA_STATE_IDLE,"");settle() }
    private fun asks(n:Notification)=n.extras.getBoolean(CallCardOverlay.EXTRA_REQUEST_PROMOTED_ONGOING,false)
    private fun content(n:Notification)=listOf(n.extras.getCharSequence(Notification.EXTRA_TITLE),n.extras.getCharSequence(Notification.EXTRA_TEXT),
        n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT),n.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT),n.category,n.visibility,
        n.flags and Notification.FLAG_ONGOING_EVENT,n.extras.getBoolean(Notification.EXTRA_SHOW_WHEN,true),n.channelId,n.contentIntent?.let { shadowOf(it).savedIntent.toUri(0) },n.publicVersion?.extras?.getCharSequence(Notification.EXTRA_TITLE)).map { it?.toString() }

    @Test fun api36TheNoticeAsksAndKeepsTheRulesAndItsContent() {
        CallCardOverlay.sdk={ 36 }
        ring();settle(50)
        assertTrue(windows.isEmpty());val n=notices.single()
        assertTrue("asks to be a Live Update",asks(n))
        // The Live Update rules it meets (developer.android.com live-update): ongoing, a title, not colorized, no group summary,
        // no custom view, a standard style (big text), a channel above MIN.
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT!=0)
        assertFalse(n.extras.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank())
        assertFalse("not colorized",n.extras.getBoolean(Notification.EXTRA_COLORIZED,false))
        assertEquals(0,n.flags and Notification.FLAG_GROUP_SUMMARY);assertNull(n.group)
        assertNull(n.contentView);assertNull(n.bigContentView);assertNull(n.headsUpContentView)
        assertEquals(Notification.BigTextStyle::class.java.name,n.extras.getString(Notification.EXTRA_TEMPLATE))
        assertTrue(app.getSystemService(NotificationManager::class.java).getNotificationChannel(CallCardOverlay.CHANNEL).importance>NotificationManager.IMPORTANCE_MIN)
        assertFalse("no time shown",n.extras.getBoolean(Notification.EXTRA_SHOW_WHEN,true))
        val asked36=content(n)
        idle()
        // The same notice below API 36, only without the request.
        CallCardOverlay.sdk={ 35 }
        ring();settle(50)
        val m=notices.single()
        assertFalse("no request below API 36",asks(m))
        assertEquals(asked36,content(m))
        assertEquals(setOf(CallCardOverlay.EXTRA_REQUEST_PROMOTED_ONGOING),n.extras.keySet()-m.extras.keySet())
        idle()
    }

    @Test fun api35NothingAskedNothingCounted() {
        CallCardOverlay.sdk={ 35 }
        ring();settle(50);answer();settle(CallCardOverlay.NOTICE_CHECK_MS*2)
        assertTrue(synchronized(posts) { posts.isNotEmpty() && posts.none(::asks) })
        assertEquals(0,asked);assertEquals(0,promoted)
        idle()
    }

    @Test fun everyDrawingAsksAlsoTheSecondAlertAndTheCountsAreOncePerCall() {
        CallCardOverlay.sdk={ 36 }
        // The check's result goes worker -> main -> worker: one more settle runs the main post the worker made after the last idle.
        ring();settle(50);answer();settle(CallCardOverlay.NOTICE_AGAIN_MS+CallCardOverlay.NOTICE_CHECK_MS*2);settle()
        val all=synchronized(posts) { posts.toList() }
        assertTrue("drawn more than once (r29's alert again too)",all.size>=3);assertTrue(all.all(::asks))
        assertEquals("asked once per call",1,asked);assertEquals("promoted once per call",1,promoted)
        idle()
        // Not promoted by the system (the person or Samsung said no): asked, not promoted.
        systemPromotes=false
        ring();settle(50);settle(CallCardOverlay.NOTICE_CHECK_MS*2);settle()
        assertEquals(2,asked);assertEquals(1,promoted)
        idle()
    }

    @Test fun goneWithTheCallInEitherSlot() {
        CallCardOverlay.sdk={ 36 }
        ring();settle(50);assertEquals(1,notices.size)
        idle();assertTrue("no chip left: the notice goes",nm.allNotifications.isEmpty())
        // The service's slot (the foreground notice): the card's notice takes it, and at the end the service's own quiet notice
        // comes back without the request (no chip left), or the slot goes.
        var up=true;CallCardOverlay.serviceUp={ up }
        ring();settle(50)
        val inSlot=nm.getNotification(null,CallCardService.NOTIFICATION_ID)
        assertEquals(CallCardOverlay.CHANNEL,inSlot.channelId);assertTrue(asks(inSlot))
        idle()
        val back=nm.getNotification(null,CallCardService.NOTIFICATION_ID)
        assertNotNull("the service still runs: its own notice",back);assertEquals(CallCardService.CHANNEL,back.channelId);assertFalse(asks(back))
        assertTrue(notices.isEmpty())
        up=false;app.getSystemService(NotificationManager::class.java).cancelAll()
        ring();settle(50);CallCardOverlay.show(app,null,CallSession.State.OFFHOOK);settle(50)
        idle();assertTrue(nm.allNotifications.isEmpty())
    }

    @Test fun chipWordsAreFactsAndShort() {
        val base=CallCardView.Content.of(card(),now)
        assertEquals("할 일 2건",CallCardOverlay.chipText(base))
        val many=base.copy(noticeTasks=List(3) { "x" },noticeMore=9)
        assertEquals("할일 12건",CallCardOverlay.chipText(many))
        assertEquals("할일 99+",CallCardOverlay.chipText(base.copy(noticeTasks=List(3) { "x" },noticeMore=200)))
        assertEquals("할 일 1건",CallCardOverlay.chipText(base.copy(noticeTasks=listOf("x"),noticeMore=0)))
        // No open item, today's call not sorted out: "오늘 통화".
        val none=base.copy(noticeTasks=emptyList(),noticeMore=0)
        assertEquals("오늘 통화",CallCardOverlay.chipText(none.withRepeat("오늘 09:12 통화(3분), 정리 중이에요")))
        assertEquals("오늘 통화",CallCardOverlay.chipText(CallCardView.Content.repeatOnly("오늘 09:12 통화(3분), 정리 중이에요")))
        // Neither: no words (the icon alone).
        assertNull(CallCardOverlay.chipText(none))
        assertNull(CallCardOverlay.chipText(CallCardView.Content.unknown(null)))
        for(n in listOf(1,9,10,99,100,5000)) {
            val w=CallCardOverlay.chipText(base.copy(noticeTasks=emptyList(),noticeMore=n))!!
            assertTrue("$n: $w",w.length<=6)
        }
        assertTrue(CallCardOverlay.promotes(36));assertTrue(CallCardOverlay.promotes(37));assertFalse(CallCardOverlay.promotes(35))
        // The flag the system sets (android.jar 36: 262144).
        assertTrue(CallCardOverlay.promoted(Notification.FLAG_ONGOING_EVENT or 262144));assertFalse(CallCardOverlay.promoted(Notification.FLAG_ONGOING_EVENT))
    }

    @Test fun heartbeatPromoteKeys() {
        val t0=CardStats.add(JSONObject(),mapOf(CardStats.CALLS to 3,CardStats.PROMOTE_ASKED to 2,CardStats.PROMOTED to 1),now)
        val s=JSONObject().put(PipelineSettingsKeys.CARD_STATS,t0)
        val hb=CardStats.heartbeat(s,now,null,api36=true,canPost=true)!!
        val p=hb.getJSONObject("promote")
        assertTrue(p.getBoolean("api36"));assertTrue(p.getBoolean("canPost"));assertEquals(2,p.getInt("asked"));assertEquals(1,p.getInt("promoted"))
        // Through the heartbeat's filter: numbers and yes/no; canPost not read stays null.
        val out=PhoneStatus.callCardJson(CardStats.heartbeat(s,now,null,api36=false,canPost=null)!!).getJSONObject("promote")
        assertFalse(out.getBoolean("api36"));assertTrue(out.has("canPost") && out.isNull("canPost"));assertEquals(2,out.getInt("asked"))
        assertEquals(setOf("api36","canPost","asked","promoted"),out.keys().asSequence().toSet())
        // A new day: today's counts from zero.
        val next=CardStats.heartbeat(s,now+2*day,null,api36=true,canPost=false)!!.getJSONObject("promote")
        assertEquals(0,next.getInt("asked"));assertEquals(0,next.getInt("promoted"));assertFalse(next.getBoolean("canPost"))
        // Written through CardStats (once per call each, told by the card).
        CardStats.promoteAsked(app);CardStats.promoted(app);CardStats.awaitIdle()
        val stored=CardStats.heartbeat(SecureSettings(app).snapshot(),System.currentTimeMillis())!!.getJSONObject("promote")
        assertEquals(1,stored.getInt("asked"));assertEquals(1,stored.getInt("promoted"))
        assertNull("no API 36 on the host",CardStats.canPostPromoted(app))
    }
}
