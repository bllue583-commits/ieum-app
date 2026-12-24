package kr.callbrief.pipeline

import android.content.Context
import android.util.Log
import org.json.JSONObject

/** v6.0 (design v6.0 「조용해진 일은 감추고, 다시 들리면 보인다」): the check items a closing rule holds for are left out of the
 * lists. Their rows are not touched: [ids] is worked out once a night from the analyses ([CallRecordStore.autoCloseQuiet]) and
 * kept in settings, and every list leaves those ids out when it reads. A call that mentions one takes it out of the set at
 * once ([heard]). Off, or a set that cannot be read, means every item shows. Switches: `tasks.autoClose` "on" and
 * `tasks.rules`, `tasks.quietDays`, `tasks.pastDays` of app/config.json; both are needed, and it goes out off.
 * v6.8 (design v6.6-v7.0 6절): six rules, counted each on its own ([STATS]), and a rule whose items come back too often gets
 * longer days, then stops ([judge]). Hiding is no success and coming back no proof of harm: the stop is an alarm. */
internal object AutoHide {
    /** Settings: {day, atMs, err, ids{item id: rule}, since{item id: when it was hidden}, met{item id: true: a call it could have been
     * told in came since}}, a JSON text. */
    const val KEY="autoCloseHidden"
    /** v6.8. Settings: {on[]: the rules switched on, dup, by{rule: {sinceMs, hid, seen, upd, near, talk2, talk1, stage}}}. hid: hidden so
     * far; seen: a call with the same counterpart or company came after that; then the ways they came back; dup: new items of the
     * same counterpart or company within [DUP_DAYS] of a hiding. A rule switched on again starts from nothing. */
    const val STATS="autoCloseStats"
    const val DUP_DAYS=14
    /** The stop: not in the first days, not before so many were hidden, then when upd and near pass this share (%) of seen. */
    const val STOP_DAYS=14;const val STOP_HID=50;const val STOP_PCT=15
    /** stage: [LONGER] days (r2 21, r3 14), then [STOPPED]; a rule without days, or on those days already, stops at once. */
    const val LONGER=1;const val STOPPED=2
    private const val R2_LONG=21;private const val R3_LONG=14
    /** Settings: {rules[], quietDays, pastDays}, the parts app/config.json gave. */
    const val RULES="tasksRules"
    private const val TAG="ieum.autohide"
    private val ID=Regex("[A-Za-z0-9_:.\\-]{1,80}")
    /** The items gone past the date by so many days are not "important" in the report any more while guard60 is in force ([demotes]). */
    const val DEMOTE_DAYS=8
    private val NAMES=AutoClose.RULE_NAMES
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
    private fun names(a:org.json.JSONArray?)=a?.let { (0 until it.length()).map { i -> it.optString(i) } }.orEmpty().filter { it in NAMES }
    /** The rules app/config.json switches on: none unless the switch is "on" and the list names them. */
    private fun wanted(s:JSONObject?):List<String> = if(AutoClose.mode(s)!=AutoClose.ON) emptyList() else names(stored(s?.opt(RULES))?.optJSONArray("rules"))
    private fun quietDays(s:JSONObject?)=stored(s?.opt(RULES))?.optInt("quietDays",14)?.takeIf { it in AutoClose.QUIET } ?: 14
    private fun pastDays(s:JSONObject?)=stored(s?.opt(RULES))?.optInt("pastDays",7)?.takeIf { it in AutoClose.PAST } ?: 7
    private fun by(stats:JSONObject?,rule:String)=stats?.optJSONObject("by")?.optJSONObject(rule)
    /** The rules in force: the ones switched on, as far as their own numbers have not stopped them. */
    fun rules(s:JSONObject?):AutoClose.Rules {
        val stats=stored(s?.opt(STATS));fun stage(r:String)=by(stats,r)?.optInt("stage") ?: 0
        val l=wanted(s).filter { stage(it)<STOPPED };if(l.isEmpty()) return AutoClose.Rules.NONE
        return AutoClose.Rules("r1" in l,if("r2" in l) (if(stage("r2")==LONGER) maxOf(quietDays(s),R2_LONG) else quietDays(s)) else null,
            if("r3" in l) (if(stage("r3")==LONGER) maxOf(pastDays(s),R3_LONG) else pastDays(s)) else null,
            confirm=AutoClose.PLANNED.confirm.takeIf { "r1b" in l },guard=AutoClose.PLANNED.guard.takeIf { "guard60" in l },now="now" in l)
    }
    /** v6.8: an item [DEMOTE_DAYS] past its date is no longer "important" (the phone's report, the tidy's state). Only with guard60. */
    fun demotes(context:Context):Boolean=runCatching { rules(kr.callbrief.SecureSettings(context.applicationContext ?: context).snapshot()).guard!=null }.getOrDefault(false)
    /** From the heartbeat's read of app/config.json, after [AutoClose.apply]. A rule that is no longer in force (or the switch)
     * lets its items go at once; a longer number of days works from the next night. */
    fun apply(context:Context,settings:kr.callbrief.SecureSettings,text:String?) {
        val want=of(text)
        if(want!=null) {
            val now=stored(settings.snapshot().opt(RULES)) ?: JSONObject();val next=JSONObject(now.toString());want.keys().forEach { next.put(it,want.get(it)) }
            if(next.toString()!=now.toString()) settings.update { it.put(RULES,next.toString()) }
        }
        // A rule switched on (again) counts from here; one switched off keeps its numbers to be read.
        val on=wanted(settings.snapshot())
        if(on!=names(stored(settings.snapshot().opt(STATS))?.optJSONArray("on"))) settings.update { x ->
            val n=stored(x.opt(STATS)) ?: JSONObject();val new=on-names(n.optJSONArray("on")).toSet()
            n.put("on",org.json.JSONArray(on)).optJSONObject("by")?.let { b -> new.forEach { b.remove(it) } };x.put(STATS,n.toString()) }
        val s=settings.snapshot();val had=idsOf(s.opt(KEY));if(had.isEmpty()) return
        val left=allowed(had,rules(s))
        // [had], not [ids]: with the switch already off [ids] may be empty, and the cards of what comes back would stay as they are.
        if(left.size!=had.size) put(context,left,stored(s.opt(KEY)) ?: JSONObject(),had)
    }
    private fun allowed(m:Map<String,String>,r:AutoClose.Rules)=m.filterValues { when(it) { "r1" -> r.said;"r1b" -> r.confirm!=null;"r2" -> r.quiet!=null;"r3" -> r.past!=null;"guard60" -> r.guard!=null;"now" -> r.now;else -> false } }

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
            for(k in listOf("since","met")) next.optJSONObject(k)?.let { o -> o.keys().asSequence().toList().filter { it !in ids }.forEach(o::remove) }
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
        val old=stored(s.opt(KEY)) ?: JSONObject();val day=Telemetry.day(now)
        if(rules(s).none || old.optString("day")==day) return
        val stages=NAMES.associateWith { by(stored(s.opt(STATS)),it)?.optInt("stage") ?: 0 }
        judge(s,now)?.let { stats -> kr.callbrief.SecureSettings(context.applicationContext ?: context).update { it.put(STATS,stats.toString()) };s.put(STATS,stats.toString()) }
        val rules=rules(s)
        val began=clock()
        val got=try { db.autoCloseQuiet(now,rules) { if(clock()-began>AutoClose.MAX_MS) throw AutoClose.Stopped(AutoClose.SLOW);if(inCall()) throw AutoClose.Stopped(AutoClose.IN_CALL) } }
            catch(e:AutoClose.Stopped) { if(e.code==AutoClose.IN_CALL) return;null } catch(e:Exception) { null }
        val head=JSONObject().put("day",day).put("atMs",now).apply { if(got==null) put("err",AutoClose.FAILED);for(k in listOf("since","met")) old.optJSONObject(k)?.let { put(k,it) } }
        // Counted as hidden: what was not before, what another rule holds now, and what the longer days hold still ([judge] began their
        // count anew). Each may be met once more. When it was hidden stays.
        val before=ids(context);val longer=NAMES.filter { stages[it]==0 && by(stored(s.opt(STATS)),it)?.optInt("stage")==LONGER }
        val fresh=got.orEmpty().filter { (id,r) -> before[id]!=r || r in longer }
        if(fresh.isNotEmpty()) { (head.optJSONObject("since") ?: JSONObject().also { head.put("since",it) }).let { o -> fresh.keys.filter { it !in before }.forEach { o.put(it,now) } }
            head.optJSONObject("met")?.let { o -> fresh.keys.forEach(o::remove) } }
        put(context,got ?: allowed(before,rules),head,idsOf(old)) { x -> if(fresh.isNotEmpty()) stats(x) { n -> fresh.values.forEach { r -> n(r).let { if(!it.has("sinceMs")) it.put("sinceMs",now);add(it,"hid") } } } }
    }.onFailure { Log.w(TAG,"not worked out: ${it.javaClass.simpleName}") } }
    private fun add(o:JSONObject,k:String) { o.put(k,o.optLong(k,0)+1) }
    /** Changes the stored numbers; [edit] gets each rule's by its name. */
    private fun stats(s:JSONObject,edit:JSONObject.((String)->JSONObject)->Unit) {
        val n=stored(s.opt(STATS)) ?: JSONObject();val by=n.optJSONObject("by") ?: JSONObject().also { n.put("by",it) }
        n.edit { r -> by.optJSONObject(r) ?: JSONObject().also { by.put(r,it) } };s.put(STATS,n.toString())
    }
    /** The stop, before each night's look: the numbers with the next stage of every rule that passed it, null when none did. The
     * longer days start their own count; a stopped rule keeps the numbers that stopped it. Pure. */
    internal fun judge(s:JSONObject,now:Long):JSONObject? {
        val n=stored(s.opt(STATS))?.let { JSONObject(it.toString()) } ?: return null;var moved=false
        for(r in wanted(s)) { val b=by(n,r) ?: continue;val stage=b.optInt("stage");val seen=b.optLong("seen")
            if(stage>=STOPPED || !b.has("sinceMs") || now-b.optLong("sinceMs")<STOP_DAYS*AutoClose.DAY || b.optLong("hid")<=STOP_HID) continue
            if((b.optLong("upd")+b.optLong("near"))*100<=seen*STOP_PCT) continue
            moved=true
            if(stage==0 && (r=="r2" && quietDays(s)<R2_LONG || r=="r3" && pastDays(s)<R3_LONG)) n.getJSONObject("by").put(r,JSONObject().put("sinceMs",b.optLong("sinceMs")).put("stage",LONGER))
            else b.put("stage",STOPPED)
        }
        return n.takeIf { moved }
    }
    /** What a call just applied says of the hidden items. [how]: the ones it mentions ([AutoClose.mention]); [met]: the ones it could
     * have been told in; [made]: for every new item, the hidden ones of the same counterpart or company. */
    class Said(val how:Map<String,Int>,val met:Set<String>,val made:List<Set<String>>) { companion object { val NOTHING=Said(emptyMap(),emptySet(),emptyList()) } }
    /** The mentioned ones show again now; the rest is counted. */
    fun heard(context:Context,said:Said,at:Long) { runCatching {
        val now=ids(context);val back=said.how.filterKeys { it in now }
        val old=stored(kr.callbrief.SecureSettings(context.applicationContext ?: context).snapshot().opt(KEY)) ?: JSONObject()
        val known=old.optJSONObject("met") ?: JSONObject();val since=old.optJSONObject("since") ?: JSONObject()
        val met=(said.met+back.keys).filter { it in now && !known.has(it) }
        val dup=said.made.count { l -> l.any { it in now && at-since.optLong(it,0)<=DUP_DAYS*AutoClose.DAY } }
        if(back.isEmpty() && met.isEmpty() && dup==0) return
        met.forEach { known.put(it,true) };old.put("met",known)
        put(context,now-back.keys,old,now) { s -> stats(s) { n ->
            met.forEach { add(n(now.getValue(it)),"seen") }
            back.forEach { (id,k) -> WAYS[k]?.let { add(n(now.getValue(id)),it) } }
            if(dup>0) put("dup",optLong("dup")+dup) } }
    }.onFailure { Log.w(TAG,"not brought back: ${it.javaClass.simpleName}") } }

    // ---- the heartbeat ------------------------------------------------------------------------------------------------
    /** Added to `autoClose`: mode, hidden{each rule} now, back{upd,near,talk2,talk1} so far (talk1 with talk2 in it, as in the
     * count), at (when the set was worked out), hideErr; v6.8: hide{rule: hid, seen, upd, near, talk2, talk1, stage, sinceMs}
     * for the rules that have numbers, dupAfterHide. */
    fun heartbeat(s:JSONObject):JSONObject {
        val o=stored(s.opt(KEY));val ids=allowed(idsOf(o),rules(s)).values;val n=stored(s.opt(STATS))
        fun num(r:String,k:String)=(by(n,r)?.opt(k) as? Number)?.toLong() ?: 0L
        fun ways(sum:(String)->Long)=JSONObject().apply { WAYS.values.forEach { put(it,sum(it)) };put("talk1",sum("talk1")+sum("talk2")) }
        return JSONObject().put("mode",AutoClose.mode(s)).put("hidden",JSONObject().apply { NAMES.forEach { r -> put(r,ids.count { it==r }) } })
            .put("back",ways { k -> NAMES.sumOf { num(it,k) } })
            .put("hide",JSONObject().apply { NAMES.filter { by(n,it)!=null }.forEach { r -> put(r,ways { num(r,it) }.apply { for(k in listOf("hid","seen","stage","sinceMs")) put(k,num(r,k)) }) } })
            .put("dupAfterHide",(n?.opt("dup") as? Number)?.toLong() ?: 0L)
            // v7.0.3: not this set's: the items that look finished ([CallRecordStore.FOLD_KEY]), four numbers so far.
            .put("fold",stored(s.opt(CallRecordStore.FOLD_KEY)).let { f -> JSONObject().apply { CallRecordStore.FOLD_NAMES.forEach { put(it,(f?.opt(it) as? Number)?.toLong() ?: 0L) } } })
            .put("at",(o?.opt("atMs") as? Number)?.toLong() ?: JSONObject.NULL).put("hideErr",o?.optString("err")?.takeIf { it==AutoClose.FAILED } ?: JSONObject.NULL)
    }
}
