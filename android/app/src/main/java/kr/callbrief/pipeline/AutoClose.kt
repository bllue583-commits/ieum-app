package kr.callbrief.pipeline

import org.json.JSONObject
import java.time.LocalDate

/** v5.9 (design v5.9 「알아서 닫기, 먼저 세기만」): closes nothing. It replays the closing rules over the analyses kept on the
 * phone and counts how many of the items a rule would have closed came up again within [WINDOW] ("되살아남"), so the rule can
 * be judged before it is ever switched on (v6.0). Read only: no store write, no screen, no report changes. The result is
 * numbers in settings ([KEY]) and the heartbeat's `autoClose`.
 *
 * Rules: R1 a call said it was done (an applied `done_suggested`); R2 no due date and nothing heard for N days; R3 the due
 * date passed and nothing heard for M days after it. "Heard" ([UPD], [NEAR], [TALK]) is the same thing for the quiet before a
 * closing and for the coming back after it. Everything is decided with what the phone knew then: a call counts from the
 * moment its analysis was in. A mention only counts when its call came after the last call the closing rested on: a call from
 * before "다 됐어요" whose analysis arrives later is not news (the app does not let it change the item either). */
internal object AutoClose {
    /** Settings: the last count, a JSON text. */
    const val KEY="autoClose"
    /** Settings: `tasks.autoClose` of app/config.json, [OFF] or [COUNT]. */
    const val SWITCH="tasksAutoClose"
    const val OFF="off";const val COUNT="count"
    const val VERSION=1
    const val DAY=86_400_000L
    const val WINDOW=14*DAY
    /** Only closings this recent count: the full analyses are kept as long ([CallRecordStore.ANALYSIS_KEEP_DAYS]). */
    const val SPAN=CallRecordStore.ANALYSIS_KEEP_DAYS*DAY
    val QUIET=listOf(14,21)
    val PAST=listOf(3,7,14)
    /** The whole count may take this long; past it the night is given up ([SLOW]). */
    const val MAX_MS=5_000L
    const val SLOW="SLOW";const val FAILED="FAILED"
    /** A stop that leaves no result: a call began, the next run counts. */
    const val IN_CALL="IN_CALL"
    class Stopped(val code:String):RuntimeException(code)

    // ---- the switch ---------------------------------------------------------------------------------------------------
    fun valid(v:Any?):String?=(v as? String)?.takeIf { it==OFF || it==COUNT }
    fun of(text:String?):String?=runCatching { JSONObject(text ?: return null).optJSONObject("tasks")?.opt("autoClose") }.getOrNull()?.let(::valid)
    /** Only an explicit allowed value changes what is stored (as [kr.callbrief.DbLimit]). */
    fun apply(settings:kr.callbrief.SecureSettings,text:String?) {
        val want=of(text) ?: return
        if(valid(settings.snapshot().opt(SWITCH))!=want) settings.update { it.put(SWITCH,want) }
    }
    fun on(s:JSONObject?):Boolean=(valid(s?.opt(SWITCH)) ?: COUNT)==COUNT

    // ---- what is read -------------------------------------------------------------------------------------------------
    /** One line of an analysis' `applied`. */
    class Op(val op:String,val itemId:String,val title:String,val due:String,val applied:Boolean)
    /** One analysed work call or text. [keys]: its counterpart, person and company; [text]: summary and key points, bare;
     * [cut]: older than 90 days, its due dates and key points are gone. */
    class Event(val callMs:Long,analyzedMs:Long,val keys:Set<String>,val ops:List<Op>,val text:String,val cut:Boolean) {
        /** When the phone knew of it. */
        val knownMs:Long=maxOf(callMs,analyzedMs)
    }
    /** A check item as it is now. */
    class Item(val id:String,val title:String,val quote:String,val due:String,val status:String,val doneMs:Long?,val company:String?)

    /** An event out of a stored analysis, null for a personal one or one that cannot be read. */
    fun event(callMs:Long,analyzedMs:Long,keys:Set<String>,json:String):Event? {
        val root=runCatching { JSONObject(json) }.getOrNull() ?: return null
        val a=root.optJSONObject("analysis") ?: return null
        if(!a.optBoolean("business",true)) return null
        val points=a.optJSONArray("keyPoints")
        val text=buildString { append(a.optString("summary"));if(points!=null) for(i in 0 until points.length()) append(' ').append(points.optString(i)) }
        val ops=root.optJSONArray("applied")?.let { l -> (0 until l.length()).mapNotNull { l.optJSONObject(it) }.map {
            Op(it.optString("op"),it.optString("itemId"),it.optString("title"),it.optString("due"),it.optBoolean("applied",false)) } }.orEmpty()
        return Event(callMs,analyzedMs,keys,ops,NameKey.bare(text),points==null)
    }

    // ---- the guard ----------------------------------------------------------------------------------------------------
    private val AMOUNT=Regex("""\d[\d,.]*\s?(?:원|천|만|억|개(?!월)|장|톤|t(?![a-z])|kg|mm|cm|㎝|㎜|km|m(?![a-z])|㎡|㎥|m2|m3|미터|루베|헤베|박스|세트|트럭|대|명|평|본|매|포|롤|자루|가마|%|퍼센트)""",RegexOption.IGNORE_CASE)
    private val WORD_AMOUNT=Regex("""[일이삼사오육칠팔구십백천만억]{2,}\s?원""")
    private val CARE=listOf("입금","송금","결제","대금","기성","계산서","견적","단가","금액","비용","잔금","선금","노임","임금","급여","정산","청구","보증","외상","지급","공사비","자재비",
        "안전","사고","위험","추락","산재","부상","검사","검측","감리","시험","점검","하자","계약","도급","인감","날인","서명")
    private val MONEY=Regex("(?:^|[^가-힣])돈(?:을|이|은|도)?(?:$|[^가-힣])")
    /** Money, amounts, safety, inspections and contracts: R2 and R3 never close such an item. */
    fun guarded(text:String):Boolean=AMOUNT.containsMatchIn(text) || WORD_AMOUNT.containsMatchIn(text) || MONEY.containsMatchIn(text) || CARE.any { it in text }

    // ---- the replay ---------------------------------------------------------------------------------------------------
    const val UPD=0;const val NEAR=1;const val TALK=2;const val NONE=3
    private class Count { var seen=0;val back=IntArray(3);var quiet=0;var young=0;var held=0;val companies=HashSet<String>()
        fun json():JSONObject=JSONObject().put("seen",seen).put("upd",back[UPD]).put("near",back[NEAR]).put("talk",back[TALK]).put("quiet",quiet).put("young",young).put("held",held).put("cos",companies.size) }
    /** A closing: when, and the last call it rested on. */
    private class Close(val at:Long,val anchor:Long)

    /** The words of [title] that say what it is about: no names, no "확인", two letters at least each; the whole core, then
     * the whole title, when no word is left. One of them in a call's summary is a [TALK]: wide on purpose, an error here
     * makes a rule look worse, never better. */
    internal fun words(title:String,cuts:List<String>):List<String> {
        val w=title.split(' ','/',',','·').map { NameKey.coreOf(it,cuts) }.filter { it.count(Char::isLetter)>=2 }.distinct()
        if(w.isNotEmpty()) return w
        return listOf(NameKey.coreOf(title,cuts),NameKey.bare(title)).firstOrNull { it.length>=2 }?.let(::listOf).orEmpty()
    }
    /** The first moment of the day after [due], KST; null when it is no date. */
    private fun dayAfter(due:String):Long?=if(due.length!=10) null else runCatching { LocalDate.parse(due).plusDays(1).atStartOfDay(CallRecordStore.KST).toInstant().toEpochMilli() }.getOrNull()

    /** Whether and how a call mentions an item: the one place that says so. */
    class Judge(private val cuts:List<String>) {
        private val titles=HashMap<String,NameKey.Title>();private fun title(t:String)=titles.getOrPut(t) { NameKey.Title(t,cuts) }
        private val wordLists=HashMap<String,List<String>>();private fun wordsOf(t:String)=wordLists.getOrPut(t) { words(t,cuts) }
        /** [keys]: the item's counterpart, person and company; [known]: the titles it had. A call that says the item is done
         * and does not change it is no mention, whatever its summary says. */
        fun kind(e:Event,itemId:String,keys:Set<String>,known:Collection<String>):Int=when {
            e.ops.any { it.itemId==itemId && it.op=="update" } -> UPD
            e.keys.none { it in keys } || e.ops.any { it.itemId==itemId && it.op=="done_suggested" } -> NONE
            e.ops.any { o -> o.op=="create" && o.itemId!=itemId && known.any { NameKey.near(title(it),title(o.title)) } } -> NEAR
            known.any { t -> wordsOf(t).any { it in e.text } } -> TALK
            else -> NONE }
    }
    /** One thing heard after an item was made. [kind]: how it mentions the item, [NONE] when it only was a chance to. */
    class Heard(val event:Event,val kind:Int)
    /** What the phone knew of an item from [knownMs] on: the call time of the last mention, the due date in force ("" none, null
     * not known: cut) with the end of its day, and the call time of the last "done" a call said. */
    class Step(val knownMs:Long,val lastMs:Long,val due:String?,val dueEnd:Long?,val doneMs:Long?)
    /** An item's life as the analyses tell it. [steps]: in the order things became known, the making first. */
    class Track(val item:Item,val birth:Event,val heard:List<Heard>,val steps:List<Step>,val held:Boolean)

    /** The items made by a call, each with everything heard of it up to [now] ([Judge]), for the replay of the past ([replay]) and for what is quiet now ([quietNow]). Merged and wrong items are left out.
     * [names]: people and companies, left out when titles are compared. [check] is called between items and may throw
     * [Stopped]. Pure. */
    fun tracks(all:List<Event>,items:List<Item>,names:Collection<String>,now:Long,check:()->Unit={}):List<Track> {
        val cuts=NameKey.cuts(names)
        val events=all.filter { it.knownMs<=now }.sortedWith(compareBy({ it.knownMs },{ it.callMs }))
        val byKey=HashMap<String,MutableList<Int>>();val byItem=HashMap<String,MutableList<Int>>();val born=HashMap<String,Int>()
        events.forEachIndexed { i,e ->
            e.keys.forEach { k -> byKey.getOrPut(k) { mutableListOf() }+=i }
            e.ops.forEach { o -> if(o.itemId.isNotEmpty()) { byItem.getOrPut(o.itemId) { mutableListOf() }+=i;if(o.op=="create" && o.applied) born.putIfAbsent(o.itemId,i) } } }
        val judge=Judge(cuts)
        return items.mapNotNull { item ->
            val at=born[item.id]
            if(at==null || item.status=="merged" || item.status=="wrong") return@mapNotNull null
            check()
            val birth=events[at]
            val keys=birth.keys+listOfNotNull(item.company?.let(::companyKey))
            val first=birth.ops.first { it.op=="create" && it.itemId==item.id && it.applied }
            val known=linkedSetOf(first.title)
            fun saysDone(e:Event)=e.ops.any { it.op=="done_suggested" && it.itemId==item.id && it.applied }
            var due:String?=first.due.ifEmpty { if(birth.cut) null else "" }
            var last=birth.callMs;var done:Long?=if(saysDone(birth)) birth.callMs else null
            var end=due?.let(::dayAfter)
            val steps=ArrayList<Step>();steps+=Step(birth.knownMs,last,due,end,done)
            val heard=(keys.flatMap { byKey[it].orEmpty() }+byItem[item.id].orEmpty()).filter { it>at }.distinct().sorted().map { index ->
                val e=events[index];val mine=e.ops.filter { it.itemId==item.id }
                val kind=judge.kind(e,item.id,keys,known)
                mine.filter { it.op=="update" && it.applied }.forEach { u ->
                    if(u.title.isNotBlank()) known+=u.title
                    if(u.due.isNotEmpty()) due=u.due else if(e.cut) due=null
                    end=due?.let(::dayAfter) }
                if(saysDone(e)) done=maxOf(done ?: 0L,e.callMs)
                if(kind!=NONE) last=maxOf(last,e.callMs)
                steps+=Step(e.knownMs,last,due,end,done)
                Heard(e,kind)
            }
            Track(item,birth,heard,steps,guarded(item.title+"\n"+item.quote+"\n"+known.joinToString("\n")))
        }
    }

    /** From when each rule holds, going by [s] alone (null: it does not). The one place of the rules' times. */
    private fun r1(s:Step):Long?=if(s.doneMs!=null && s.doneMs>=s.lastMs) s.knownMs else null
    private fun r2(s:Step,days:Int):Long?=if(s.due!=null && s.due.isEmpty()) maxOf(s.knownMs,s.lastMs+days*DAY) else null
    private fun r3(s:Step,days:Int):Long?=s.dueEnd?.let { maxOf(s.knownMs,maxOf(it,s.lastMs)+days*DAY) }
    /** The first closing of [t] by a rule: a time at which it held before anything more was known. [anchor]: the call it rested on. */
    private fun firstClose(t:Track,now:Long,anchor:(Step)->Long,rule:(Step)->Long?):Close? {
        t.steps.forEachIndexed { i,s -> val at=rule(s)
            if(at!=null && at<=now && at<(t.steps.getOrNull(i+1)?.knownMs ?: Long.MAX_VALUE)) return Close(at,anchor(s)) }
        return null
    }
    /** Whether the rule holds for [t] now: the same rule on the last step, with the due date the item has now. */
    private fun quietNow(t:Track,now:Long,rule:(Step)->Long?):Boolean {
        val s=t.steps.last();val at=rule(Step(s.knownMs,s.lastMs,t.item.due,dayAfter(t.item.due),s.doneMs))
        return at!=null && at<=now
    }

    /** The counts, without day and ms: each rule's first closing of every item over the past, and what came after it. Pure. */
    fun replay(all:List<Event>,items:List<Item>,names:Collection<String>,now:Long,check:()->Unit={}):JSONObject {
        val tracks=tracks(all,items,names,now,check)
        fun count(rests:Boolean,anchor:(Step)->Long={ it.lastMs },rule:(Step)->Long?):JSONObject { val c=Count()
            for(t in tracks) {
                val x=firstClose(t,now,anchor,rule) ?: continue
                if(x.at<now-SPAN) continue
                val end=x.at+WINDOW
                if(t.item.status=="done" && (t.item.doneMs==null || t.item.doneMs<end)) continue
                if(t.held) { c.held++;if(rests) continue }
                if(end>now) { c.young++;continue }
                val after=t.heard.filter { it.event.knownMs>x.at && it.event.callMs>x.anchor && it.event.callMs<=end }
                if(after.isEmpty()) { c.quiet++;continue }
                c.seen++;c.companies+=t.item.company?.let(::companyKey) ?: t.birth.keys.firstOrNull { it.startsWith("c:") } ?: t.birth.keys.minOrNull().orEmpty()
                val kind=after.minOf { it.kind };if(kind!=NONE) c.back[kind]++
            }
            return c.json() }
        val open=items.filter { it.status !in CLOSED };val today=java.time.Instant.ofEpochMilli(now).atZone(CallRecordStore.KST).toLocalDate().toString()
        val live=tracks.filter { it.item.status !in CLOSED }
        return JSONObject().put("v",VERSION).put("items",tracks.size).put("r1",count(false,{ it.doneMs ?: it.lastMs },::r1))
            .put("r2",JSONObject().apply { for(n in QUIET) put("d$n",count(true) { r2(it,n) }) }).put("r3",JSONObject().apply { for(m in PAST) put("d$m",count(true) { r3(it,m) }) })
            .put("now",JSONObject().put("open",open.size).put("confirm",open.count { it.status=="needs_confirmation" }).put("noDue",open.count { it.due.isEmpty() })
                .put("past",open.count { dayAfter(it.due)!=null && it.due<today }).put("r1",live.count { quietNow(it,now,::r1) })
                .put("r2d21",live.count { !it.held && quietNow(it,now) { s -> r2(s,21) } }).put("r3d7",live.count { !it.held && quietNow(it,now) { s -> r3(s,7) } }))
    }
    fun companyKey(id:String)="c:$id"
    private val CLOSED=setOf("done","merged","wrong")

    // ---- the run ------------------------------------------------------------------------------------------------------
    /** The day's count of [store], or null when a call stops it (nothing is kept, the next run counts). [clock]: elapsed ms. */
    fun count(store:CallRecordStore,now:Long,inCall:()->Boolean,clock:()->Long=android.os.SystemClock::elapsedRealtime):JSONObject? {
        val began=clock()
        val check={ if(clock()-began>MAX_MS) throw Stopped(SLOW);if(inCall()) throw Stopped(IN_CALL) }
        val out=try { store.autoCloseCount(now,check) }
            catch(e:Stopped) { if(e.code==IN_CALL) return null;JSONObject().put("v",VERSION).put("err",e.code) }
            catch(e:Exception) { JSONObject().put("v",VERSION).put("err",FAILED) }
        return out.put("day",Telemetry.day(now)).put("ms",clock()-began)
    }
    /** Once a day, from the daily work: nothing when switched off, or when today's count is there. */
    fun daily(context:android.content.Context,now:Long) {
        val settings=kr.callbrief.SecureSettings(context.applicationContext ?: context)
        val s=settings.snapshot()
        if(!on(s) || stored(s.opt(KEY))?.optString("day")==Telemetry.day(now)) return
        val r=count(kr.callbrief.IeumApplication.store(CallPipelineStartup.storage(context)),now,{ OpenUpdate.inCall(context) }) ?: return
        settings.update { it.put(KEY,r.toString()) }
    }

    // ---- the heartbeat ------------------------------------------------------------------------------------------------
    private val DAY_TEXT=Regex("""\d{4}-\d{2}-\d{2}""")
    private val COUNTS=listOf("seen","upd","near","talk","quiet","young","held","cos")
    private val NOW=listOf("open","confirm","noDue","past","r1","r2d21","r3d7")
    private fun stored(v:Any?):JSONObject?=when(v) { is JSONObject -> v;is String -> runCatching { JSONObject(v) }.getOrNull();else -> null }
    /** `autoClose` from the stored value: the listed numbers, the day and the two codes, whatever else is stored. */
    fun heartbeat(v:Any?):JSONObject? {
        val o=stored(v) ?: return null
        fun nums(j:JSONObject?,keys:List<String>):Any=if(j==null) JSONObject.NULL else JSONObject().apply { keys.forEach { k -> put(k,(j.opt(k) as? Number)?.toLong() ?: JSONObject.NULL) } }
        fun days(j:JSONObject?,list:List<Int>):Any=if(j==null) JSONObject.NULL else JSONObject().apply { list.forEach { put("d$it",nums(j.optJSONObject("d$it"),COUNTS)) } }
        val out=JSONObject().put("day",o.optString("day").takeIf { DAY_TEXT.matches(it) } ?: JSONObject.NULL)
            .put("err",o.optString("err").takeIf { it==SLOW || it==FAILED } ?: JSONObject.NULL)
        for(k in listOf("v","ms","items")) out.put(k,(o.opt(k) as? Number)?.toLong() ?: JSONObject.NULL)
        return out.put("r1",nums(o.optJSONObject("r1"),COUNTS)).put("r2",days(o.optJSONObject("r2"),QUIET)).put("r3",days(o.optJSONObject("r3"),PAST)).put("now",nums(o.optJSONObject("now"),NOW))
    }
}
