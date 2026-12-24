package kr.callbrief.pipeline

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The check row of the check list and the company page (design G3, r8-5; v7.0 without badges): the title, the META line
 * ("확인 필요, 한빛철강 김민수 님, 오늘 요청"), the AI's note, then [다 됐어요] at the end. Only an item a call made opens anything: the whole row and the
 * person's name in the META line open that call. An item the user wrote or the morning tidy made shows no press at all. */
internal object CheckRows {
    /** [personId]: the person of the call that made the item (v2.8): the name in the META line then opens the person page
     * instead of the call (the rest of the row still opens the call). */
    fun row(a:MainActivity,item:OpenItem,status:String=item.status,company:String?=item.company,onDone:((View)->Unit)?=null,personId:String?=null,
            /** v3.9 r20-2: [틀렸어요] beside [다 됐어요]; never on an item the user wrote ([TaskActions.canBeWrong]). */ onWrong:((View)->Unit)?=null):LinearLayout {
        val open:(()->Unit)?=item.recordId?.let { id -> { a.openCall(id,item.callMs ?: item.createdMs) } }
        val openWho:(()->Unit)?=personId?.let { id -> { a.openPerson(id) } } ?: open
        val outer=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL;setPadding(CallUi.dp(a,16),CallUi.dp(a,16),CallUi.dp(a,16),CallUi.dp(a,if(onDone!=null) 12 else 16)) }
        if(open!=null) outer.apply { isClickable=true;isFocusable=true;background=CallUi.rowRipple();CallUi.onTap(this,action=open) }
        else outer.apply { isClickable=false;isFocusable=false;background=null }
        // 1. The title, without the "○○ 님께" the META line already says.
        val title=CallUi.shortTitle(item.title,item.counterpart)
        outer.addView(CallUi.text(a,title,CallUi.SUMMARY,true).apply { tag="task_title";setPadding(0,0,0,0) })
        // 2. META: "확인 필요" first (v3.3: a number or date may have been misheard, or the item was only loosely asked for), the
        // state ("진행 중"), the company, who asked and when. The name is a link to that call when a call made the item.
        val state=CallUi.stateWords(status)
        // A name written with its number shows the name only; a bare number (no name known) stays a number.
        val person=item.counterpart?.takeIf { it.isNotBlank() }?.let { CallRecordStore.noNumber(it) ?: it }?.let(CallUi::who)
        // v6.3: with an agreed time still to come, it follows ("어제 요청, 내일 14:00").
        val asked=listOfNotNull(CallUi.requested(item.createdMs).takeIf { it.isNotEmpty() },DueTime.words(item.due,item.dueTime,CallUi.today()).takeIf { item.status!="needs_confirmation" }).joinToString(", ")
        val named=!company.isNullOrBlank()
        if(item.tentative || state.isNotEmpty() || named || person!=null || asked.isNotEmpty()) {
            val link=person!=null && openWho!=null
            val spare=if(link) CallUi.touchSpare(a) else 0
            val meta=CallUi.FlowRow(a,reach=spare).apply { tag="task_meta" }
            if(item.tentative) meta.addView(CallUi.unsurePiece(a,state.isNotEmpty() || named || person!=null || asked.isNotEmpty()))
            if(state.isNotEmpty()) meta.addView(CallUi.piece(a,if(named || person!=null || asked.isNotEmpty()) "$state," else state,"task_state",CallUi.INK,CallUi.Weight.SEMIBOLD))
            if(company!=null && named) meta.addView(CallUi.piece(a,if(person==null && asked.isNotEmpty()) "$company," else company,"task_company"))
            if(person!=null) meta.addView(CallUi.piece(a,if(asked.isNotEmpty()) "$person," else person,
                when { personId!=null -> "task_who_person";open!=null -> "task_who_link";else -> "task_who_name" },
                if(openWho!=null) CallUi.ACCENT else CallUi.SUBTLE,if(openWho!=null) CallUi.Weight.MEDIUM else CallUi.Weight.REGULAR).apply {
                if(openWho!=null) { isClickable=true;isFocusable=true;background=CallUi.ripple(a,null,8);minHeight=CallUi.dp(a,CallUi.LINK_DP);gravity=Gravity.CENTER_VERTICAL
                    contentDescription=if(personId!=null) "$person 보기" else "$person 통화 보기";CallUi.onTap(this,action=openWho) }
            })
            if(asked.isNotEmpty()) meta.addView(CallUi.piece(a,asked,"task_who"))
            outer.addView(meta,LinearLayout.LayoutParams(-1,-2).apply { topMargin=CallUi.dp(a,3)-spare;bottomMargin=-spare })
        }
        // 3. The AI's note.
        CallUi.aiNoteRow(a,item.aiNote)?.let { outer.addView(it) }
        // 4. [다 됐어요] at the end of the row.
        onDone?.let { act -> outer.addView(CallUi.taskButtons(a,item.title,outer,act,onWrong?.takeIf { TaskActions.canBeWrong(item) }),
            LinearLayout.LayoutParams(-2,-2).apply { gravity=Gravity.END;topMargin=CallUi.dp(a,6) }) }
        outer.contentDescription=listOfNotNull(company?.takeIf { it.isNotBlank() },CallUi.UNSURE.takeIf { item.tentative },state.takeIf { it.isNotEmpty() },title,person,asked.takeIf { it.isNotEmpty() }).joinToString(", ")+(if(open!=null) ". 눌러서 통화 보기" else "")
        return outer
    }
}

/** "체크할 일": every open to-do, grouped by the day it was asked for, each with one "다 됐어요" button (and a 5 second undo).
 * Completion is always the user's explicit action (the AI only ever marks "확인 필요"). */
internal class TasksScreen(a:MainActivity):AppScreen(a) {
    private val body:LinearLayout get()=a.column
    private var items:List<OpenItem> =emptyList()
    private var done:List<OpenItem> =emptyList()
    /** v6.0: open items gone quiet ([AutoHide]): not counted, at the very end. */
    private var quiet:List<OpenItem> =emptyList()
    /** v7.0.3: open items that look finished ([CallRecordStore.folded]): not asked about, not counted, in one line at the end. */
    private var finished:List<OpenItem> =emptyList()
    private var finishedTotal=0
    private var companies:List<String> =emptyList()
    /** v4.4 r25-3: this morning's to-dos by id, in the report's order. */
    private var reportIds:List<String> =emptyList()
    /** r25 review: every open to-do counted ([CallRecordStore.openCount]); [items] stops at [CallRecordStore.OPEN_LIMIT]. */
    private var openTotal=-1
    /** The list was read at least once (so it can be drawn at once when the screen comes back, and read again behind it). */
    private var loaded=false
    internal companion object {
        const val LATER_GROUP="그전에 요청한 일"
        /** v4.4 r25-3: the to-dos of this morning's report, first and in the report's order. */
        const val REPORT_GROUP="오늘 아침 보고에 든 일"
        /** v4.4 r25-3: open by default only what was asked for or talked about in the last this many days, or is in this morning's
         * report; the rest folds into one "지난 일 n개 보기" (nothing is closed or deleted, the store is as it was). */
        const val RECENT_DAYS=7L
        /** When the to-do was last heard of: its request, the call it came from, or the last call that spoke of it (v7.0.3). */
        fun heardMs(i:OpenItem)=maxOf(i.askedMs,i.callMs ?: 0L)
        /** r25 review: a to-do due today or tomorrow, or past its day, stays open when it was asked for within this many days. */
        const val DUE_RECENT_DAYS=14L
        private fun dueDay(i:OpenItem)=runCatching { java.time.LocalDate.parse(i.due.trim().take(10)) }.getOrNull()
        /** Shown open, and folded away. Open: in this morning's report, heard of within [RECENT_DAYS] days (KST days), or due by
         * tomorrow and asked for within [DUE_RECENT_DAYS] days. */
        fun split(all:List<OpenItem>,reportIds:List<String>,today:java.time.LocalDate):Pair<List<OpenItem>,List<OpenItem>> {
            val from=today.minusDays(RECENT_DAYS-1);val dueFrom=today.minusDays(DUE_RECENT_DAYS-1)
            fun since(ms:Long,day:java.time.LocalDate)=ms>0 && !CallRecordStore.kstDay(ms).isBefore(day)
            val (open,past)=all.partition { i -> i.id in reportIds || since(heardMs(i),from) ||
                (dueDay(i)?.let { !it.isAfter(today.plusDays(1)) } == true && since(i.createdMs,dueFrom)) }
            return open to past.sortedByDescending(::heardMs)
        }
        /** The ids of this morning's to-dos (report today[]), in its order; empty without today's report. */
        fun reportIds(report:org.json.JSONObject?):List<String> {
            val t=report?.optJSONArray("today") ?: return emptyList()
            return (0 until t.length()).mapNotNull { t.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotBlank() } }.distinct()
        }
    }
    /** Rows drawn at once; the rest follow in parts of this size (review #28: hundreds of open items). */
    internal val FIRST_ROWS=30

    /** The folded lines ("오래된 일", "끝낸 일") that are open; they stay open when the list is drawn again and across a restart. */
    private val opened=mutableSetOf<String>()

    override fun enter() {
        if(loaded) render(true) else { body.removeAllViews();CallUi.band(body,"체크할 일");CallUi.loading(body) }
        load()
    }
    /** The check tab tapped while it is in front: the list from the top, the folds closed. */
    override fun reselect() { opened.clear();if(loaded) render(true);load();CallUi.scrollTo(body,0) }
    override fun save(out:Bundle) { out.putStringArrayList("tasks_open",ArrayList(opened)) }
    override fun restore(saved:Bundle) { opened.clear();saved.getStringArrayList("tasks_open")?.let(opened::addAll) }

    private fun load() {
        a.lifecycleScope.launch {
            val ids=withContext(Dispatchers.IO) { runCatching { reportIds(kr.callbrief.pipeline.report.ReportFetch.today(a)) }.getOrDefault(emptyList()) }
            var gone:List<OpenItem> =emptyList();var over:List<OpenItem> =emptyList();var overTotal=0
            val result=withContext(Dispatchers.IO) { runCatching { kr.callbrief.IeumApplication.store(CallPipelineStartup.storage(a)).let { s ->
                val open=s.openItems(ids)
                gone=runCatching { s.quietItems() }.getOrDefault(emptyList())
                over=runCatching { s.foldedItems() }.getOrDefault(emptyList());overTotal=runCatching { s.foldedCount() }.getOrDefault(0)
                openTotal=runCatching { s.openCount() }.getOrDefault(-1)
                people=runCatching { s.personIdsOf((open+gone+over).mapNotNull { it.recordId }) }.getOrDefault(emptyMap())
                Triple(open,runCatching { s.doneItems(System.currentTimeMillis()-7*86_400_000L) }.getOrDefault(emptyList()),
                    runCatching { s.companies().map { it.name } }.getOrDefault(emptyList())) } } }
            if(!live())return@launch
            result.onSuccess { (i,d,c) -> items=i;done=d;companies=c;quiet=gone;finished=over;finishedTotal=overTotal;reportIds=ids;loaded=true }
            render(result.isSuccess)
        }
    }

    /** Grouped by when they were asked for, the last spoken of first. v4.4 r25-3: before them, the to-dos of this morning's report ([ids]) in the report's order. */
    internal fun groups(all:List<OpenItem>,ids:List<String> =emptyList()):List<Pair<String,List<OpenItem>>> {
        val today=CallUi.today()
        fun day(i:OpenItem)=CallRecordStore.kstDay(i.createdMs)
        val byId=all.associateBy { it.id }
        val inReport=ids.mapNotNull(byId::get)
        val others=all-inReport.toSet()
        val rest=others.sortedByDescending { it.askedMs }
        return listOf(REPORT_GROUP to inReport,"오늘 요청한 일" to rest.filter { day(it)==today },
            "어제 요청한 일" to rest.filter { day(it)==today.minusDays(1) },LATER_GROUP to rest.filter { day(it)<today.minusDays(1) })
            .filter { it.second.isNotEmpty() }
    }

    /** The person of each item's call, by record id: "김민수 님" opens their page (v2.8). */
    @Volatile private var people:Map<String,String> =emptyMap()
    /** [plain]: without the words of its state (the line above the rows says it). */
    private fun taskView(item:OpenItem,plain:Boolean=false)=CheckRows.row(a,item,status=if(plain) "" else item.status,
        onDone={ row -> TaskActions.complete(a,item,row) { load() } },personId=item.recordId?.let(people::get),
        onWrong={ row -> TaskActions.wrong(a,item,row) { load() } }).apply { tag="task_${item.id}" }
    /** r25 review: "지난 일" can be hundreds of rows: the first [FIRST_ROWS] at once, the rest a part per frame (same drawing only). */
    private fun pastRows(past:List<OpenItem>,listTag:String="tasks_old_list",plain:Boolean=false):(LinearLayout)->Unit = { holder ->
        val gen=drawing
        val sheet=CallUi.list(a,past.take(FIRST_ROWS).map { taskView(it,plain) },inset=16).apply { tag=listTag }
        holder.addView(sheet)
        val queue=ArrayDeque(past.drop(FIRST_ROWS))
        fun next() {
            if(gen!=drawing || !live()) return
            CallUi.addRows(a,sheet,(0 until FIRST_ROWS).mapNotNull { queue.removeFirstOrNull() }.map { taskView(it,plain) },inset=16)
            if(queue.isNotEmpty()) body.post { next() }
        }
        if(queue.isNotEmpty()) body.post { next() }
    }
    /** A folded line that opens in place: [label] is a quiet link, the rows below it appear when it is tapped. */
    private fun fold(label:String,tag:String,rows:()->List<View>):View = foldWith(label,tag) { holder -> holder.addView(CallUi.list(a,rows(),inset=16)) }
    private fun foldWith(label:String,tag:String,fill:(LinearLayout)->Unit):View {
        val box=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL }
        val holder=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL;visibility=View.GONE;this.tag=tag+"_rows" }
        var built=false
        fun build() { if(!built) { built=true;fill(holder) } }
        if(tag in opened) { build();holder.visibility=View.VISIBLE }
        box.addView(CallUi.linkButton(a,label) {
            build()
            holder.visibility=if(holder.visibility==View.GONE) View.VISIBLE else View.GONE
            if(holder.visibility==View.VISIBLE) opened+=tag else opened-=tag
        }.apply { this.tag=tag },LinearLayout.LayoutParams(-2,-2).apply { marginStart=-CallUi.dp(a,6) })
        box.addView(holder)
        return box
    }

    /** Which drawing is the latest: parts of an older drawing still waiting to be added are dropped. */
    private var drawing=0
    private fun render(ok:Boolean) {
        val keep=CallUi.scrollY(body)
        body.removeAllViews();drawing++
        if(!ok && !loaded) { CallUi.band(body,"체크할 일");CallUi.retryCard(body,"체크할 일을 읽지 못했어요. 다시 불러와 주세요.") { enter() };return }
        if(!ok) Toast.makeText(a,"새로 읽지 못해서 전에 읽은 목록을 보여드려요.",Toast.LENGTH_SHORT).show()
        CallUi.band(body,"체크할 일","${maxOf(openTotal,items.size)}개 남았어요")
        if(items.isEmpty()) body.addView(CallUi.card(a).apply { addView(CallUi.text(a,"체크할 일이 없어요.",CallUi.SUMMARY,color=CallUi.OK)) })
        // The first rows are drawn now; the rest of every group follows a part at a time, in the same sheets.
        val later=ArrayList<Pair<LinearLayout,List<OpenItem>>>()
        var budget=FIRST_ROWS
        // v4.4 r25-3: open only this morning's to-dos and what was heard of in the last 7 days; the rest (11/22: 307 open,
        // half of them over 8 days old, never marked done) folds into one line at the end, newest first. Nothing is closed.
        val (recent,past)=split(items,reportIds,CallUi.today())
        for((name,shown) in groups(recent,reportIds)) {
            body.addView(CallUi.section(a,name,"${shown.size}개"))
            val now=shown.take(budget.coerceAtLeast(0));budget-=now.size
            val sheet=CallUi.list(a,now.map { taskView(it) },inset=16).apply { this.tag="tasks_list_$name" }
            body.addView(sheet)
            if(now.size<shown.size) later+=sheet to shown.drop(now.size)
        }
        if(items.isNotEmpty() && recent.isEmpty()) body.addView(CallUi.card(a).apply { tag="tasks_recent_none"
            addView(CallUi.text(a,"최근 7일에 생긴 체크할 일은 없어요.",CallUi.BODY,color=CallUi.SUBTLE)) })
        if(past.isNotEmpty()) body.addView(foldWith("지난 일 ${past.size}개 보기 ›","tasks_old",pastRows(past)))
        // Finished in the last 7 days (to look at, not to change), and the user's own items.
        if(done.isNotEmpty()) {
            body.addView(CallUi.gap(a,16))
            // v3.9 r20 review M2: what was taken out with [틀렸어요] is here too, marked so, with its own [되돌리기].
            body.addView(fold("끝낸 일 보기 (7일) ›","tasks_done") { done.map { d -> CheckRows.row(a,d,status="").apply { tag="done_${d.id}"
                if(d.status==CallRecordStore.WRONG) {
                    addView(CallUi.text(a,TaskActions.WRONG_MARK,CallUi.ASIDE,true,CallUi.SUBTLE).apply { tag="done_wrong_mark";setPadding(0,CallUi.dp(a,6),0,0) })
                    addView(CallUi.linkButton(a,"되돌리기") { TaskActions.restoreWrong(a,d) { load() } }.apply { tag="done_wrong_undo";contentDescription="${d.title}, 틀린 일에서 되돌리기" },
                        LinearLayout.LayoutParams(-2,-2).apply { marginStart=-CallUi.dp(a,6) })
                } else alpha=0.6f } } })
        }
        // v7.0.3: what looks finished: said, not asked; back in front when it is asked for again.
        if(finished.isNotEmpty()) body.addView(foldWith("끝난 것으로 보이는 일 ${maxOf(finishedTotal,finished.size)}개 보기 ›","tasks_looks_done",pastRows(finished,"tasks_looks_done_list",true)))
        // v6.0: not heard of for long, or said to be done: still open in the store, shown again when a call mentions it.
        if(quiet.isNotEmpty()) body.addView(foldWith("조용해진 일 ${quiet.size}개 ›","tasks_quiet") { holder -> holder.addView(CallUi.list(a,quiet.map { taskView(it) },inset=16)) })
        body.addView(CallUi.button(a,"+ 직접 적기") { addOwn() }.apply { tag="task_add" },LinearLayout.LayoutParams(-1,-2).apply { topMargin=CallUi.dp(a,16) })
        if(later.isNotEmpty()) drawLater(drawing,later)
        a.putBack(keep)
    }
    /** Adds the rows that were held back, [FIRST_ROWS] per frame, while the same drawing is on the screen. */
    private fun drawLater(gen:Int,parts:List<Pair<LinearLayout,List<OpenItem>>>) {
        val queue=ArrayDeque(parts.flatMap { (sheet,rows) -> rows.map { sheet to it } })
        fun next() {
            if(gen!=drawing || !live()) return
            repeat(FIRST_ROWS) { val (sheet,item)=queue.removeFirstOrNull() ?: return@repeat;CallUi.addRows(a,sheet,listOf(taskView(item)),inset=16) }
            if(queue.isNotEmpty()) body.post { next() }
        }
        body.post { next() }
    }

    /** "직접 적기": a title and a company from the list (or none); saved as the user's own check item. An empty title keeps
     * the sheet open with a word about it (review #26). */
    private fun addOwn() {
        val title=CallUi.sheetInput(a,hint="무엇을 해야 하나요",tag="add_title")
        val names=listOf("업체 없음")+companies
        // The company list in the same big type as the rest of the sheet (the stock spinner rows are small).
        val big=object:ArrayAdapter<String>(a,android.R.layout.simple_spinner_dropdown_item,names) {
            private fun fit(v:View)=v.apply { (this as? TextView)?.let { t -> t.textSize=CallUi.BODY;t.setTextColor(CallUi.INK);t.typeface=CallUi.font(context,CallUi.Weight.REGULAR)
                t.minHeight=CallUi.dp(a,56);t.gravity=android.view.Gravity.CENTER_VERTICAL
                t.setPaddingRelative(CallUi.dp(a,12),0,CallUi.dp(a,12),0) } }
            // The closed list shows a chevron on the right so it reads as "press to choose".
            override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup)=fit(super.getView(position,convertView,parent)).apply {
                (this as? TextView)?.setCompoundDrawablesRelativeWithIntrinsicBounds(null,null,CallUi.icon(a,"chevron",CallUi.SUBTLE,22),null) }
            override fun getDropDownView(position:Int,convertView:View?,parent:android.view.ViewGroup)=fit(super.getDropDownView(position,convertView,parent)).apply { setBackgroundColor(CallUi.CARD) }
        }
        val pick=Spinner(a).apply { adapter=big;tag="add_company";minimumHeight=CallUi.dp(a,56);background=CallUi.sheet(a,CallUi.CHIP,radius=14)
            setPopupBackgroundDrawable(CallUi.sheet(a,CallUi.CARD,radius=14));setPadding(CallUi.dp(a,4),0,CallUi.dp(a,4),0) }
        val box=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL
            addView(title,LinearLayout.LayoutParams(-1,-2))
            addView(CallUi.text(a,"업체",CallUi.ASIDE,color=CallUi.SUBTLE).apply { setPadding(CallUi.dp(a,4),CallUi.dp(a,14),0,CallUi.dp(a,6)) })
            addView(pick,LinearLayout.LayoutParams(-1,-2)) }
        CallUi.sheetDialog(a,"체크할 일 직접 적기",body=box,primary="저장",
            validate={ if(title.text.isNullOrBlank()) "무엇을 할지 적어 주세요" else null },
            onPrimary={ save(title.text.toString(),names.getOrNull(pick.selectedItemPosition)?.takeIf { pick.selectedItemPosition>0 }) },secondary="취소")
    }
    internal fun save(title:String,company:String?) {
        if(title.isBlank()) { Toast.makeText(a,"적을 내용을 넣어 주세요.",Toast.LENGTH_SHORT).show();return }
        a.lifecycleScope.launch {
            val id=withContext(Dispatchers.IO) { runCatching { kr.callbrief.IeumApplication.store(CallPipelineStartup.storage(a)).addUserItem(title,company) }.getOrNull() }
            if(!live())return@launch
            Toast.makeText(a,if(id!=null) "체크할 일에 넣었어요" else "저장하지 못했어요",Toast.LENGTH_SHORT).show()
            load()
        }
    }
}
