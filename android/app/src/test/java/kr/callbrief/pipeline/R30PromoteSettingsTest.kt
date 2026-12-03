package kr.callbrief.pipeline

import android.os.Looper
import android.view.View
import android.widget.TextView
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** v4.9 r30-3: the call card group's one line about Android 16's Live Update, only when API 36 or later says it is off for
 * this app, with the way to its switch (else the app's notification settings). On, not read or below API 36: nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class R30PromoteSettingsTest:ProtectedTextHostTestBase() {
    private fun settle(check:()->Boolean) { repeat(400) { shadowOf(Looper.getMainLooper()).idle();if(check())return;Thread.sleep(10) };fail("UI did not settle") }
    private fun <T:View> tag(a:android.app.Activity,t:String):T? =a.window.decorView.findViewWithTag(t)
    @After fun reset() { CallCardAsk.promoteHook=null }

    private fun open(api36:Boolean,canPost:Boolean?):MainActivity {
        CallCardAsk.promoteHook={ api36 to canPost }
        val a=launchMain(Screen.SETTINGS)
        settle { tag<View>(a,"card_notice_note")!=null }
        return a
    }

    @Test fun theLineOnlyWhenApi36SaysOff() {
        val a=open(true,false)
        assertEquals(CallCardAsk.PROMOTE_OFF,tag<TextView>(a,"card_promote_note")!!.text.toString())
        assertEquals("통화 중 맨 윗줄 표시가 꺼져 있어요. 켜면 통화 중 화면 맨 위에 작은 표시가 뜰 수 있어요.",CallCardAsk.PROMOTE_OFF)
        val b=tag<TextView>(a,"card_promote_allow")!!
        assertEquals("맨 윗줄 표시 켜기",b.text.toString())
        // Below API 36 on the host: the app's notification settings.
        b.performClick()
        val i=shadowOf(a).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,i?.action)
        assertEquals(a.packageName,i?.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
    }
    @Test fun nothingWhenOnNotReadOrBelowApi36() {
        for((api36,canPost) in listOf(true to true,true to null,false to false,false to null)) {
            val a=open(api36,canPost)
            assertNull("$api36 $canPost",tag<View>(a,"card_promote_note"));assertNull(tag<View>(a,"card_promote_allow"))
            a.finish()
        }
        // The real reading on the host (SDK 35): nothing.
        CallCardAsk.promoteHook=null
        assertFalse(CallCardAsk.promoteOff(org.robolectric.RuntimeEnvironment.getApplication()))
    }
}
