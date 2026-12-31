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
    /** Settings: {day, atMs, err, tries, ids{item id: rule}, since{item id: when it was hidden}, met{item id: true: a call it could have been
     * told in came since}}, a JSON text. */
    const val KEY="autoCloseHidden"
    /** v6.8. Settings: {on[]: the rules switched on, dup, by{rule: {sinceMs, hid, seen, upd, near, talk2, talk1, stage}}}. hid: hidden so
     * far; seen: a call with the same counterpart or company came after that; then the ways they came back; dup: new items of the
     * same counterpart or company within [DUP_DAYS] of a hiding. A rule switched on again starts from nothing. */
    const val STATS="autoCloseStats"
    const val DUP_DAYS=14
    /** The stop: not in the first days, not before so many were hidden, then when upd and near pass this share (%) of seen. */
    const val STOP_DAYS=14;const val STOP_HID=50;const val STOP_PCT=15
    /** v7.1.1: a night's look that took too long or failed is tried again before the next state goes up, so often a day. */
    const val TRIES=4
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
        if(allowed(had,rules(s)).size!=had.size) change(context) { x,_,held -> allowed(held,rules(x)) }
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
    /** One change of the set. v7.1.1: [work] gets the settings, the stored set and its items as they are at that moment, under the
     * settings' own lock, so that what a call or the switch changed in the meantime is not written over; it returns the items to
     * hold. The items are the stored ones, not [ids]: with the switch already off those may be empty, and the cards of what
     * comes back would stay as they are. The cards of every item that came or went are worked out again, outside the lock. */
    private fun change(context:Context,work:(JSONObject,JSONObject,Map<String,String>)->Map<String,String>) {
        val app=context.applicationContext ?: context;var moved=emptySet<String>()
        synchronized(lock) {
            var next=emptyMap<String,String>()
            kr.callbrief.SecureSettings(app).update { x ->
                val o=stored(x.opt(KEY))?.let { JSONObject(it.toString()) } ?: JSONObject();val before=idsOf(o)
                next=work(x,o,before)
                o.put("ids",JSONObject().apply { next.forEach { (k,v) -> put(k,v) } })
                for(k in listOf("since","met")) o.optJSONObject(k)?.let { m -> m.keys().asSequence().toList().filter { it !in next }.forEach(m::remove) }
                x.put(KEY,o.toString());moved=(before.keys-next.keys)+(next.keys-before.keys)
            }
            held=app to next
        }
        if(moved.isNotEmpty()) runCatching { val store=kr.callbrief.IeumApplication.store(CallPipelineStartup.storage(app));ContactCards.touch(store) { moved.flatMap { store.cardKeysOfItem(it) } } }
    }
    /** Once a day, before the night's state goes up: works the set out again. During a call: not now. A run that takes too long
     * or fails leaves the set as it was and says so ([heartbeat] err); it is tried again before the next state ([TRIES]).
     * v7.1.1: the stages of [judge] are kept with the result they were used for. A run that failed keeps only the stops: with
     * the longer days noted but nothing looked at, their count would begin without the items they hold. */
    fun nightly(context:Context,db:CallRecordStore,now:Long,inCall:()->Boolean={ OpenUpdate.inCall(context) },clock:()->Long=android.os.SystemClock::elapsedRealtime) { runCatching {
        val s=kr.callbrief.SecureSettings(context.applicationContext ?: context).snapshot()
        val old=stored(s.opt(KEY)) ?: JSONObject();val day=Telemetry.day(now);val today=old.optString("day")==day
        if(rules(s).none || today && (!old.has("err") || old.optInt("tries",TRIES)>=TRIES)) return
        val start=idsOf(old).keys;val stages=moves(s,now)
        judge(s,now)?.let { s.put(STATS,it.toString()) }
        val rules=rules(s);val began=clock()
        val got=try { db.autoCloseQuiet(now,rules) { if(clock()-began>AutoClose.MAX_MS) throw AutoClose.Stopped(AutoClose.SLOW);if(inCall()) throw AutoClose.Stopped(AutoClose.IN_CALL) } }
            catch(e:AutoClose.Stopped) { if(e.code==AutoClose.IN_CALL) return;null } catch(e:Exception) { null }
        change(context) { x,o,before ->
            val kept=if(got!=null) stages else stages.filterValues { it==STOPPED }
            if(kept.isNotEmpty()) stored(x.opt(STATS))?.let { x.put(STATS,moved(it,kept,now).toString()) }
            val tries=if(today) o.optInt("tries",0)+1 else 1
            o.remove("err");o.remove("tries");o.put("day",day).put("atMs",now);if(got==null) o.put("err",AutoClose.FAILED).put("tries",tries)
            // Not what went back to the lists while this was worked out: a call spoke of it, or its rule was switched off.
            val gone=start-before.keys
            val next=allowed(got?.filterKeys { it !in gone } ?: before,rules(x))
            // Counted as hidden: what was not before, what another rule holds now, and what the longer days hold still (their count
            // began anew). Each may be met once more. When it was hidden stays.
            val fresh=if(got==null) emptyMap() else next.filter { (id,r) -> before[id]!=r || kept[r]==LONGER }
            if(fresh.isNotEmpty()) {
                (o.optJSONObject("since") ?: JSONObject().also { o.put("since",it) }).let { m -> fresh.keys.filter { it !in before }.forEach { m.put(it,now) } }
                o.optJSONObject("met")?.let { m -> fresh.keys.forEach(m::remove) }
                stats(x) { n -> fresh.values.forEach { r -> n(r).let { if(!it.has("sinceMs")) it.put("sinceMs",now);add(it,"hid") } } }
            }
            next
        }
    }.onFailure { Log.w(TAG,"not worked out: ${it.javaClass.simpleName}") } }
    private fun add(o:JSONObject,k:String) { o.put(k,o.optLong(k,0)+1) }
    /** Changes the stored numbers; [edit] gets each rule's by its name. */
    private fun stats(s:JSONObject,edit:JSONObject.((String)->JSONObject)->Unit) {
        val n=stored(s.opt(STATS)) ?: JSONObject();val by=n.optJSONObject("by") ?: JSONObject().also { n.put("by",it) }
        n.edit { r -> by.optJSONObject(r) ?: JSONObject().also { by.put(r,it) } };s.put(STATS,n.toString())
    }
    /** The stop, before each night's look: the rules that passed it, each with its next stage. Pure. */
    private fun moves(s:JSONObject,now:Long):Map<String,Int> {
        val n=stored(s.opt(STATS)) ?: return emptyMap();val out=LinkedHashMap<String,Int>()
        for(r in wanted(s)) { val b=by(n,r) ?: continue;val stage=b.optInt("stage");val seen=b.optLong("seen")
            if(stage>=STOPPED || !b.has("sinceMs") || now-b.optLong("sinceMs")<STOP_DAYS*AutoClose.DAY || b.optLong("hid")<=STOP_HID) continue
            if((b.optLong("upd")+b.optLong("near"))*100<=seen*STOP_PCT) continue
            out[r]=if(stage==0 && (r=="r2" && quietDays(s)<R2_LONG || r=="r3" && pastDays(s)<R3_LONG)) LONGER else STOPPED
        }
        return out
    }
    /** [n] with [stages] ([moves]) put in. The longer days start their own count, and their own first [STOP_DAYS] (v7.1.1: before, the
     * old start stood and they could be stopped the night after); a stopped rule keeps the numbers that stopped it. Pure. */
    private fun moved(n:JSONObject,stages:Map<String,Int>,now:Long):JSONObject=JSONObject(n.toString()).apply { val by=optJSONObject("by") ?: return@apply
        stages.forEach { (r,stage) -> if(stage==LONGER) by.put(r,JSONObject().put("sinceMs",now).put("stage",LONGER)) else by.optJSONObject(r)?.put("stage",stage) } }
    /** The numbers with the next stage of every rule that passed the stop, null when none did. Pure. */
    internal fun judge(s:JSONObject,now:Long):JSONObject? = moves(s,now).takeIf { it.isNotEmpty() }?.let { moved(stored(s.opt(STATS))!!,it,now) }
    /** What a call just applied says of the hidden items. [how]: the ones it mentions ([AutoClose.mention]); [met]: the ones it could
     * have been told in; [made]: for every new item, the hidden ones of the same counterpart or company. */
    class Said(val how:Map<String,Int>,val met:Set<String>,val made:List<Set<String>>) { companion object { val NOTHING=Said(emptyMap(),emptySet(),emptyList()) } }
    /** The mentioned ones show again now; the rest is counted. */
    fun heard(context:Context,said:Said,at:Long) { runCatching {
        fun known(o:JSONObject)=o.optJSONObject("met") ?: JSONObject()
        fun backOf(now:Map<String,String>)=said.how.filterKeys { it in now }
        fun metOf(o:JSONObject,now:Map<String,String>)=known(o).let { k -> (said.met+backOf(now).keys).filter { it in now && !k.has(it) } }
        fun dupOf(o:JSONObject,now:Map<String,String>):Int { val since=o.optJSONObject("since") ?: JSONObject()
            return said.made.count { l -> l.any { it in now && at-since.optLong(it,0)<=DUP_DAYS*AutoClose.DAY } } }
        // Most calls say nothing of a hidden item: the settings are not written for them.
        val held=ids(context);val seen=stored(kr.callbrief.SecureSettings(context.applicationContext ?: context).snapshot().opt(KEY)) ?: JSONObject()
        if(backOf(held).isEmpty() && metOf(seen,held).isEmpty() && dupOf(seen,held)==0) return
        change(context) { x,o,before ->
            val now=allowed(before,rules(x));val back=backOf(now);val met=metOf(o,now);val dup=dupOf(o,now)
            val all=known(o);met.forEach { all.put(it,true) };o.put("met",all)
            stats(x) { n ->
                met.forEach { add(n(now.getValue(it)),"seen") }
                back.forEach { (id,k) -> WAYS[k]?.let { add(n(now.getValue(id)),it) } }
                if(dup>0) put("dup",optLong("dup")+dup) }
            now-back.keys
        }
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
