package kr.callbrief.pipeline

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kr.callbrief.IeumApplication
import java.util.concurrent.Executors

/** Buttons on the app's notices, handled without opening the app: [메모 남기기] of a call's follow-up notice (r10-2), and the
 * [다 됐어요] button a morning report posted before v6.7 may still carry (v6.7 posts none; to be removed with the next version). */
internal object NotificationActions {
    const val ACTION_DONE="kr.callbrief.action.TASK_DONE"
    const val EXTRA_ITEM="itemId";const val EXTRA_REVISION="revision"
    /** [메모 남기기] on a call's follow-up notice (r10-2, [CallFollowupNotice]): one typed line under [KEY_MEMO] becomes the user's
     * own check item. [EXTRA_RECORD]: the call record when known; [EXTRA_FOLLOWUP]: the notice id. */
    const val ACTION_MEMO="kr.callbrief.action.CALL_MEMO"
    const val KEY_MEMO="memo";const val EXTRA_RECORD="recordId";const val EXTRA_FOLLOWUP="followupId"
    private const val TAG="ieum.notify.action"

    /** The open check items now. Replaceable in tests. */
    internal var read:(Context)->List<CallTodoItem> ={ c -> IeumApplication.store(c).openTodos() }
    internal fun resetForTest() { read={ c -> IeumApplication.store(c).openTodos() };synchronized(handled) { handled.clear() } }

    /** Presses already taken ("id:revision"): a second press of the same button does nothing more. */
    private val handled=HashSet<String>()

    fun doneIntent(context:Context,itemId:String,revision:Long)=Intent(context,NotificationActionReceiver::class.java)
        .setAction(ACTION_DONE).setPackage(context.packageName).putExtra(EXTRA_ITEM,itemId).putExtra(EXTRA_REVISION,revision)

    /** Runs off the main thread. Returns true when this press finished the item (false for a repeated or stale press or a failure).
     * v6.7: the old report goes with the press and is not posted again; after a failure it stays for another try. Never throws. */
    fun handle(context:Context,intent:Intent):Boolean {
        if(intent.action==ACTION_MEMO) return CallFollowupNotice.handleMemo(context,intent)
        if(intent.action==NotifLedger.ACTION_DISMISSED) { intent.getStringExtra(NotifLedger.EXTRA_SLOT)?.let { NotifLedger.dismissed(context,it) };return true }
        if(intent.action!=ACTION_DONE) return false
        val id=intent.getStringExtra(EXTRA_ITEM) ?: return false
        val revision=intent.getLongExtra(EXTRA_REVISION,-1L)
        val key="$id:$revision"
        if(!synchronized(handled) { handled.add(key) }) return false
        var done=false
        try {
            // Only the item as the report showed it: done already (in the app, or by an earlier press) or changed since means nothing to do.
            val item=read(context).firstOrNull { it.id==id && it.revision==revision }
            if(item!=null) {
                TaskActions.completeIo(context,OpenItem(item.id,item.title,item.due,item.status,item.revision,"",null,item.company,item.createdMs,item.aiNote,item.tentative))
                done=true
                // v3.7 r17-3: counted and written now (this worker thread; the process may end soon after the press).
                UseStats.add(UseStats.TASK_DONE);UseStats.flush(context)
            }
            context.getSystemService(NotificationManager::class.java).cancel(CallDigestNotifier.tag(CallDigestSchedule.MORNING),CallDigestNotifier.ID)
        } catch(e:Exception) {
            Log.w(TAG,"not done: ${e.javaClass.simpleName}") // class only, never a title
            synchronized(handled) { handled.remove(key) } // the button stays, a later press tries again
        }
        return done
    }
}

/** Registered in the manifest (not exported); only the report's own PendingIntent reaches it. */
class NotificationActionReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val app=context.applicationContext ?: context
        val pending=goAsync()
        // One at a time: two quick presses are taken in order, and the second finds the item done.
        worker.execute { try { NotificationActions.handle(app,intent) } finally { runCatching { pending?.finish() } } }
    }
    private companion object { val worker=Executors.newSingleThreadExecutor { r -> Thread(r,"ieum-notify-action").apply { isDaemon=true } } }
}
