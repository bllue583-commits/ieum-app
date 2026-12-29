package kr.callbrief.pipeline

import org.json.JSONObject
import java.time.LocalDate

/** v5.9 (design v5.9 「알아서 닫기, 먼저 세기만」): closes nothing. It replays the closing rules over the analyses kept on the
 * phone and counts how many of the items a rule would have closed came up again within [WINDOW] ("되살아남"), so the rule can
 * be judged before it is ever switched on (v6.0). Read only: no store write, no screen, no report changes. The result is
 * numbers in settings ([KEY]) and the heartbeat's `autoClose`.
 *
 * Rules: R1 a call said it was done (an applied `done_suggested`); R2 no due date and nothing heard for N days; R3 the due
 * date passed and nothing heard for M days after it. "Heard" ([mention]) is the same thing for the quiet before a closing and
 * for the coming back after it; a "done" said after R2 or R3 ([DONE]) counts as coming back too, the item was still alive. Everything is decided with what the phone knew then: a call counts from the
 * moment its analysis was in. A mention only counts when its call came after the last call the closing rested on: a call from
 * before "다 됐어요" whose analysis arrives later is not news (the app does not let it change the item either). */
internal object AutoClose {
    /** Settings: the last good count, a JSON text; with err and tried when a later day's failed. */
    const val KEY="autoClose"
    /** Settings: `tasks.autoClose` of app/config.json, [OFF], [COUNT] or [ON]. */
    const val SWITCH="tasksAutoClose"
    const val OFF="off";const val COUNT="count"
    /** v6.0: counts, and hides what the rules in [AutoHide.RULES] hold for ([AutoHide]). */
    const val ON="on"
    /** How it is counted. 2 (design v5.9 11절): closings fall on the next 05:00, [DONE], [TALK2] beside [TALK1], items merged after
     * the closing, the titles of today, items of the tidy apart. 3 (design v6.0 10절): a call is also about the companies its
     * tasks name ([Event.about]), and an item without counterpart and company is held. 4 (v6.5): an item is held by the words it had
     * at the closing, not by those a later call brought; one the user finished after a call had changed it again counts. 5 (v6.7): what no rule closes is told apart
     * ([Track.guarded], [Track.noKey]), with [plan]. A count of another version is not kept or sent. */
    const val VERSION=5
    const val DAY=86_400_000L
    const val WINDOW=14*DAY
    /** Only closings this recent count: the full analyses are kept as long ([CallRecordStore.ANALYSIS_KEEP_DAYS]). */
    const val SPAN=CallRecordStore.ANALYSIS_KEEP_DAYS*DAY
    /** v6.5: the block of the items marked "now" ([NowJobs]), counted the same way: made and left out so far too. */
    const val SKIP="skipNow"
    val QUIET=listOf(14,21)
    val PAST=listOf(3,7,14)
    /** v6.7: what the rules of v6.8 would leave out tonight ([plan]). */
    const val PLAN="plan"
    /** v6.7: how long a call takes to look through the items [PLAN] leaves out ([CallRecordStore.hiddenMentions]). */
    const val MENTION="mentionMs"
    /** The whole count may take this long; past it the night is given up ([SLOW]). */
    const val MAX_MS=5_000L
    const val SLOW="SLOW";const val FAILED="FAILED"
    /** A stop that leaves no result: a call began, the next run counts. */
    const val IN_CALL="IN_CALL"
    class Stopped(val code:String):RuntimeException(code)

    // ---- the switch ---------------------------------------------------------------------------------------------------
    fun valid(v:Any?):String?=(v as? String)?.takeIf { it==OFF || it==COUNT || it==ON }
    fun of(text:String?):String?=runCatching { JSONObject(text ?: return null).optJSONObject("tasks")?.opt("autoClose") }.getOrNull()?.let(::valid)
    /** Only an explicit allowed value changes what is stored (as [kr.callbrief.DbLimit]). */
    fun apply(settings:kr.callbrief.SecureSettings,text:String?) {
        val want=of(text) ?: return
        if(valid(settings.snapshot().opt(SWITCH))!=want) settings.update { it.put(SWITCH,want) }
    }
    fun mode(s:JSONObject?):String=valid(s?.opt(SWITCH)) ?: COUNT
    /** The daily count runs: "count" and "on". */
    fun on(s:JSONObject?):Boolean=mode(s)!=OFF

    // ---- what is read -------------------------------------------------------------------------------------------------
    /** One line of an analysis' `applied`. */
    class Op(val op:String,val itemId:String,val title:String,val due:String,val applied:Boolean,/** v6.5 ([NowJobs]). */ val now:Boolean=false)
    /** One analysed work call or text. [keys]: its counterpart, person and company; [text]: summary and key points, bare;
     * [cut]: older than 90 days, its due dates and key points are gone. [about]: the companies its tasks name, so that what a
     * member of staff says of one is heard; not in [keys], or an item would be heard with every company of the call that made it. */
    class Event(val callMs:Long,analyzedMs:Long,val keys:Set<String>,val ops:List<Op>,val text:String,val cut:Boolean,val about:Set<String> =emptySet()) {
        /** When the phone knew of it. */
        val knownMs:Long=maxOf(callMs,analyzedMs)
    }
    /** A check item as it is now. [madeMs]: when the morning tidy made it (v6.0; null: a call did, and the call says when).
     * [heardMs]: the last call that changed it or brought it back, as the store has it (v6.1; for what holds now only).
     * [ours]: the user never changed it (v6.7, for [plan]): only such an item is ever hidden. */
    class Item(val id:String,val title:String,val quote:String,val due:String,val status:String,val doneMs:Long?,val company:String?,val madeMs:Long?=null,val heardMs:Long?=null,val ours:Boolean=true)

    /** An event out of a stored analysis, null for a personal one or one that cannot be read.
     * [company]: the key of a company's name, null for one not in the ledger. */
    fun event(callMs:Long,analyzedMs:Long,keys:Set<String>,json:String,company:(String)->String?={ null }):Event? {
        val root=runCatching { JSONObject(json) }.getOrNull() ?: return null
        val a=root.optJSONObject("analysis") ?: return null
        if(!a.optBoolean("business",true)) return null
        val points=a.optJSONArray("keyPoints")
        val text=buildString { append(a.optString("summary"));if(points!=null) for(i in 0 until points.length()) append(' ').append(points.optString(i)) }
        val ops=root.optJSONArray("applied")?.let { l -> (0 until l.length()).mapNotNull { l.optJSONObject(it) }.map {
            Op(it.optString("op"),it.optString("itemId"),it.optString("title"),it.optString("due"),it.optBoolean("applied",false),it.optBoolean("now",false)) } }.orEmpty()
        val about=a.optJSONArray("tasks")?.let { l -> (0 until l.length()).mapNotNull { l.optJSONObject(it) }.mapNotNull { t -> (t.opt("company") as? String)?.takeIf { it.isNotBlank() }?.let(company) }.toSet() }.orEmpty()
        return Event(callMs,analyzedMs,keys,ops,NameKey.bare(text),points==null,about)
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
    /** How a call mentions an item, the surest first: changed it; a new item like it; said it is done; two words of its title
     * (or the only one); one word; not at all. */
    const val UPD=0;const val NEAR=1;const val DONE=2;const val TALK2=3;const val TALK1=4;const val NONE=5
    /** What starts the quiet anew and brings a hidden item back: everything but [DONE] and [NONE]. */
    fun mention(kind:Int)=kind!=NONE && kind!=DONE
    /** upd, near, done and talk2 leave each other out (their sum is what a rule is judged by); talk1 is talk2 and the ones with a
     * single word. */
    private class Count { var seen=0;val back=IntArray(NONE);var quiet=0;var young=0;var guarded=0;var noKey=0;var tidyMade=0;val companies=HashSet<String>()
        fun json():JSONObject=JSONObject().put("seen",seen).put("upd",back[UPD]).put("near",back[NEAR]).put("done",back[DONE]).put("talk2",back[TALK2]).put("talk1",back[TALK2]+back[TALK1])
            .put("quiet",quiet).put("young",young).put("guarded",guarded).put("noKey",noKey).put("tidyMade",tidyMade).put("cos",companies.size) }
    /** A closing: when, and the last call it rested on. */
    private class Close(val at:Long,val anchor:Long)

    /** Trades and materials: not taken out of a title although a contact is called that ("타일 반장"). */
    private val WORK=(ClaudeCallAnalyzer.TRADES+listOf("타일","목공","창호","샷시","도배","장판","마루","벽지","석고","단열","배관","배선","조명","페인트","콘크리트","레미콘","거푸집",
        "펌프카","크레인","지게차","비계","철거","조경","철골","판넬","싱크","가구","간판","인테리어")).toSet()-NameKey.TITLES.toSet()
    /** What is taken out of a title before it is compared: [NameKey.cuts] without [WORK]. */
    fun cuts(names:Collection<String>):List<String> =NameKey.cuts(names).filter { it !in WORK }

    /** The words of [title] that say what it is about: no names, no "확인", two letters at least each, one of those that
     * begin alike ("견적", "견적서"); the whole core, then the whole title, when no word is left. */
    internal fun words(title:String,cuts:List<String>):List<String> {
        val w=title.split(' ','/',',','·').map { NameKey.coreOf(it,cuts) }.filter { it.count(Char::isLetter)>=2 }.distinct()
        if(w.isNotEmpty()) return w.filter { a -> w.none { it!=a && a.startsWith(it) } }
        return listOf(NameKey.coreOf(title,cuts),NameKey.bare(title)).firstOrNull { it.length>=2 }?.let(::listOf).orEmpty()
    }
    /** [word] is in [text] (bare), its last letter aside when it has three or more: "견적서" is heard in "견적을". */
    private fun said(word:String,text:String)=word in text || word.length>=3 && word.dropLast(1) in text
    /** The first moment of the day after [due], KST; null when it is no date. */
    private fun dayAfter(due:String):Long?=if(due.length!=10) null else runCatching { LocalDate.parse(due).plusDays(1).atStartOfDay(CallRecordStore.KST).toInstant().toEpochMilli() }.getOrNull()

    /** The next 05:00 KST at or after [ms]: when the night's look hides what a rule holds for. */
    internal fun night(ms:Long):Long { val five=20*3_600_000L;return Math.floorDiv(ms-five+DAY-1,DAY)*DAY+five }

    /** Whether and how a call mentions an item: the one place that says so. */
    class Judge(private val cuts:List<String>) {
        private val titles=HashMap<String,NameKey.Title>();private fun title(t:String)=titles.getOrPut(t) { NameKey.Title(t,cuts) }
        private val wordLists=HashMap<String,List<String>>();private fun wordsOf(t:String)=wordLists.getOrPut(t) { words(t,cuts) }
        /** [keys]: the item's counterpart, person and company; [known]: the titles it had. A call that says the item is done
         * and does not change it is [DONE], whatever its summary says. */
        fun kind(e:Event,itemId:String,keys:Set<String>,known:Collection<String>):Int=when {
            e.ops.any { it.itemId==itemId && it.op=="update" } -> UPD
            e.ops.any { it.itemId==itemId && it.op=="done_suggested" } -> DONE
            e.keys.none { it in keys } && e.about.none { it in keys } -> NONE
            e.ops.any { o -> o.op=="create" && o.itemId!=itemId && known.any { NameKey.near(title(it),title(o.title)) } } -> NEAR
            else -> known.minOfOrNull { t -> val w=wordsOf(t);val n=w.count { said(it,e.text) };if(n==0) NONE else if(n>=2 || w.size==1) TALK2 else TALK1 } ?: NONE }
    }
    /** One thing heard after an item was made. [kind]: how it mentions the item, [DONE] and [NONE]: no [mention], only a chance to. */
    class Heard(val event:Event,val kind:Int)
    /** What the phone knew of an item from [knownMs] on: the call time of the last mention, the due date in force ("" none, null
     * not known: cut) with the end of its day, and the call time of the last "done" a call said. [guarded]: by the words it had then. [twoMs]: [lastMs] by the slower clock, which a single word of
     * the title said again ([TALK1]) does not wind back (v6.7, only looked at in [plan] and `clock`). */
    class Step(val knownMs:Long,val lastMs:Long,val due:String?,val dueEnd:Long?,val doneMs:Long?,val guarded:Boolean=false,val twoMs:Long=lastMs) {
        /** This step by the slower clock. */
        fun two()=Step(knownMs,twoMs,due,dueEnd,doneMs,guarded,twoMs)
    }
    /** An item's life as the analyses tell it. [guarded]: it has a [guarded] word. [noKey]: neither counterpart nor
     * company is known: no later call could be told to be about it, so no rule ever closes it. [steps]: in the order things became known, the making first. [tidy]: made by the morning tidy, not by a call. */
    class Track(val item:Item,val birth:Event,val heard:List<Heard>,val steps:List<Step>,val guarded:Boolean,val noKey:Boolean,val tidy:Boolean) {
        /** Closed by none of r1, r2 and r3. */
        val held:Boolean get()=guarded || noKey
    }

    /** The items made by a call or the tidy ([Item.madeMs]), each with everything heard of it up to [now] ([Judge]), for the replay of the past ([replay]) and for what is quiet now ([quietNow]). Wrong items are left out.
     * [names]: people and companies, left out when titles are compared. [check] is called between items and may throw
     * [Stopped]. Pure. */
    fun tracks(all:List<Event>,items:List<Item>,names:Collection<String>,now:Long,check:()->Unit={}):List<Track> {
        val cuts=cuts(names)
        val events=all.filter { it.knownMs<=now }.sortedWith(compareBy({ it.knownMs },{ it.callMs }))
        val byKey=HashMap<String,MutableList<Int>>();val byItem=HashMap<String,MutableList<Int>>();val born=HashMap<String,Int>()
        events.forEachIndexed { i,e ->
            (e.keys+e.about).forEach { k -> byKey.getOrPut(k) { mutableListOf() }+=i }
            e.ops.forEach { o -> if(o.itemId.isNotEmpty()) { byItem.getOrPut(o.itemId) { mutableListOf() }+=i;if(o.op=="create" && o.applied) born.putIfAbsent(o.itemId,i) } } }
        val judge=Judge(cuts)
        return items.mapNotNull { item ->
            val at=born[item.id] ?: item.madeMs?.let { ms -> events.indexOfLast { it.knownMs<=ms } }
            if(at==null || item.status=="wrong") return@mapNotNull null
            check()
            val birth=if(item.id in born) events[at] else Event(item.madeMs!!,item.madeMs,emptySet(),listOf(Op("create",item.id,item.title,item.due,true)),"",false)
            val keys=birth.keys+listOfNotNull(item.company?.let(::companyKey))
            val first=birth.ops.first { it.op=="create" && it.itemId==item.id && it.applied }
            val known=listOf(first.title,item.title).filterTo(linkedSetOf()) { it.isNotBlank() } // the tidy may have reworded it
            fun saysDone(e:Event)=e.ops.any { it.op=="done_suggested" && it.itemId==item.id && it.applied }
            var due:String?=first.due.ifEmpty { if(birth.cut) null else "" }
            var last=birth.callMs;var two=birth.callMs;var done:Long?=if(saysDone(birth)) birth.callMs else null
            var end=due?.let(::dayAfter)
            val later=(keys.flatMap { byKey[it].orEmpty() }+byItem[item.id].orEmpty()).filter { it>at }.distinct().sorted()
            // The title and the quote in the store are the last change's: they hold from there on, from the making when there was none.
            val changed=later.lastOrNull { i -> events[i].ops.any { it.itemId==item.id && it.op=="update" && it.applied } }
            val said=linkedSetOf(first.title)
            // Looked at again only when a title came in or the store's words begin to hold: there is a step for every call of the same people.
            var words=0 to false;var guard=false
            fun guarded(index:Int):Boolean {
                val own=changed==null || index>=changed;val w=said.size to own
                if(w!=words) { words=w;guard=AutoClose.guarded(said.joinToString("\n")+if(own) "\n"+item.title+"\n"+item.quote else "") }
                return guard }
            val steps=ArrayList<Step>();steps+=Step(birth.knownMs,last,due,end,done,guarded(at))
            val heard=later.map { index ->
                val e=events[index];val mine=e.ops.filter { it.itemId==item.id }
                val kind=judge.kind(e,item.id,keys,known)
                mine.filter { it.op=="update" && it.applied }.forEach { u ->
                    if(u.title.isNotBlank()) { known+=u.title;said+=u.title }
                    if(u.due.isNotEmpty()) due=u.due else if(e.cut) due=null
                    end=due?.let(::dayAfter) }
                if(saysDone(e)) done=maxOf(done ?: 0L,e.callMs)
                if(mention(kind)) { last=maxOf(last,e.callMs);if(kind!=TALK1) two=maxOf(two,e.callMs) }
                steps+=Step(e.knownMs,last,due,end,done,guarded(index),two)
                Heard(e,kind)
            }
            Track(item,birth,heard,steps,steps.last().guarded,keys.isEmpty(),item.id !in born)
        }
    }

    /** From when each rule holds, going by [s] alone (null: it does not). The one place of the rules' times. */
    private fun r1(s:Step):Long?=if(s.doneMs!=null && s.doneMs>=s.lastMs) s.knownMs else null
    private fun r2(s:Step,days:Int):Long?=if(s.due!=null && s.due.isEmpty()) maxOf(s.knownMs,s.lastMs+days*DAY) else null
    private fun r3(s:Step,days:Int):Long?=s.dueEnd?.let { maxOf(s.knownMs,maxOf(it,s.lastMs)+days*DAY) }
    /** v6.7 (design v6.6~v7.0 6-2): r1b and guard60: last heard of so many days ago, and past its date by as many (r1b: past it at all). */
    private fun r1b(s:Step,days:Int):Long=maxOf(s.knownMs,s.lastMs+days*DAY,s.dueEnd ?: 0L)
    private fun guard(s:Step,days:Int):Long=maxOf(s.knownMs,maxOf(s.dueEnd ?: 0L,s.lastMs)+days*DAY)
    /** The first closing of [t] by a rule: a [night] at which it held by what was known then. [anchor]: the call it rested on. */
    private fun firstClose(t:Track,now:Long,anchor:(Step)->Long,rule:(Step)->Long?):Close? {
        t.steps.forEachIndexed { i,s -> val at=rule(s)?.let(::night)
            if(at!=null && at<=now && at<(t.steps.getOrNull(i+1)?.knownMs ?: Long.MAX_VALUE)) return Close(at,anchor(s)) }
        return null
    }
    /** Whether the rule holds for [t] now: the same rule on the last step, with the due date the item has now. A call that brought
     * it back through its title alone (another counterpart, no company named) is only in [Item.heardMs]; at the time of the last
     * "done" that is the "done" itself, no mention. */
    private fun quietNow(t:Track,now:Long,two:Boolean=false,rule:(Step)->Long?):Boolean {
        val s=t.steps.last().let { if(two) it.two() else it };val last=maxOf(s.lastMs,t.item.heardMs?.takeIf { it>(s.doneMs ?: 0L) } ?: 0L)
        val at=rule(Step(s.knownMs,last,t.item.due,dayAfter(t.item.due),s.doneMs))
        return at!=null && at<=now
    }

    /** The counts, without day and ms: each rule's first closing of every item over the past, and what came after it. Pure. */
    fun replay(all:List<Event>,items:List<Item>,names:Collection<String>,now:Long,check:()->Unit={}):JSONObject {
        val tracks=tracks(all,items,names,now,check)
        /** [skip]: for the items marked "now": two of its words said again count before a "done", which is what a now job comes to
         * anyway, and an item the tidy joined with another is no sign that it came up again. */
        fun tally(said:Boolean,skip:Boolean=false,close:(Track)->Close?):JSONObject { val c=Count()
            for(t in tracks) {
                val x=close(t) ?: continue
                if(x.at<now-SPAN) continue
                val end=x.at+WINDOW;val gone=t.item.doneMs
                val done=t.item.status=="done" && (gone==null || gone<end);val merged=t.item.status=="merged"
                if(merged && (gone==null || gone<=x.at)) continue
                val after=t.heard.filter { it.event.knownMs>x.at && it.event.callMs>x.anchor && it.event.callMs<=end && (!done || gone!=null && it.event.knownMs<=gone) }
                // Finished by the user within the window: no telling, unless a call had changed it again before that.
                if(done && after.none { it.kind==UPD }) continue
                if(t.noKey) { c.noKey++;continue }
                if((t.steps.lastOrNull { it.knownMs<=x.at } ?: t.steps.first()).guarded) { c.guarded++;continue }
                if(t.tidy) { c.tidyMade++;continue }
                if(end>now) { c.young++;continue }
                // Joined with another item after the closing: the job came up again under that one.
                val joined=merged && gone!!<=end
                if(joined && skip && after.isEmpty()) continue
                if(after.isEmpty() && !joined) { c.quiet++;continue }
                c.seen++;c.companies+=t.item.company?.let(::companyKey) ?: t.birth.keys.firstOrNull { it.startsWith("c:") } ?: t.birth.keys.minOrNull().orEmpty()
                // "Done" said once more after R1 is no news.
                val kinds=after.map { if(said && it.kind==DONE) NONE else it.kind }+if(joined && !skip) listOf(NEAR) else emptyList()
                val kind=(kinds.minOrNull() ?: NONE).let { if(skip && it==DONE && TALK2 in kinds) TALK2 else it }
                if(kind!=NONE) c.back[kind]++
            }
            return c.json() }
        fun count(said:Boolean,anchor:(Step)->Long={ it.lastMs },rule:(Step)->Long?)=tally(said) { firstClose(it,now,anchor,rule) }
        // v6.5: an item marked "now" as if it had not been made, looked at from the next day on: what the same day brings is the job itself.
        val fresh=all.filter { it.callMs>=now-SPAN }.flatMap { it.ops }.filter { it.now }
        // A call analysed late made its item late: from the day after that on; its own day's calls are the job itself either way.
        fun nextDay(ms:Long)=dayAfter(CallRecordStore.kstDay(ms).toString())
        val skip=tally(false,true) { t -> if(t.birth.ops.none { it.now && it.itemId==t.item.id }) null
            else nextDay(t.birth.knownMs)?.takeIf { it<=now }?.let { Close(it,(nextDay(t.birth.callMs) ?: it)-1) } }
            .put("made",fresh.count { it.applied }).put("left",fresh.count { !it.applied })
        // v6.7: what the slower clock closes, apart by whether the clock in use had closed it by then too.
        val last14=PLANNED.quiet!!;val past7=PLANNED.past!!
        fun close(s:Step)=r2(s,last14) ?: r3(s,past7)
        fun clock(both:Boolean)=tally(false) { t -> firstClose(t,now,{ it.twoMs }) { close(it.two()) }?.takeIf { x ->
            (t.steps.last { it.knownMs<=x.at }.let(::close)?.let { it<=x.at } ?: false)==both } }
        val open=items.filter { it.status !in CLOSED };val today=java.time.Instant.ofEpochMilli(now).atZone(CallRecordStore.KST).toLocalDate().toString()
        val live=tracks.filter { it.item.status !in CLOSED }
        return JSONObject().put("v",VERSION).put("items",tracks.count { !it.tidy }).put("r1",count(true,{ it.doneMs ?: it.lastMs },::r1))
            .put("r2",JSONObject().apply { for(n in QUIET) put("d$n",count(false) { r2(it,n) }) }).put("r3",JSONObject().apply { for(m in PAST) put("d$m",count(false) { r3(it,m) }) }).put(SKIP,skip)
            .put("clock",JSONObject().put("both",clock(true)).put("two",clock(false))).put(PLAN,plan(tracks,open,now))
            .put("now",JSONObject().put("open",open.size).put("confirm",open.count { it.status=="needs_confirmation" }).put("noDue",open.count { it.due.isEmpty() })
                .put("past",open.count { dayAfter(it.due)!=null && it.due<today }).put("r1",live.count { !it.held && quietNow(it,now,rule=::r1) })
                .put("r2d21",live.count { !it.held && quietNow(it,now) { s -> r2(s,21) } }).put("r3d7",live.count { !it.held && quietNow(it,now) { s -> r3(s,7) } }))
    }
    fun companyKey(id:String)="c:$id"

    /** v6.0: the rules in force: a call said done; quiet for so many days; past the date by so many days. v6.7, off until v6.8
     * (design v6.6~v7.0 6-2): [confirm] days unheard of when it looks done; [guard] days for an item with a guarded word, which
     * the others leave alone; [now] a job marked "now" that nothing was said of since. */
    class Rules(val said:Boolean,val quiet:Int?,val past:Int?,val confirm:Int?=null,val guard:Int?=null,val now:Boolean=false) {
        val none:Boolean get()=!said && quiet==null && past==null && confirm==null && guard==null && !now
        companion object { val NONE=Rules(false,null,null) }
    }
    /** v6.8's set, as written down before its numbers were seen. */
    val PLANNED=Rules(true,14,7,3,60,true)
    val RULE_NAMES=listOf("r1","r1b","r2","r3","guard60","now")
    /** The rule of [rules] that holds for the open item [t] now, the first of [RULE_NAMES]; null: none. [two]: by the slower
     * clock. The one place that says what is hidden. For "now" too a call that brought it back by its title alone is only in
     * [Item.heardMs] (as in [quietNow]). v6.8: none holds while its date is today or ahead, whatever a call said of it: a "done"
     * told wrongly must not take tomorrow's appointment away. */
    fun ruleOf(t:Track,now:Long,rules:Rules,two:Boolean=false):String?=when {
        t.noKey || (dayAfter(t.item.due) ?: 0L)>now -> null
        t.guarded -> if(rules.guard!=null && quietNow(t,now,two) { guard(it,rules.guard) }) "guard60" else null
        rules.said && quietNow(t,now,two,::r1) -> "r1"
        rules.confirm!=null && t.item.status=="needs_confirmation" && quietNow(t,now,two) { r1b(it,rules.confirm) } -> "r1b"
        rules.quiet!=null && quietNow(t,now,two) { r2(it,rules.quiet) } -> "r2"
        rules.past!=null && quietNow(t,now,two) { r3(it,rules.past) } -> "r3"
        // v7.1.1: from the day after the phone knew of it on, as [replay] counts it: what is to be done today is still to be done today.
        rules.now && t.birth.ops.any { it.now && it.itemId==t.item.id } && CallRecordStore.kstDay(t.birth.knownMs)<CallRecordStore.kstDay(now) && (t.item.heardMs ?: 0L)<=maxOf(t.birth.callMs,t.steps.last().doneMs ?: 0L) && t.heard.none { mention(it.kind) && (!two || it.kind!=TALK1) } -> "now"
        else -> null
    }
    /** v6.0: the open items a rule holds for now, each with its rule ([ruleOf]). The other way in to the same
     * [tracks] and the same rules as [replay]: what the replay closed at C is here when looked at from C. Pure. */
    fun quiet(all:List<Event>,items:List<Item>,names:Collection<String>,now:Long,rules:Rules,check:()->Unit={}):Map<String,String> {
        val out=LinkedHashMap<String,String>()
        for(t in tracks(all,items.filter { it.status !in CLOSED },names,now,check)) ruleOf(t,now,rules)?.let { out[t.item.id]=it }
        return out
    }
    /** v6.7: every open item once, were [PLANNED] in force tonight, by the clock in use (`talk1`) and the slower one (`talk2`):
     * the rule that hides it, or why none does: user (changed by the user), lost (its making is not kept here), noKey, guarded,
     * wound (only a single word said again keeps it) or young. left: those still shown. */
    private fun plan(tracks:List<Track>,open:List<Item>,now:Long):JSONObject {
        val by=tracks.associateBy { it.item.id }
        fun one(two:Boolean):JSONObject {
            val n=(RULE_NAMES+PLAN_REST).associateWithTo(LinkedHashMap()) { 0 }
            for(i in open) { val t=by[i.id]
                val k=if(!i.ours) "user" else if(t==null) "lost" else ruleOf(t,now,PLANNED,two)
                    ?: if(t.noKey) "noKey" else if(t.guarded) "guarded" else if(!two && ruleOf(t,now,PLANNED,true)!=null) "wound" else "young"
                n[k]=n.getValue(k)+1 }
            return JSONObject(n as Map<*,*>).put("left",PLAN_REST.sumOf { n.getValue(it) }) }
        return JSONObject().put("talk1",one(false)).put("talk2",one(true))
    }
    private val PLAN_REST=listOf("user","lost","noKey","guarded","wound","young")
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
    /** v6.7: {n, cut, p50, max}: how long the last [MENTION_CALLS] calls would each take to look through what [PLANNED] hides tonight.
     * n: the looks that ended; cut: 1 when the time ran out, the looks after it not taken; max holds what the one stopped had taken.
     * Apart from the count's own time, within another [MAX_MS]; null when a call begins or nothing was measured. */
    fun mentionMs(store:CallRecordStore,now:Long,inCall:()->Boolean,clock:()->Long=android.os.SystemClock::elapsedRealtime):JSONObject? = runCatching {
        val began=clock();val took=ArrayList<Long>()
        val check={ if(clock()-began>MAX_MS) throw Stopped(SLOW);if(inCall()) throw Stopped(IN_CALL) }
        var cut=0;var cutMs=0L
        try { store.autoCloseLooks(now,PLANNED,MENTION_CALLS,check) { look -> val t=clock();try { look();took+=clock()-t } catch(e:Stopped) { cutMs=clock()-t;throw e } } }
            catch(e:Stopped) { if(e.code==IN_CALL) return null;cut=1 }
        took.sort();if(took.isEmpty() && cut==0) null else JSONObject().put("n",took.size).put("cut",cut)
            .put("p50",took.getOrNull(took.size/2) ?: JSONObject.NULL).put("max",maxOf(took.lastOrNull() ?: 0L,cutMs))
    }.getOrNull()
    const val MENTION_CALLS=10
    /** The last count kept, null when there is none of this [VERSION]. */
    private fun last(v:Any?):JSONObject?=stored(v)?.takeIf { it.optInt("v")==VERSION }
    /** Nothing counted for [day] yet, and not tried in vain either. */
    internal fun due(v:Any?,day:String):Boolean=last(v).let { it==null || it.optString("day")!=day && it.optString("tried")!=day }
    /** What to keep of [r]: a good count as it is; a failed one only as err and tried on the last good one. */
    internal fun kept(v:Any?,r:JSONObject):JSONObject=if(!r.has("err")) r else (last(v)?.let { JSONObject(it.toString()) } ?: JSONObject().put("v",VERSION)).put("err",r.getString("err")).put("tried",r.getString("day"))
    /** Once a day, from the daily work: nothing when switched off, or when today is done. One that took too long or failed is
     * tried once more, then the last good count stays. */
    fun daily(context:android.content.Context,now:Long) {
        val settings=kr.callbrief.SecureSettings(context.applicationContext ?: context)
        val s=settings.snapshot()
        if(!on(s) || !due(s.opt(KEY),Telemetry.day(now))) return
        fun run()=count(kr.callbrief.IeumApplication.store(CallPipelineStartup.storage(context)),now,{ OpenUpdate.inCall(context) })
        var r=run() ?: return
        if(r.has("err")) r=run() ?: return
        if(!r.has("err")) mentionMs(kr.callbrief.IeumApplication.store(CallPipelineStartup.storage(context)),now,{ OpenUpdate.inCall(context) })?.let { r.put(MENTION,it) }
        settings.update { it.put(KEY,kept(it.opt(KEY),r).toString()) }
    }

    // ---- the heartbeat ------------------------------------------------------------------------------------------------
    private val DAY_TEXT=Regex("""\d{4}-\d{2}-\d{2}""")
    private val COUNTS=listOf("seen","upd","near","done","talk2","talk1","quiet","young","guarded","noKey","tidyMade","cos")
    private val NOW=listOf("open","confirm","noDue","past","r1","r2d21","r3d7")
    private fun stored(v:Any?):JSONObject?=when(v) { is JSONObject -> v;is String -> runCatching { JSONObject(v) }.getOrNull();else -> null }
    /** `autoClose` from the stored value: the listed numbers, the day and the two codes, whatever else is stored. */
    fun heartbeat(v:Any?):JSONObject? {
        val o=last(v) ?: return null
        fun nums(j:JSONObject?,keys:List<String>):Any=if(j==null) JSONObject.NULL else JSONObject().apply { keys.forEach { k -> put(k,(j.opt(k) as? Number)?.toLong() ?: JSONObject.NULL) } }
        fun days(j:JSONObject?,list:List<Int>):Any=if(j==null) JSONObject.NULL else JSONObject().apply { list.forEach { put("d$it",nums(j.optJSONObject("d$it"),COUNTS)) } }
        fun pair(j:JSONObject?,names:List<String>,keys:List<String>):Any=if(j==null) JSONObject.NULL else JSONObject().apply { names.forEach { put(it,nums(j.optJSONObject(it),keys)) } }
        val out=JSONObject().put("day",o.optString("day").takeIf { DAY_TEXT.matches(it) } ?: JSONObject.NULL)
            .put("err",o.optString("err").takeIf { it==SLOW || it==FAILED } ?: JSONObject.NULL)
        for(k in listOf("v","ms","items")) out.put(k,(o.opt(k) as? Number)?.toLong() ?: JSONObject.NULL)
        return out.put("r1",nums(o.optJSONObject("r1"),COUNTS)).put("r2",days(o.optJSONObject("r2"),QUIET)).put("r3",days(o.optJSONObject("r3"),PAST)).put("now",nums(o.optJSONObject("now"),NOW)).put(SKIP,nums(o.optJSONObject(SKIP),COUNTS+listOf("made","left")))
            .put("clock",pair(o.optJSONObject("clock"),listOf("both","two"),COUNTS)).put(PLAN,pair(o.optJSONObject(PLAN),listOf("talk1","talk2"),RULE_NAMES+PLAN_REST+"left")).put(MENTION,nums(o.optJSONObject(MENTION),listOf("n","cut","p50","max")))
    }
}
