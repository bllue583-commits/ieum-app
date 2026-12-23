package kr.callbrief.pipeline

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import kr.callbrief.IeumApplication
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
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

/** Where each report opens and what it carries (v6.7: no button on the morning report), and the [다 됐어요] button a report posted
 * before v6.7 may still have (r8-6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotificationActionsTest:ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val manager get()=app.getSystemService(NotificationManager::class.java)
    private fun morning()=shadowOf(manager).allNotifications.single { it.channelId==CallDigestWork.CHANNEL }
    private fun text(n:Notification)=n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    /** The press of an old report's button for [i], as v6.6 posted it. */
    private fun press(i:CallTodoItem)=NotificationActions.doneIntent(app,i.id,i.revision)
    private fun item(id:String,title:String,created:Long)=CallTodoItem(id,title,"","open",3,"가나건설",created)

    private val open=mutableListOf<CallTodoItem>()
    private val completed=mutableListOf<String>()

    @Before fun fake() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        open.clear();completed.clear()
        open+=listOf(item("a","견적서 보내기",2_000),item("b","도면 다시 받기",1_000)) // v3.5 r15-3: the latest request leads (C-12)
        NotificationActions.read={ _ -> open.toList() }
        TaskActions.completeIo={ _,it -> completed+=it.id+":"+it.revision;open.removeAll { o -> o.id==it.id } }
    }
    @After fun reset() { NotificationActions.resetForTest();TaskActions.resetIo();IeumApplication.shutdown() }

    @Test fun theMorningReportHasNoButtonAndItsLockScreenNoItem() {
        CallDigestNotifier.post(app,CallDigestSchedule.MORNING,CallDigestText.morning(open,CallUi.today()))
        val n=morning()
        assertTrue(n.actions.isNullOrEmpty())
        assertEquals("[가나건설] 견적서 보내기",n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(text(n),text(n).contains("도면 다시 받기"))
        assertEquals(Notification.VISIBILITY_PRIVATE,n.visibility)
        val public=n.publicVersion.extras
        assertEquals("오늘 챙길 일이 있어요",public.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("잠금을 풀면 내용이 보여요",public.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test fun aPressOnAnOldReportFinishesItsItemAndPostsNothingAgain() {
        CallDigestNotifier.post(app,CallDigestSchedule.MORNING,CallDigestText.morning(open,CallUi.today()))
        val i=press(open.first())
        assertTrue(NotificationActions.handle(app,i))
        assertEquals(listOf("a:3"),completed)
        assertEquals("the report goes and does not come back",0,manager.activeNotifications.size)
        assertFalse("a second press does nothing more",NotificationActions.handle(app,i))
        // An old copy whose item is already done (in the app) or changed since writes nothing either.
        open.add(0,item("c","전화 다시 하기",500).copy(revision=9))
        assertFalse(NotificationActions.handle(app,NotificationActions.doneIntent(app,"c",8)))
        assertEquals(listOf("a:3"),completed);assertEquals(0,manager.activeNotifications.size)
    }

    @Test fun aFailedWriteKeepsTheButtonForAnotherTry() {
        TaskActions.completeIo={ _,_ -> error("disk") }
        CallDigestNotifier.post(app,CallDigestSchedule.MORNING,CallDigestText.morning(open,CallUi.today()))
        val i=press(open.first())
        assertFalse(NotificationActions.handle(app,i))
        assertEquals("the report stays",1,manager.activeNotifications.size)
        TaskActions.completeIo={ _,it -> completed+=it.id;open.removeAll { o -> o.id==it.id } }
        assertTrue("the same button again, after the failure",NotificationActions.handle(app,i))
    }

    @Test fun reportsOpenTheOneActivityWithTheirScreenAndDay() {
        val day=CallUi.today().minusDays(1).atTime(12,0).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
        CallDigestNotifier.post(app,CallDigestSchedule.EVENING,CallDigestText.Message("어제 통화","본문"),day)
        CallDigestNotifier.post(app,CallDigestSchedule.MORNING,CallDigestText.morning(open,CallUi.today()))
        CallDigestNotifier.post(app,"call",CallDigestText.Message("통화 정리","본문"),day,callId="rec1")
        fun opens(title:String)=shadowOf(shadowOf(manager).allNotifications.single { it.extras.getCharSequence(Notification.EXTRA_TITLE)==title }.contentIntent).savedIntent
        val e=opens("어제 통화");val m=opens("[가나건설] 견적서 보내기");val c=opens("통화 정리")
        listOf(e,m,c).forEach { assertEquals(MainActivity::class.java.name,it.component!!.className) }
        assertEquals("CALLS",e.getStringExtra(MainActivity.EXTRA_SCREEN));assertEquals(day,e.getLongExtra(MainActivity.EXTRA_DAY_MS,0))
        assertEquals("TASKS",m.getStringExtra(MainActivity.EXTRA_SCREEN));assertFalse(m.hasExtra(MainActivity.EXTRA_DAY_MS))
        assertEquals("rec1",c.getStringExtra(MainActivity.EXTRA_CALL_ID));assertEquals(day,c.getLongExtra(MainActivity.EXTRA_DAY_MS,0))
        // No report has a button.
        assertTrue(shadowOf(manager).allNotifications.single { it.extras.getCharSequence(Notification.EXTRA_TITLE)=="어제 통화" }.actions.isNullOrEmpty())
    }

    @Test fun receiverIsRegisteredAndNotExported() {
        val info=app.packageManager.getReceiverInfo(android.content.ComponentName(app,NotificationActionReceiver::class.java),0)
        assertFalse(info.exported)
    }

    /** With the real store: an old report's button finishes its item. */
    @Test fun realStoreItemIsFinishedFromTheNotification() {
        NotificationActions.resetForTest();TaskActions.resetIo()
        PreviewSeed.ensure(app)
        val store=IeumApplication.store(app)
        val before=store.openTodos();assertTrue(before.size>=2)
        val first=CallDigestText.ranked(before,CallUi.today()).first();val id=first.id
        assertTrue(NotificationActions.handle(app,press(first)))
        val after=IeumApplication.store(app).openTodos()
        assertFalse(after.any { it.id==id });assertEquals(before.size-1,after.size)
    }
}
