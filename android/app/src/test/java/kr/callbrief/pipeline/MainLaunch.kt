package kr.callbrief.pipeline

import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment

/** Starts the one Activity (design G1) on [screen], as a notification would (screen, day and call extras), for the screen tests. */
internal fun launchMain(screen:Screen=Screen.HOME,dayMs:Long?=null,callId:String?=null):MainActivity =
    Robolectric.buildActivity(MainActivity::class.java,MainActivity.intent(RuntimeEnvironment.getApplication(),screen,dayMs,callId)).setup().get()

/** Home for a test that draws a snapshot of its own on it. Opening the app looks for a new version and, when the answer is there,
 * home reads and draws itself once more; that late drawing could take away what the test drew. Here the check never answers. */
internal fun launchQuietHome():MainActivity {
    HomeScreen.checkHook={ _,_ -> }
    return try { launchMain(Screen.HOME) } finally { HomeScreen.checkHook=null }
}
