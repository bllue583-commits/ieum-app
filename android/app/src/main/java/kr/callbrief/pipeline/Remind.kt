package kr.callbrief.pipeline

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kr.callbrief.IeumApplication
import kr.callbrief.R
import kr.callbrief.SecureSettings
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.Executors

/** v6.4 (design v6.1-v6.5, 약속 시각 전 한 줄): one line before an agreed time. The nearest one only is set as an alarm; [check] is
 * the whole of it, run by the alarm and after anything that may change the list (a results pass, the night, the heartbeat, a
 * restart): it reads the open items again, tells what is due and sets the next alarm. Goes out counting only (`remind.mode`
 * "count"): it wakes and counts, and shows nothing. Nothing is asked of the user and nothing about an item is written. */
internal object Remind {
    const val OFF="off";const val COUNT="count";const val ON="on"
    /** Settings: {mode, leadMin}, the parts app/config.json gave. */
    const val SWITCH="remindSwitch"
    /** Settings: {known[], told[], passed[], held[], at, day, n} (item ids with a date and time, no words), the counts [COUNTS] and
     * missed{[MISSED]}. passed: not to be told any more (too short, missed, over the day's number). */
    const val STATE="remindState"
    val COUNTS=listOf("would","shown","late","inCall","capped","inexact","blocked","fired","short","afterHour","changedAfter")
    /** Appointments known in time whose hour came untold: the phone was in a call, or did not wake. */
    val MISSED=listOf("inCall","late")
    val LEADS=listOf(30,60,90)
    const val ACTION="kr.callbrief.action.REMIND"
    const val CHANNEL="ieum.remind";const val CHANNEL_NAME="이음 약속";const val TAG="ieum.remind"
    /** Agreed times told of, and the earliest moment of a day one is told (KST). */
    val FROM:LocalTime=LocalTime.of(7,30);val TO:LocalTime=LocalTime.of(21,0);val EARLIEST:LocalTime=LocalTime.of(7,0)
    private const val MIN=60_000L
    /** First known inside the lead time: told at once only with more than this left. */
    const val SHORT_MS=20*MIN
    /** Appointments this close after the first go into one notice. */
    const val GROUP_MS=60*MIN
    const val PER_DAY=5
    const val LATE_MS=10*MIN
    /** During a call it looks again after this long. */
    const val CALL_RETRY_MS=3*MIN
    private const val LOG="ieum.remind"

    // ---- the switch ---------------------------------------------------------------------------------------------------
    private fun json(v:Any?):JSONObject?=when(v) { is JSONObject -> v;is String -> runCatching { JSONObject(v) }.getOrNull();else -> null }
    /** What of [text]'s `remind` is usable; null when there is nothing. */
    fun of(text:String?):JSONObject? {
        val r=json(text)?.optJSONObject("remind") ?: return null
        val out=JSONObject()
        (r.opt("mode") as? String)?.takeIf { it==OFF || it==COUNT || it==ON }?.let { out.put("mode",it) }
        (r.opt("leadMin") as? Int)?.takeIf { it in LEADS }?.let { out.put("leadMin",it) }
        return out.takeIf { it.length()>0 }
    }
    /** From the heartbeat's read of app/config.json. A missing or unusable part keeps its value. */
    fun apply(settings:SecureSettings,text:String?) {
        val want=of(text) ?: return
        val now=json(settings.snapshot().opt(SWITCH)) ?: JSONObject();val next=JSONObject(now.toString());want.keys().forEach { next.put(it,want.get(it)) }
        if(next.toString()!=now.toString()) settings.update { it.put(SWITCH,next.toString()) }
    }
    fun mode(s:JSONObject):String=json(s.opt(SWITCH))?.optString("mode")?.takeIf { it==OFF || it==ON } ?: COUNT
    fun leadMin(s:JSONObject):Int=json(s.opt(SWITCH))?.optInt("leadMin",60)?.takeIf { it in LEADS } ?: 60

    // ---- the plan (pure) ----------------------------------------------------------------------------------------------
    /** One open item with an agreed time. [key]: the item at that time: moved to another time it is told of again. */
    data class Appt(val id:String,val title:String,val who:String?,val atMs:Long,val recordId:String?=null,val callMs:Long?=null) {
        private val at get()=Instant.ofEpochMilli(atMs).atZone(CallRecordStore.KST)
        val time:String get()=at.toLocalTime().toString().take(5)
        val key:String get()="$id@${at.toLocalDate()} $time"
    }
    fun appt(i:OpenItem):Appt? {
        val time=LocalTime.parse(DueTime.clean(i.dueTime) ?: return null)
        if(i.status=="needs_confirmation" || i.tentative || time<FROM || time>TO) return null
        val day=runCatching { LocalDate.parse(i.due.trim()) }.getOrNull() ?: return null
        return Appt(i.id,i.title,i.company?.takeIf { it.isNotBlank() } ?: CallRecordStore.noNumber(i.counterpart),day.atTime(time).atZone(CallRecordStore.KST).toInstant().toEpochMilli(),i.recordId,i.callMs)
    }
    /** [leadMin] before, not before [EARLIEST] of that day. */
    fun tellAt(atMs:Long,leadMin:Int):Long=maxOf(atMs-leadMin*MIN,Instant.ofEpochMilli(atMs).atZone(CallRecordStore.KST).toLocalDate().atTime(EARLIEST).atZone(CallRecordStore.KST).toInstant().toEpochMilli())
    /** [groups]: what to tell now, one notice each. [next]: the next moment to wake; null: nothing ahead. */
    class Step(val groups:List<List<Appt>>,val next:Long?)
    /** [told]: keys told already. [known]: keys seen before their moment: those are told also when woken late, up to the agreed
     * time; one first seen inside its lead time only with more than [SHORT_MS] left. */
    fun step(list:List<Appt>,told:Set<String>,known:Set<String>,now:Long,leadMin:Int):Step {
        val left=list.filter { it.key !in told && it.atMs>now }.sortedBy { it.atMs }.toMutableList()
        val groups=ArrayList<List<Appt>>()
        while(true) {
            val first=left.firstOrNull { tellAt(it.atMs,leadMin)<=now && (it.key in known || it.atMs-now>SHORT_MS) } ?: break
            val group=left.filter { it.atMs>=first.atMs && it.atMs<=first.atMs+GROUP_MS };groups+=group;left-=group.toSet()
        }
        return Step(groups,left.map { tellAt(it.atMs,leadMin) }.filter { it>now }.minOrNull())
    }

    // ---- words --------------------------------------------------------------------------------------------------------
    /** [locked]: all a locked screen shows. */
    data class Words(val title:String,val text:String,val lines:List<String>,val locked:String)
    fun words(group:List<Appt>):Words {
        fun title(a:Appt)=kr.callbrief.core.PrivacyRules.removePhoneTokens(CallUi.clean(a.title)).trim()
        val first=group.first();val locked="${first.time} 약속이 있어요"
        if(group.size==1) return Words("${first.time} ${title(first)}",first.who.orEmpty(),listOfNotNull(first.who),locked)
        val lines=group.map { a -> "${a.time} ${title(a)}"+(a.who?.let { ", $it" } ?: "") }
        return Words("${first.time}부터 약속 ${group.size}건",lines.first(),lines,locked)
    }

    // ---- the run ------------------------------------------------------------------------------------------------------
    /** Sets the one alarm (null: takes it away). False: an exact one was refused and a loose one set. Replaceable in tests. */
    @Volatile internal var alarm:(Context,Long?)->Boolean=::setAlarm
    @Volatile internal var show:(Context,List<Appt>)->Boolean=::post
    @Volatile internal var drop:(Context,String)->Unit=::cancel
    internal fun resetForTest() { alarm=::setAlarm;show=::post;drop=::cancel }
    private val lock=Any()
    private fun strings(o:JSONObject,k:String):Set<String> = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty().toSet()

    /** Tells what is due and sets the next alarm. Off the main thread. Never throws. */
    fun check(context:Context,db:CallRecordStore?=null,now:Long=System.currentTimeMillis(),fired:Boolean=false,inCall:()->Boolean={ OpenUpdate.inCall(context) }) { synchronized(lock) { runCatching {
        val app=context.applicationContext ?: context
        val settings=SecureSettings(CallPipelineStartup.storage(app));val s=settings.snapshot()
        val old=json(s.opt(STATE)) ?: JSONObject();val o=JSONObject(old.toString())
        val had=o.optLong("at",0)
        fun arm(at:Long?) { if(at==null) { if(had>0) alarm(app,null);o.remove("at") } else { if(!alarm(app,at) && at!=had) add(o,"inexact");o.put("at",at) } }
        fun save() { if(o.toString()!=old.toString()) settings.update { it.put(STATE,o.toString()) } }
        if(mode(s)==OFF) { arm(null);listOf("known","held").forEach(o::remove);save();return }
        if(fired) add(o,"fired")
        val today=CallRecordStore.kstDay(now).toString();val lead=leadMin(s)
        val list=(db ?: IeumApplication.store(CallPipelineStartup.storage(app))).appointments(today).mapNotNull(::appt)
        // Keys of past days go; so the state holds only what is still ahead.
        fun keep(k:String)=strings(o,k).filter { it.substringAfterLast('@')>=today }.toSet()
        val told=keep("told").toMutableSet();val passed=keep("passed").toMutableSet()
        val live=list.map { it.key }.toSet()
        // Known in time, and its hour came untold: counted once. (Of a past day: it stood at the last look.)
        val before=strings(o,"known")-told-passed;val heldBefore=strings(o,"held")
        (before.filter { it.substringAfterLast('@')<today }+list.filter { it.atMs<=now && it.key in before }.map { it.key }).forEach { k -> missed(o,if(k in heldBefore) "inCall" else "late");passed+=k }
        // Told, and then moved, taken back or finished before its hour: the notice goes too.
        told.filter { it !in live && atOf(it).let { t -> t!=null && t>now } }.forEach { k -> told-=k;add(o,"changedAfter");if(mode(s)==ON) runCatching { drop(app,k) } }
        val known=before.filter { it in live }.toMutableSet();val held=heldBefore.filter { it in live }.toMutableSet()
        val step=step(list,told+passed,known,now,lead)
        val telling=step.groups.flatten().map { it.key }.toSet()
        list.filter { it.atMs>now && it.atMs-now<=SHORT_MS && tellAt(it.atMs,lead)<=now && it.key !in known && it.key !in told && it.key !in passed && it.key !in telling }.forEach { passed+=it.key;add(o,"short") }
        // Heard of only when its hour was over: said in a call and analysed after it.
        list.filter { it.atMs<=now && it.key !in told && it.key !in passed }.forEach { passed+=it.key;add(o,"afterHour") }
        known+=list.filter { tellAt(it.atMs,lead)>now }.map { it.key }
        fun note() { mapOf("told" to told,"passed" to passed,"known" to known-told-passed,"held" to held-told-passed).forEach { (k,v) -> if(v.isEmpty()) o.remove(k) else o.put(k,JSONArray(v.sorted())) } }
        if(step.groups.isNotEmpty() && inCall()) {
            // After the call, if the time has not come by then.
            val waiting=step.groups.flatten().map { it.key }
            if(waiting.any { it !in held }) add(o,"inCall")
            held+=waiting;known+=waiting;note();arm(listOfNotNull(now+CALL_RETRY_MS,step.next).min());save();return
        }
        val open=mode(s)==ON || step.groups.isEmpty() || runCatching { canShow(app) }.getOrDefault(false)
        val show=ArrayList<List<Appt>>()
        for(g in step.groups) {
            if(o.optString("day")!=today) o.put("day",today).put("n",0)
            val firstKnown=g.firstOrNull { tellAt(it.atMs,lead)<=now && it.key in known }
            if(firstKnown!=null && g.none { it.key in held } && now-tellAt(firstKnown.atMs,lead)>LATE_MS) add(o,"late")
            if(o.optInt("n",0)>=PER_DAY) { passed+=g.map { it.key };add(o,"capped");continue }
            told+=g.map { it.key }
            o.put("n",o.optInt("n",0)+1);add(o,"would")
            if(mode(s)==ON) show+=g else if(!open) add(o,"blocked")
        }
        // Written down before anything is shown: stopped in between, a notice is lost rather than told twice.
        note();arm(step.next);save()
        if(show.isNotEmpty()) { show.forEach { g -> add(o,if(runCatching { Remind.show(app,g) }.getOrDefault(false)) "shown" else "blocked") };settings.update { it.put(STATE,o.toString()) } }
    }.onFailure { Log.w(LOG,"not checked: ${it.javaClass.simpleName}") } } }
    private fun missed(o:JSONObject,k:String) { val m=o.optJSONObject("missed") ?: JSONObject().also { o.put("missed",it) };m.put(k,m.optLong(k,0)+1) }
    /** The moment in an [Appt.key]. */
    private fun atOf(key:String):Long?=runCatching { java.time.LocalDateTime.parse(key.substringAfterLast('@').replace(' ','T')).atZone(CallRecordStore.KST).toInstant().toEpochMilli() }.getOrNull()
    private fun add(o:JSONObject,k:String) { o.put(k,o.optLong(k,0)+1) }

    // ---- Android ------------------------------------------------------------------------------------------------------
    private fun setAlarm(app:Context,at:Long?):Boolean {
        val m=app.getSystemService(AlarmManager::class.java) ?: return false
        val pi=PendingIntent.getBroadcast(app,0,Intent(app,RemindReceiver::class.java).setAction(ACTION).setPackage(app.packageName),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if(at==null) { m.cancel(pi);return true }
        // Inexact alarms may come an hour late or, in Doze, later: a line an hour before would come at the agreed time.
        try { if(Build.VERSION.SDK_INT<31 || m.canScheduleExactAlarms()) { m.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pi);return true } } catch(e:SecurityException) { Log.w(LOG,"exact alarm refused") }
        m.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pi)
        return false
    }
    /** Notifications are allowed and this channel, if it is made already, is not switched off. */
    private fun canShow(app:Context):Boolean {
        if(Build.VERSION.SDK_INT>=33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return false
        val m=app.getSystemService(NotificationManager::class.java) ?: return false
        return m.areNotificationsEnabled() && m.getNotificationChannel(CHANNEL)?.importance!=NotificationManager.IMPORTANCE_NONE
    }
    private fun cancel(app:Context,key:String) { app.getSystemService(NotificationManager::class.java)?.cancel(TAG,key.hashCode()) }
    /** False when notifications or this channel are switched off (nothing was shown). */
    private fun post(app:Context,group:List<Appt>):Boolean {
        val m=app.getSystemService(NotificationManager::class.java) ?: return false
        m.createNotificationChannel(NotificationChannel(CHANNEL,CHANNEL_NAME,NotificationManager.IMPORTANCE_DEFAULT).apply { lockscreenVisibility=Notification.VISIBILITY_PRIVATE })
        if(!canShow(app)) { NotifLedger.off(app,NotifLedger.REMIND);return false }
        val w=words(group);val one=group.singleOrNull()?.takeIf { it.recordId!=null };val id=group.first().key.hashCode();val slot=NotifLedger.slot(TAG,id)
        // A locked phone may be set to show everything: then the notice itself carries the time only.
        val locked=app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked==true
        val left=group.last().atMs-System.currentTimeMillis()
        // One item: the page of the call it came from, where it stands; several: the check list.
        val open=(if(one!=null) MainActivity.intent(app,Screen.CALLS,dayMs=one.callMs,callId=one.recordId) else MainActivity.intent(app,Screen.TASKS)).putExtra(NotifLedger.EXTRA_SLOT,slot)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val content=PendingIntent.getActivity(app,id,open,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        NotifLedger.posting(app,NotifLedger.REMIND,slot,CHANNEL,NotificationManager.IMPORTANCE_DEFAULT)
        m.notify(TAG,id,NotifLedger.watch(app,Notification.Builder(app,CHANNEL),slot).setSmallIcon(R.drawable.ic_stat_ieum).setContentTitle(if(locked) w.locked else w.title).setContentIntent(content)
            .setAutoCancel(true).setOnlyAlertOnce(true).setLocalOnly(true).setCategory(Notification.CATEGORY_REMINDER)
            .apply { if(!locked) setContentText(w.text).setStyle(Notification.BigTextStyle().setBigContentTitle(w.title).bigText(w.lines.joinToString("\n"))) }
            // Gone at the agreed time.
            .apply { if(left>0) setTimeoutAfter(left) }
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            // Lock screen: the time only, no name and no job.
            .setPublicVersion(Notification.Builder(app,CHANNEL).setSmallIcon(R.drawable.ic_stat_ieum).setContentTitle(w.locked).build()).build())
        return true
    }

    // ---- the heartbeat ------------------------------------------------------------------------------------------------
    /** `remind{mode, would, shown, late, inCall, capped, inexact, blocked, fired, short, afterHour, changedAfter, missed{inCall, late}, pastOnArrival}`: numbers and
     * the switch's word. pastOnArrival (v6.7): the last week's times agreed for the day of the call that were over when its result came. */
    fun heartbeat(s:JSONObject,now:Long=System.currentTimeMillis()):JSONObject { val o=json(s.opt(STATE));val m=o?.optJSONObject("missed")
        fun n(v:Any?)=(v as? Number)?.toLong() ?: 0L
        return JSONObject().put("mode",mode(s)).apply { COUNTS.forEach { put(it,n(o?.opt(it))) } }.put("missed",JSONObject().apply { MISSED.forEach { put(it,n(m?.opt(it))) } }).put(DueTime.PAST,DueTime.week(s.opt(DueTime.KEY),DueTime.PAST,CallRecordStore.kstDay(now))) }
}

/** Woken by [Remind]'s own alarm only (not exported). */
class RemindReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent?) {
        if(intent?.action!=Remind.ACTION) return
        val app=context.applicationContext ?: context
        val pending=goAsync()
        worker.execute { try { Remind.check(app,fired=true) } finally { runCatching { pending?.finish() } } }
    }
    private companion object { val worker=Executors.newSingleThreadExecutor { r -> Thread(r,"ieum-remind").apply { isDaemon=true } } }
}
