package kr.callbrief.pipeline

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.co.callsummary.core.android.AndroidSqlPort
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** v7.0.3 (design v7.0.3): what looks finished is not asked about: it leaves every list and count, stays as it is in the store,
 * and is open and in front again when a call asks for it once more. Made-up companies and jobs only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FoldTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private lateinit var settings:SecureSettings
    private val day=86_400_000L
    private val start=1_793_300_000_000L
    private var now=start
    private var calls=0
    private fun <T> sql(work:(AndroidSqlPort)->T):T=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use(work)
    @Before fun setup() {
        context=RuntimeEnvironment.getApplication();settings=SecureSettings(context)
        sql { p -> p.transaction {
            p.execute("INSERT OR IGNORE INTO board_state(owner_key,revision) VALUES(?,0)",GeneralLocalStore.OWNER)
            p.execute("INSERT INTO folder_grants VALUES('g1',?,'content://generated/tree',1,1,1)",GeneralLocalStore.OWNER)
            for(i in 1..9) p.execute("INSERT INTO recordings(recording_id,owner_key,grant_id,document_id,display_name,mime_type,byte_count,first_seen_ms,last_seen_ms,source_seq,source_version,head_revision) VALUES('rec$i',?,'g1','rec$i','rec$i.m4a','audio/mp4',10,0,0,$i,1,1)",GeneralLocalStore.OWNER)
            null
        } }
    }
    private fun <T> store(work:(CallRecordStore)->T):T=CallRecordStore(context){ now }.use(work)
    private fun transcript(company:String):CallTranscript { val n=++calls
        return CallTranscript("rec$n",1,"%064x".format(n),now,60_000,if(company=="가나건재") "010-5555-6666" else "010-7777-6666","자막 $n",emptyList(),"m","b".repeat(64),true) }
    private fun call(company:String,vararg tasks:JSONObject):List<CallRecordStore.Applied> {
        val t=transcript(company)
        val a=JSONObject().put("summary","인사만 나눔").put("keyPoints",JSONArray()).put("counterpartCompany",company).put("tasks",JSONArray(tasks.toList()))
        return store { db -> db.insert(t);db.applyAnalysis(CallRecordStore.recordId(t),ClaudeCallAnalysis.parse(a)) }
    }
    private fun task(op:String,title:String,id:String?=null,due:String?=null)=JSONObject().put("op",op).put("taskId",id ?: JSONObject.NULL).put("title",title).put("due",due ?: JSONObject.NULL).put("quote","근거")
    private fun mark(id:String,due:String?=null)=sql { it.execute("UPDATE workflow_items SET status='needs_confirmation',due_text=COALESCE(?,due_text) WHERE id=?",due,id) }
    private fun tidy(vararg ops:JSONObject)=store { it.applyTidy(JSONObject().put("tasks",JSONArray(ops.toList()))) }
    private fun shown()=store { it.openItems() }.map { it.id }
    private fun folded()=store { it.foldedItems() }.map { it.id }
    private fun counts()=AutoHide.heartbeat(settings.snapshot()).getJSONObject("fold")
    private fun date(days:Long)=CallRecordStore.kstDay(now).plusDays(days).toString()
    /** An item of 가나건재 made on day 0 that looks finished, on day 5. */
    private fun finished(title:String="창호 도면 송부"):String { val id=call("가나건재",task("create",title)).single().itemId;mark(id);now+=5*day;return id }

    @Test fun theRuleIsTheSameInTheStoreAndInTheCode() {
        val id=call("가나건재",task("create","창호 도면 송부")).single().itemId;val today=date(0)
        for((due,out) in listOf("" to true,date(-1) to true,today to false,date(1) to false,"다음 주" to true," ${date(1)} " to false)) {
            mark(id,due);assertEquals("'$due'",out,CallRecordStore.folded("needs_confirmation",due,today))
            assertEquals("'$due'",if(out) listOf(id) else emptyList<String>(),folded());assertEquals("'$due'",if(out) emptyList<String>() else listOf(id),shown())
        }
        assertFalse(CallRecordStore.folded("open","",today))
    }
    @Test fun itLeavesEveryListAndCountAndTheStoreKeepsIt() {
        val id=finished();mark(id,date(-1));val other=call("가나건재",task("create","벽지 고르기")).single().itemId
        store { s ->
            assertEquals(listOf(other),s.openItems().map { it.id });assertEquals(1,s.openCount());assertEquals(listOf(other),s.openTodos().map { it.id });assertTrue(s.dueItems(CallRecordStore.kstDay(now)).isEmpty())
            val co=s.companies().single { it.name=="가나건재" };assertEquals(1,co.openTasks);assertEquals(listOf(other),s.companyDetail(co.id)!!.tasks.map { it.id })
            assertEquals(listOf(id),s.foldedItems().map { it.id });assertEquals(1,s.foldedCount());assertTrue("an update on its way still finds it",id in s.openTaskIds())
            val state=s.tidyState(true,now);assertEquals(2,state.getJSONArray("tasks").length());assertFalse(state.has("quiet"))
            ContactCards.touch(s) { s.cardKeysOfItem(id) };ContactCards.flushPending(s)
            assertEquals(listOf(other),ContactCards.get(context,"010-5555-6666")!!.openTasks.map { it.id })
        }
        val t=transcript("가나건재");now+=day
        store { db -> db.insert(t.copy(originalStartedAtMs=now));assertEquals(listOf(other),db.request(db.record(CallRecordStore.recordId(t))!!).openTasks.map { it.id }) }
    }
    @Test fun oneWithItsDayStillToComeStaysUntilThatDayIsOver() {
        val id=call("가나건재",task("create","창호 도면 송부")).single().itemId;mark(id,date(0));val before=StatusLights.dbFile(context).let { shown();it.readBytes() }
        assertEquals(listOf(id),shown());now+=day;assertTrue(shown().isEmpty());assertEquals(listOf(id),folded())
        assertArrayEquals("nothing is written",before,StatusLights.dbFile(context).readBytes())
    }
    /** "아직 안 됐어요, 도면 보내 주세요": the same job without a date. Before v7.0.3 it was dropped as a duplicate and the item stayed. */
    @Test fun askedForAgainWithoutADateItIsOpenAndFirst() {
        val id=finished();call("가나건재",task("create","벽지 고르기"));now+=day
        val a=call("가나건재",task("create","창호 도면 송부")).single();assertTrue(a.duplicate);assertFalse(a.applied)
        val open=store { it.openItems() };assertEquals("in front of what was made later",id,open.first().id);assertEquals(2,open.size);assertEquals("open",open.first().status);assertTrue(folded().isEmpty())
        val today=CallRecordStore.kstDay(now);assertEquals(listOf(id),HomeScreen.firstLook(open,today).map { it.id })
        assertEquals(1,counts().getInt("backCreate"));assertEquals(0,counts().getInt("backUpdate"))
    }
    @Test fun aNearTitleOpensItAndAnotherCompanysJobIsItsOwn() {
        val id=finished();now+=day
        val b=call("다라설비",task("create","창호 도면 송부")).single();assertTrue(b.applied);assertEquals(listOf(b.itemId),shown());assertEquals(listOf(id),folded())
        now+=day;val a=call("가나건재",task("create","창호 도면 송부하기")).single();assertFalse(a.applied);assertEquals(setOf(id,b.itemId),shown().toSet())
    }
    @Test fun aCallFromBeforeTheLastWordOnItOpensNothing() {
        val id=finished();val late=now;now=start-day;call("가나건재",task("create","창호 도면 송부"));now=late
        assertEquals(listOf(id),folded());assertTrue(shown().isEmpty());assertEquals(0,counts().getInt("backCreate"))
    }
    @Test fun callsAndTheTidyAreCountedApartAndOnlyWhenNew() {
        val a=call("가나건재",task("create","창호 도면 송부")).single().itemId;val b=call("가나건재",task("create","벽지 고르기")).single().itemId
        now+=day;repeat(2) { now+=day;call("가나건재",task("done_suggested","창호 도면 송부",a)) }
        repeat(2) { tidy(JSONObject().put("op","done_suggested").put("id",b)) }
        assertEquals(setOf(a,b),folded().toSet());counts().let { assertEquals(1,it.getInt("markCall"));assertEquals(1,it.getInt("markTidy"));assertEquals(0,it.getInt("backUpdate")) }
        now+=day;call("가나건재",task("update","창호 도면 다시 송부",a));assertEquals(listOf(a),shown());assertEquals(1,counts().getInt("backUpdate"))
    }
    /** What the user sees is never joined into one that looks finished. */
    @Test fun theTidyDoesNotJoinAShownItemIntoOneThatLooksFinished() {
        val id=finished();val b=call("가나건재",task("create","벽지 고르기")).single().itemId
        assertEquals(0,tidy(JSONObject().put("op","merge").put("id",b).put("into",id)));assertEquals(listOf(b),shown());assertEquals(listOf(id),folded())
    }
    /** An item the tidy made counts as nobody's for a call: its title stays, but news of it opens it again. */
    @Test fun anItemTheTidyMadeIsOpenedByNews() {
        tidy(JSONObject().put("op","create").put("title","타일 색상 회신").put("basis","11/5").put("due",date(3)))
        val id=shown().single();mark(id);now+=day
        call("가나건재",task("update","타일 색상 다시 회신",id))
        val i=store { it.openItems() }.single();assertEquals("open",i.status);assertEquals("타일 색상 회신",i.title);assertNotNull(i.aiNote);assertEquals(1,counts().getInt("backUpdate"))
    }
    /** And said to be done it looks finished like any other, not first on home because it was spoken of today. */
    @Test fun anItemTheTidyMadeLooksFinishedWhenACallSaysSo() {
        tidy(JSONObject().put("op","create").put("title","타일 색상 회신").put("basis","11/5"));val id=shown().single();now+=day
        call("가나건재",task("done_suggested","타일 색상 회신",id));assertTrue(shown().isEmpty());assertEquals(listOf(id),folded());assertEquals(1,counts().getInt("markCall"))
    }
    /** "보냈어요. 고쳐서 다시 보낼게요": in either order the first goes and the new one is made. */
    @Test fun doneAndAskedForOnceMoreInOneCallIsANewItem() {
        for(first in listOf(true,false)) {
            val id=call("가나건재",task("create",if(first) "창호 도면 송부" else "벽지 고르기")).single().itemId;val title=if(first) "창호 도면 송부" else "벽지 고르기";now+=day
            val ops=listOf(task("done_suggested",title,id),task("create",title));val made=call("가나건재",*(if(first) ops else ops.reversed()).toTypedArray()).single { it.op=="create" }
            assertTrue(made.applied);assertTrue(made.itemId in shown());assertTrue(id in folded());now+=day
        }
    }
    /** Brought back with a new date after the state went up: the night's proposal from before leaves it alone. */
    @Test fun aProposalFromBeforeItCameBackIsSkipped() {
        val id=finished();val rev=store { it.tidyState(true,now) }.getJSONArray("tasks").getJSONObject(0).getLong("rev")
        call("가나건재",task("create","창호 도면 송부",due=date(2)))
        assertEquals(0,tidy(JSONObject().put("op","rewrite").put("id",id).put("title","창호 도면 송부").put("due","").put("rev",rev)))
        assertEquals(date(2),store { it.openItems() }.single().due)
    }
    /** One brought back after long is read past newer ones, and not folded with the old ones. */
    @Test fun broughtBackAfterLongItIsNotPastTheLimit() {
        val id=finished();now+=30*day
        for(i in 1..CallRecordStore.OPEN_LIMIT+1) store { it.addUserItem("새 일 $i") }
        now+=day;call("가나건재",task("create","창호 도면 송부"))
        val open=store { it.openItems() };assertEquals(id,open.first().id)
        assertTrue(TasksScreen.split(open,emptyList(),CallRecordStore.kstDay(now)).first.any { it.id==id })
    }
    /** The hidden set and its numbers know nothing of it. */
    @Test fun theHiddenItemsNumbersStayTheirOwn() {
        val json="""{"tasks":{"autoClose":"on","rules":["r3"],"pastDays":7}}""";AutoClose.apply(settings,json);AutoHide.apply(context,settings,json)
        val h=call("다라설비",task("create","벽지 고르기",due=date(1))).single().itemId;now+=20*day;var t=0L
        store { AutoHide.nightly(context,it,now,{ false },{ t++ }) };assertEquals(setOf(h),AutoHide.ids(context).keys)
        val id=finished();fun own()=AutoHide.heartbeat(settings.snapshot()).let { listOf("hidden","back","hide","dupAfterHide").map { k -> it.get(k).toString() } }
        val before=own();call("가나건재",task("create","창호 도면 송부"));assertEquals(before,own());assertEquals(listOf(id),shown());assertEquals(1,counts().getInt("backCreate"))
    }

    private fun views(v:View):List<View> =listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
    @Test fun theScreenSaysItAndAsksNothing() {
        now=System.currentTimeMillis()
        val ids=listOf("창호 도면 송부","벽지 고르기","타일 색상 회신").map { call("가나건재",task("create",it)).single().itemId }
        mark(ids[0]);mark(ids[1]);mark(ids[2],date(1));kr.callbrief.IeumApplication.shutdown()
        val a=launchMain(Screen.TASKS);fun tag(t:String)=a.window.decorView.findViewWithTag<View>(t)
        repeat(300) { shadowOf(Looper.getMainLooper()).idle();if(tag("tasks_looks_done")==null) Thread.sleep(10) }
        fun words()=views(a.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }
        assertEquals("끝난 것으로 보이는 일 2개 보기 ›",(tag("tasks_looks_done") as TextView).text.toString())
        assertTrue("its day is still to come",tag("task_${ids[2]}").isShown);assertTrue(words().any { it.contains("끝난 것으로 보여요") });assertNull(tag("task_${ids[0]}"))
        assertTrue(words().toString(),words().none { it.contains("끝났는지") })
        tag("tasks_looks_done").performClick();shadowOf(Looper.getMainLooper()).idle()
        assertTrue(tag("task_${ids[0]}").isShown && tag("task_${ids[1]}").isShown);assertTrue(words().none { it.contains("끝났는지") })
    }
}
