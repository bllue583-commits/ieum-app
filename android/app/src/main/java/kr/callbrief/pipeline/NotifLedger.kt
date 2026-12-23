package kr.callbrief.pipeline

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kr.callbrief.SecureSettings
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.Executors

/** v6.7 (design v6.6~v7.0 5-2): what became of each notice, as counts of a KST day and kind. A notice ends once, by what comes
 * first: tapped ([TAP]), swiped away ([DISMISS]) or still up [LEFT_MS] after it was posted ([LEFT]); beside them [POSTED] and [OFF]
 * (notifications or its channel off, or the channel set lower than the app made it). One that the app took away itself, or that went
 * with a restart, ends as none of them. Counts belong to the day the notice was posted. Dismissing is not reading.
 *
 * Not seen: a tap on an update notice that opens the system's own screen, a tap on the follow-up notices' bundle, and [LEFT] of
 * the call card's notice (it goes with the call). In the settings ([KEY]): a notice by its slot ([slot], tag and number of the
 * app's own), its kind and time, never a name or a title. The heartbeat carries sums only ([heartbeat]). */
internal object NotifLedger {
    const val KEY="notifLedger"
    const val POSTED="posted";const val TAP="tap";const val DISMISS="dismiss";const val LEFT="left";const val OFF="off"
    private val COUNTS=listOf(POSTED,TAP,DISMISS,LEFT,OFF)
    const val MORNING_LOUD="morningLoud";const val MORNING_QUIET="morningQuiet";const val EVENING="evening";const val CARD="card"
    const val FOLLOWUP="followup";const val REMIND="remind";const val STATUS="status";const val SELF_CHECK="selfCheck";const val UPDATE="update"
    const val LEFT_MS=6*3_600_000L
    /** Days kept: two weeks and today (the evening notice's rule of v6.9 looks at 14 days). The heartbeat sums [SENT_DAYS]. */
    const val DAYS=15L
    const val SENT_DAYS=7L
    /** The slot of the tapped or dismissed notice, in its Intent. */
    const val EXTRA_SLOT="noticeSlot"
    const val ACTION_DISMISSED="kr.callbrief.action.NOTICE_DISMISSED"
    private const val TAG="ieum.notify.ledger"

    @Volatile internal var clock:()->Long={ System.currentTimeMillis() }
    @Volatile internal var background:Boolean=Build.FINGERPRINT!="robolectric"
    private val worker by lazy { Executors.newSingleThreadExecutor { r -> Thread(r,"ieum-notify-ledger").apply { isDaemon=true } } }

    fun slot(tag:String?,id:Int)="${tag.orEmpty()}#$id"

    // ---- where notices are posted, tapped and swiped away -------------------------------------------------------------
    /** Lets [b]'s dismissal be told ([NotificationActionReceiver]). */
    fun watch(context:Context,b:Notification.Builder,slot:String):Notification.Builder =
        b.setDeleteIntent(PendingIntent.getBroadcast(context,slot.hashCode(),Intent(context,NotificationActionReceiver::class.java)
            .setAction(ACTION_DISMISSED).setPackage(context.packageName).putExtra(EXTRA_SLOT,slot),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
    /** Called right before a notice of [kind] goes to [slot] of [channel], which the app made with the importance [want]. An update
     * of a notice still up is no new one, unless [fresh] (the call card's: a new call). Never throws. */
    fun posting(context:Context,kind:String,slot:String,channel:String,want:Int,fresh:Boolean=false) {
        try {
            val m=context.getSystemService(NotificationManager::class.java) ?: return
            val got=if(!m.areNotificationsEnabled()) NotificationManager.IMPORTANCE_NONE else m.getNotificationChannel(channel)?.importance ?: want
            val up=if(fresh) null else active(m)
            write(context) { o,now -> post(o,kind,slot,now,shown=got!=NotificationManager.IMPORTANCE_NONE,lowered=got<want,active=up,fresh=fresh) }
        } catch(e:Exception) { Log.w(TAG,"not counted: ${e.javaClass.simpleName}") }
    }
    /** A notice of [kind] that could not be posted: the app may not show notices. */
    fun off(context:Context,kind:String)=write(context) { o,now -> add(o,day(now),kind,OFF) }
    fun tapped(context:Context,slot:String)=write(context) { o,now -> end(o,slot,TAP,now) }
    fun dismissed(context:Context,slot:String)=write(context) { o,now -> end(o,slot,DISMISS,now) }
    /** Before a heartbeat, on its thread: what has been up for [LEFT_MS] ends, and what is no longer up is forgotten. */
    fun settle(context:Context) {
        val up=runCatching { active(context.getSystemService(NotificationManager::class.java)!!) }.getOrNull() ?: return
        apply(context) { o,now -> sweep(o,up,now) }
    }
    private fun active(m:NotificationManager):Set<String> = m.activeNotifications.map { slot(it.tag,it.id) }.toSet()

    private fun write(context:Context,block:(JSONObject,Long)->Unit) {
        val app=context.applicationContext ?: context
        if(background) runCatching { worker.execute { apply(app,block) } } else apply(app,block)
    }
    private fun apply(context:Context,block:(JSONObject,Long)->Unit) {
        try {
            val settings=SecureSettings(CallPipelineStartup.storage(context));val now=clock()
            fun next(s:JSONObject)=read(s).also { block(it,now);prune(it,now) }.toString()
            val s=settings.snapshot()
            if(next(s)!=read(s).toString()) settings.update { it.put(KEY,next(it)) }
        } catch(e:Exception) { Log.w(TAG,"not written: ${e.javaClass.simpleName}") }
    }

    // ---- the ledger: {"days":{"2026-12-24":{"evening":{"posted":1}}},"up":{"<slot>":{"kind":"evening","at":0}}} -------
    internal fun read(s:JSONObject):JSONObject = runCatching { JSONObject(s.optString(KEY,"{}").ifBlank { "{}" }) }.getOrDefault(JSONObject())
    private fun day(ms:Long)=CallRecordStore.kstDay(ms).toString()
    private fun child(o:JSONObject,k:String)=o.optJSONObject(k) ?: JSONObject().also { o.put(k,it) }
    private fun add(o:JSONObject,day:String,kind:String,what:String) { val c=child(child(child(o,"days"),day),kind);c.put(what,c.optLong(what,0)+1) }

    internal fun post(o:JSONObject,kind:String,slot:String,now:Long,shown:Boolean,lowered:Boolean,active:Set<String>?,fresh:Boolean) {
        if(active!=null) sweep(o,active,now)
        if(!fresh && o.optJSONObject("up")?.has(slot)==true) return // the same notice, updated
        if(lowered || !shown) add(o,day(now),kind,OFF)
        if(!shown) return
        add(o,day(now),kind,POSTED)
        child(o,"up").put(slot,JSONObject().put("kind",kind).put("at",now))
    }
    /** The notice in [slot] ends as [how]; nothing when it has ended already. A tap that comes after [LEFT_MS] is too late. */
    internal fun end(o:JSONObject,slot:String,how:String,now:Long) {
        val up=o.optJSONObject("up") ?: return;val n=up.optJSONObject(slot) ?: return
        up.remove(slot)
        val at=n.optLong("at");add(o,day(at),n.optString("kind"),if(now-at>=LEFT_MS && n.optString("kind")!=CARD) LEFT else how)
    }
    internal fun sweep(o:JSONObject,active:Set<String>,now:Long) {
        val up=o.optJSONObject("up") ?: return
        for(k in up.keys().asSequence().toList()) {
            val at=up.getJSONObject(k).optLong("at")
            // Just posted: the system may not list it yet.
            if(k !in active) { if(now-at !in 0..JUST_MS) up.remove(k) } else if(now-at>=LEFT_MS) end(o,k,LEFT,now)
        }
    }
    private const val JUST_MS=10_000L
    private fun prune(o:JSONObject,now:Long) {
        val first=CallRecordStore.kstDay(now).minusDays(DAYS-1).toString()
        o.optJSONObject("days")?.let { d -> d.keys().asSequence().filter { it<first }.toList().forEach(d::remove) }
    }
    /** The counts of [days] days up to [today], by kind. */
    internal fun sums(s:JSONObject,today:LocalDate,days:Long):Map<String,Map<String,Long>> {
        val out=LinkedHashMap<String,LinkedHashMap<String,Long>>();val d=read(s).optJSONObject("days") ?: return out
        for(n in 0 until days) { val kinds=d.optJSONObject(today.minusDays(n).toString()) ?: continue
            for(k in kinds.keys()) { val c=kinds.optJSONObject(k) ?: continue;val sum=out.getOrPut(k) { LinkedHashMap() }
                COUNTS.forEach { w -> sum[w]=(sum[w] ?: 0L)+c.optLong(w,0) } } }
        return out
    }
    /** Heartbeat `notif{<kind>{posted, tap, dismiss, left, off}}`: the last [SENT_DAYS] days' sums, kinds with any. */
    fun heartbeat(s:JSONObject,now:Long):JSONObject = JSONObject().apply { sums(s,CallRecordStore.kstDay(now),SENT_DAYS).toSortedMap().forEach { (k,c) -> put(k,JSONObject(c)) } }
    internal fun resetForHost() { clock={ System.currentTimeMillis() };background=Build.FINGERPRINT!="robolectric" }
}
