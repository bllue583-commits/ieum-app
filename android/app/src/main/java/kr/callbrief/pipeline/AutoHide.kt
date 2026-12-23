package kr.callbrief.pipeline

import android.content.Context
import android.util.Log
import org.json.JSONObject

/** v6.0 (design v6.0 「조용해진 일은 감추고, 다시 들리면 보인다」): the check items a closing rule holds for are left out of the
 * lists. Their rows are not touched: [ids] is worked out once a night from the analyses ([CallRecordStore.autoCloseQuiet]) and
 * kept in settings, and every list leaves those ids out when it reads. A call that mentions one takes it out of the set at
 * once ([heard]). Off, or a set that cannot be read, means every item shows. Switches: `tasks.autoClose` "on" and
 * `tasks.rules`, `tasks.quietDays`, `tasks.pastDays` of app/config.json; both are needed, and it goes out off. */
internal object AutoHide {
    /** Settings: {day, atMs, err, ids{item id: rule}}, a JSON text. */
    const val KEY="autoCloseHidden"
    /** Settings: {upd, near, talk2, talk1}: hidden items a call brought back, since the first time. */
    const val BACK="autoCloseBack"
    /** Settings: {rules[], quietDays, pastDays}, the parts app/config.json gave. */
    const val RULES="tasksRules"
    private const val TAG="ieum.autohide"
    private val ID=Regex("[A-Za-z0-9_:.\\-]{1,80}")
    private val NAMES=listOf("r1","r2","r3")
    private val WAYS=mapOf(AutoClose.UPD to "upd",AutoClose.NEAR to "near",AutoClose.TALK2 to "talk2",AutoClose.TALK1 to "talk1")

    // ---- the switch ---------------------------------------------------------------------------------------------------
    /** What of [text]'s `tasks` is usable; null when there is nothing. Each part that is missing or not allowed is left out. */
    fun of(text:String?):JSONObject? {
        val t=runCatching { JSONObject(text ?: return null).optJSONObject("tasks") }.getOrNull() ?: return null
        val out=JSONObject()
        t.optJSONArray("rules")?.let { a -> val l=(0 until a.length()).map { a.opt(it) };if(l.all { it in NAMES } && l.toSet().size==l.size) out.put("rules",org.json.JSONArray(l)) }
        (t.opt("quietDays") as? Int)?.takeIf { it in AutoClose.QUIET }?.let { out.put("quietDays",it) }
        (t.opt("pastDays") as? Int)?.takeIf { it in AutoClose.PAST }?.let { out.put("pastDays",it) }
        return out.takeIf { it.length()>0 }
    }
    private fun stored(v:Any?):JSONObject?=when(v) { is JSONObject -> v;is String -> runCatching { JSONObject(v) }.getOrNull();else -> null }
    /** The rules in force: none unless the switch is "on" and the list names them. */
    fun rules(s:JSONObject?):AutoClose.Rules {
        if(AutoClose.mode(s)!=AutoClose.ON) return AutoClose.Rules.NONE
        val o=stored(s?.opt(RULES)) ?: return AutoClose.Rules.NONE
        val l=o.optJSONArray("rules")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        return AutoClose.Rules("r1" in l,if("r2" in l) o.optInt("quietDays",21).takeIf { it in AutoClose.QUIET } ?: 21 else null,
            if("r3" in l) o.optInt("pastDays",7).takeIf { it in AutoClose.PAST } ?: 7 else null)
    }
    /** From the heartbeat's read of app/config.json, after [AutoClose.apply]. A rule that is no longer in force (or the switch)
     * lets its items go at once; a longer number of days works from the next night. */
    fun apply(context:Context,settings:kr.callbrief.SecureSettings,text:String?) {
        val want=of(text)
        if(want!=null) {
            val now=stored(settings.snapshot().opt(RULES)) ?: JSONObject();val next=JSONObject(now.toString());want.keys().forEach { next.put(it,want.get(it)) }
            if(next.toString()!=now.toString()) settings.update { it.put(RULES,next.toString()) }
        }
        val s=settings.snapshot();val had=idsOf(s.opt(KEY));if(had.isEmpty()) return
        val left=allowed(had,rules(s))
        // [had], not [ids]: with the switch already off [ids] may be empty, and the cards of what comes back would stay as they are.
        if(left.size!=had.size) put(context,left,stored(s.opt(KEY)) ?: JSONObject(),had)
    }
    private fun allowed(m:Map<String,String>,r:AutoClose.Rules)=m.filterValues { it=="r1" && r.said || it=="r2" && r.quiet!=null || it=="r3" && r.past!=null }

    // ---- the set ------------------------------------------------------------------------------------------------------
    @Volatile private var held:Pair<Context,Map<String,String>>?=null
    private val lock=Any()
    /** As a new process (tests). */
    internal fun forget() { held=null }
    private fun idsOf(v:Any?):Map<String,String> = stored(v)?.optJSONObject("ids")?.let { o -> o.keys().asSequence().filter { ID.matches(it) }.associateWith { o.optString(it) }.filterValues { it in NAMES } }.orEmpty()
    /** The hidden items now, each with its rule. Read once per process; empty when it cannot be read (then tried again). */
    fun ids(context:Context):Map<String,String> {
        val app=context.applicationContext ?: context
        held?.let { (c,m) -> if(c===app) return m }
        return synchronized(lock) {
            held?.let { (c,m) -> if(c===app) return m }
            runCatching { val s=kr.callbrief.SecureSettings(app).snapshot();allowed(idsOf(s.opt(KEY)),rules(s)) }.onSuccess { held=app to it }.getOrDefault(emptyMap())
        }
    }
    /** Stores [ids] over [old]'s other fields; the cards of every item that came or went are worked out again. */
    private fun put(context:Context,ids:Map<String,String>,old:JSONObject,before:Map<String,String> =ids(context),also:(JSONObject)->Unit={}) {
        val app=context.applicationContext ?: context
        synchronized(lock) {
            val next=JSONObject(old.toString()).put("ids",JSONObject().apply { ids.forEach { (k,v) -> put(k,v) } })
            kr.callbrief.SecureSettings(app).update { it.put(KEY,next.toString());also(it) }
            held=app to ids
        }
        val moved=(before.keys-ids.keys)+(ids.keys-before.keys)
        if(moved.isNotEmpty()) runCatching { val store=kr.callbrief.IeumApplication.store(CallPipelineStartup.storage(app));ContactCards.touch(store) { moved.flatMap { store.cardKeysOfItem(it) } } }
    }
    /** Once a day, before the night's state goes up: works the set out again. During a call: not now. A run that takes too long
     * or fails leaves the set as it was and says so ([heartbeat] err). */
    fun nightly(context:Context,db:CallRecordStore,now:Long,inCall:()->Boolean={ OpenUpdate.inCall(context) },clock:()->Long=android.os.SystemClock::elapsedRealtime) { runCatching {
        val s=kr.callbrief.SecureSettings(context.applicationContext ?: context).snapshot()
        val rules=rules(s);val old=stored(s.opt(KEY)) ?: JSONObject();val day=Telemetry.day(now)
        if(rules.none || old.optString("day")==day) return
        val began=clock()
        val got=try { db.autoCloseQuiet(now,rules) { if(clock()-began>AutoClose.MAX_MS) throw AutoClose.Stopped(AutoClose.SLOW);if(inCall()) throw AutoClose.Stopped(AutoClose.IN_CALL) } }
            catch(e:AutoClose.Stopped) { if(e.code==AutoClose.IN_CALL) return;null } catch(e:Exception) { null }
        val head=JSONObject().put("day",day).put("atMs",now).apply { if(got==null) put("err",AutoClose.FAILED) }
        put(context,got ?: ids(context),head)
    }.onFailure { Log.w(TAG,"not worked out: ${it.javaClass.simpleName}") } }
    /** A call mentioned hidden items ([how]: [AutoClose.mention]): they show again now. */
    fun heard(context:Context,how:Map<String,Int>) { runCatching {
        val now=ids(context);val back=how.filterKeys { it in now };if(back.isEmpty()) return
        val old=stored(kr.callbrief.SecureSettings(context.applicationContext ?: context).snapshot().opt(KEY)) ?: JSONObject()
        put(context,now-back.keys,old) { s -> val n=stored(s.opt(BACK)) ?: JSONObject()
            back.values.forEach { k -> WAYS[k]?.let { n.put(it,n.optLong(it,0)+1) } };s.put(BACK,n.toString()) }
    }.onFailure { Log.w(TAG,"not brought back: ${it.javaClass.simpleName}") } }

    // ---- the heartbeat ------------------------------------------------------------------------------------------------
    /** Added to `autoClose`: mode, hidden{r1,r2,r3} now, back{upd,near,talk2,talk1} so far
     * (talk1 with talk2 in it, as in the count), at (when the set was worked out), hideErr. */
    fun heartbeat(s:JSONObject):JSONObject {
        val o=stored(s.opt(KEY));val ids=allowed(idsOf(o),rules(s)).values;val b=stored(s.opt(BACK))
        return JSONObject().put("mode",AutoClose.mode(s)).put("hidden",JSONObject().apply { NAMES.forEach { r -> put(r,ids.count { it==r }) } })
            .put("back",JSONObject().apply { fun n(k:String)=(b?.opt(k) as? Number)?.toLong() ?: 0L
                WAYS.values.forEach { put(it,n(it)) };put("talk1",n("talk1")+n("talk2")) })
            .put("at",(o?.opt("atMs") as? Number)?.toLong() ?: JSONObject.NULL).put("hideErr",o?.optString("err")?.takeIf { it==AutoClose.FAILED } ?: JSONObject.NULL)
    }
}
