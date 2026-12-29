package kr.callbrief.pipeline

import android.content.Context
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** v6.0 (design v6.0 7절): items gone quiet are left out of every list, nothing is written for it, and a call that mentions one
 * brings it back. Made-up companies and jobs only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AutoHideTest:ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val day=86_400_000L
    private val start=1_793_300_000_000L
    private var now=start
    private var calls=0
    private lateinit var settings:SecureSettings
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
    /** One analysed call with [company] at [now]. */
    private fun call(company:String,summary:String,vararg tasks:JSONObject,phone:String=if(company=="가나건재") "010-5555-6666" else "010-7777-6666"):List<CallRecordStore.Applied> {
        val n=++calls
        val t=CallTranscript("rec$n",1,"%064x".format(n),now,60_000,phone,"자막 $n",emptyList(),"m","b".repeat(64),true)
        val a=JSONObject().put("summary",summary).put("keyPoints",JSONArray()).put("counterpartCompany",company).put("tasks",JSONArray(tasks.toList()))
        return store { db -> db.insert(t);db.applyAnalysis(CallRecordStore.recordId(t),ClaudeCallAnalysis.parse(a)) }
    }
    private fun task(op:String,title:String,id:String?=null,due:String?=null)=JSONObject().put("op",op).put("taskId",id ?: JSONObject.NULL).put("title",title).put("due",due ?: JSONObject.NULL).put("quote","근거")
    private fun switch(json:String) { AutoClose.apply(settings,json);AutoHide.apply(context,settings,json) }
    private fun on()=switch("""{"tasks":{"autoClose":"on","rules":["r1","r2"],"quietDays":14}}""")
    private fun night(inCall:Boolean=false) { var t=0L;store { AutoHide.nightly(context,it,now,{ inCall },{ t++ }) } }
    /** A look whose clock runs past the limit. */
    private fun slowNight() { var t=0L;store { AutoHide.nightly(context,it,now,{ false },{ t+=AutoClose.MAX_MS+1;t }) } }
    /** A look with [work] done by another thread's hand before it ends. */
    private fun nightWhile(work:()->Unit) { var t=0L;var done=false;store { AutoHide.nightly(context,it,now,{ if(!done) { done=true;work() };false },{ t++ }) };assertTrue(done) }
    /** An item of 가나건재 that went quiet: made on day 0, looked at on day 20. */
    private fun quietItem(title:String="창호 도면 송부"):String {
        val id=call("가나건재","인사만 나눔",task("create",title)).single().itemId;now+=20*day;night();return id }
    private fun shown()=store { it.openItems().map { i -> i.id } }

    @Test fun offItHidesNothingAndOnItHidesFromEveryListTheSameWay() {
        val id=quietItem();assertTrue(AutoHide.ids(context).isEmpty());assertEquals(listOf(id),shown())
        switch("""{"tasks":{"autoClose":"on"}}""");night();assertEquals("no rule listed",listOf(id),shown())
        on();night(inCall=true);assertEquals("not during a call",listOf(id),shown())
        val sealed=StatusLights.dbFile(context);val before=sealed.readBytes()
        night();assertEquals(mapOf(id to "r2"),AutoHide.ids(context))
        store { s ->
            assertTrue(s.openItems().isEmpty());assertTrue(s.openItems(listOf(id)).isEmpty());assertEquals(0,s.openCount());assertTrue(s.openTodos().isEmpty())
            val co=s.companies().single { it.name=="가나건재" };assertEquals(0,co.openTasks);assertTrue(s.companyDetail(co.id)!!.tasks.isEmpty())
            assertEquals(listOf(id),s.quietItems().map { it.id });assertTrue("a late update still finds it",id in s.openTaskIds())
            val state=s.tidyState(true,now)
            assertEquals(0,state.getJSONArray("tasks").length())
            assertEquals("""[{"id":"$id","title":"창호 도면 송부","company":"가나건재"}]""",state.getJSONArray("quiet").toString())
        }
        assertArrayEquals("hiding writes nothing to the store",before,sealed.readBytes())
        switch("""{"tasks":{"autoClose":"count"}}""")
        assertEquals("off: all back at the next read",listOf(id),shown());assertFalse(store { it.tidyState(true,now) }.has("quiet"));assertArrayEquals(before,sealed.readBytes())
    }
    /** v6.7: how long a call takes to look through what the plan hides, measured without hiding or writing anything. */
    @Test fun theLookOfACallIsTimedOverThePlannedItems() {
        fun look(inCall:Boolean=false):JSONObject? { var t=0L;return store { AutoClose.mentionMs(it,now,{ inCall },{ t++ }) } }
        val id=call("가나건재","인사만 나눔",task("create","창호 도면 송부")).single().itemId;assertNull("nothing to look through",look())
        now+=20*day;val before=StatusLights.dbFile(context).readBytes();val m=look()!!
        // A clock that jumps past the limit: the time runs out, and that is told.
        fun slow(step:Long)=store { var t=0L;AutoClose.mentionMs(it,now,{ false },{ t+=step;t }) }!!
        slow(AutoClose.MAX_MS+1).let { assertEquals(0,it.getInt("n"));assertEquals(1,it.getInt("cut"));assertTrue(it.isNull("p50")) }
        assertEquals(1,m.getInt("n"));assertEquals(0,m.getInt("cut"));assertTrue(m.toString(),m.getLong("p50")>0 && m.getLong("max")>=m.getLong("p50"));assertNull(look(inCall=true))
        assertEquals(listOf(id),shown());assertArrayEquals(before,StatusLights.dbFile(context).readBytes())
        fun plan()=store { AutoClose.count(it,now,{ false },{ 0L }) }!!.getJSONObject("plan").getJSONObject("talk1")
        assertEquals(1,plan().getInt("r2"));sql { it.execute("UPDATE workflow_items SET revision=revision+1 WHERE id=?",id) };plan().let { assertEquals("changed by the user",1,it.getInt("user"));assertEquals(1,it.getInt("left")) }
    }
    @Test fun aHiddenItemIsNotSentWithTheNextCallAndAnUpdateBringsItBack() {
        on();val id=quietItem()
        val t=CallTranscript("rec9",1,"9".repeat(64),now,60_000,"010-5555-6666","자막",emptyList(),"m","b".repeat(64),true)
        store { db -> db.insert(t);assertTrue(db.request(db.record(CallRecordStore.recordId(t))!!).openTasks.isEmpty()) }
        call("가나건재","인사",task("update","창호 도면 송부",id,"2026-12-30"))
        assertEquals(listOf(id),shown());assertTrue(store { it.quietItems() }.isEmpty())
        val h=AutoHide.heartbeat(settings.snapshot());assertEquals(1,h.getJSONObject("back").getInt("upd"));assertEquals(0,h.getJSONObject("hidden").getInt("r2"))
        night();assertEquals("the same night does not hide it again",listOf(id),shown())
    }
    @Test fun theSameJobPromisedAgainIsTheHiddenOneWithItsNewDate() {
        on();val id=quietItem();now+=day
        val a=call("가나건재","인사",task("create","창호 도면 송부",due="2026-12-30")).single()
        assertFalse(a.applied);assertEquals("",a.itemId)
        val i=store { it.openItems() }.single();assertEquals(id,i.id);assertEquals("2026-12-30",i.due)
        assertEquals(1,AutoHide.heartbeat(settings.snapshot()).getJSONObject("back").getInt("near"))
    }
    @Test fun anotherCompanysSameJobIsItsOwnAndTheHiddenOneStays() {
        on();val id=quietItem();now+=day
        val a=call("다라설비","인사",task("create","창호 도면 송부")).single()
        assertTrue(a.applied);assertNotEquals(id,a.itemId);assertEquals(listOf(a.itemId),shown());assertEquals(setOf(id),AutoHide.ids(context).keys)
    }
    @Test fun aSummaryThatTalksOfItBringsItBackAndSaidToBeDoneDoesNot() {
        on();val id=quietItem();now+=day
        call("가나건재","창호 도면은 다 보냈다고 함",task("done_suggested","창호 도면 송부",id));assertTrue(shown().isEmpty())
        now+=day;night();assertEquals("by the call's word now",mapOf(id to "r1"),AutoHide.ids(context))
        now+=day;call("가나건재","창호 치수를 다시 재기로 함");assertTrue(hidden().isEmpty())
        // v7.0.3: one word of it does not say it is not done: with the ones that look finished, not in front.
        assertTrue(shown().isEmpty());assertEquals(listOf(id),store { it.foldedItems() }.map { it.id })
        assertEquals(1,AutoHide.heartbeat(settings.snapshot()).getJSONObject("back").getInt("talk1"))
        now+=day;night();assertTrue("and it stays",hidden().isEmpty())
    }
    /** v6.1: a member of staff speaks of the job, no company named: only the title tells it. The next nights leave it shown. */
    @Test fun whatAnotherCallerBroughtBackStaysAfterTheNight() {
        on();val id=quietItem();now+=day
        val t=CallTranscript("rec9",1,"9".repeat(64),now,60_000,"010-9999-1111","자막",emptyList(),"m","b".repeat(64),true)
        val a=JSONObject().put("summary","인사").put("keyPoints",JSONArray()).put("tasks",JSONArray().put(task("create","창호 도면 송부",due="2026-12-30")))
        store { db -> db.insert(t);db.applyAnalysis(CallRecordStore.recordId(t),ClaudeCallAnalysis.parse(a)) }
        assertEquals(listOf(id),shown())
        sql { p -> p.execute("UPDATE workflow_items SET due_text='' WHERE id=?",id) }
        repeat(2) { now+=day;night();assertEquals(listOf(id),shown()) }
        now+=15*day;night();assertTrue("quiet again for as long",shown().isEmpty())
    }
    /** v6.1: a call from before the last one that spoke of the item, analysed late, does not take its date back. */
    @Test fun anOlderCallDoesNotChangeTheDate() {
        on();val id=quietItem()
        sql { p -> p.execute("UPDATE workflow_items SET due_text='2026-12-30' WHERE id=?",id) }
        val late=now;now=start-day
        call("가나건재","인사",task("create","창호 도면 송부",due="2026-11-02"));now=late
        assertEquals("2026-12-30",store { it.openItems() }.single().due)
    }
    @Test fun theTidyDoesNotJoinAShownItemIntoAHiddenOneAndMayMakeAnotherCompanysJob() {
        on();val id=quietItem();now+=day
        val b=call("다라설비","인사",task("create","벽지 고르기")).single().itemId
        fun tidy(vararg ops:JSONObject)=store { it.applyTidy(JSONObject().put("tasks",JSONArray(ops.toList()))) }
        fun create(company:String)=JSONObject().put("op","create").put("title","창호 도면 송부").put("company",company).put("basis","11/5")
        assertEquals(0,tidy(JSONObject().put("op","merge").put("id",b).put("into",id)));assertEquals(listOf(b),shown())
        assertEquals(0,tidy(create("가나건재")));assertEquals(1,tidy(create("다라설비")))
        assertEquals(2,shown().size);assertEquals(setOf(id),AutoHide.ids(context).keys)
    }
    /** v6.1: switched off in a process that had not read the set yet: the cards are worked out again all the same. */
    @Test fun switchingOffTouchesTheCards() {
        on();quietItem();kr.callbrief.IeumApplication.shutdown();ContactCards.clearPending()
        AutoHide.forget();switch("""{"tasks":{"autoClose":"count"}}""")
        assertTrue(ContactCards.pendingKeys().isNotEmpty())
    }
    @Test fun whatTheUserWroteOrTouchedIsNeverHiddenAndATidyItemIs() {
        on()
        val own=store { it.addUserItem("내가 적은 일") }!!
        val touched=call("가나건재","인사",task("create","벽지 고르기")).single().itemId
        sql { p -> p.execute("INSERT INTO workflow_item_history VALUES('h1',?,1,'{}')",touched) }
        store { it.applyTidy(JSONObject().put("tasks",JSONArray().put(JSONObject().put("op","create").put("title","타일 색상 회신").put("company","가나건재").put("basis","11/5")))) }
        val tidy=store { it.openItems() }.single { it.title=="타일 색상 회신" }.id
        now+=20*day;night()
        assertEquals(setOf(own,touched),shown().toSet());assertEquals(setOf(tidy),AutoHide.ids(context).keys)
        // The tidy proposing it again is still a duplicate, and does not bring it back.
        store { it.applyTidy(JSONObject().put("tasks",JSONArray().put(JSONObject().put("op","create").put("title","타일 색상 회신").put("company","가나건재").put("basis","11/6")))) }
        assertEquals(setOf(own,touched),shown().toSet())
    }
    @Test fun aRuleTakenOutLetsItsItemsGoAndABadSetHidesNothing() {
        on();val id=quietItem()
        switch("""{"tasks":{"autoClose":"on","rules":["r1"]}}""");assertEquals(listOf(id),shown())
        settings.update { it.put(AutoHide.KEY,"""{"day":"2026-12-24","ids":{"x') OR 1=1 --":"r1","$id":"r9"}}""") }
        assertTrue(AutoHide.heartbeat(settings.snapshot()).getJSONObject("hidden").getInt("r1")==0)
    }
    // ---- v6.8 (design v6.6-v7.0 6절) ------------------------------------------------------------------------------------
    private fun hide(rule:String)=AutoHide.heartbeat(settings.snapshot()).getJSONObject("hide").getJSONObject(rule)
    /** It goes out switched off: with every rule listed but "count" or "off" (or nothing at all) nothing is worked out, hidden, stored or
     * said: the lists, the tidy's state, the phone's report, the request, the call card and what a result changes are as before. */
    @Test fun switchedOffEverythingIsAsBefore() {
        val id=call("가나건재","인사",task("create","창호 도면 송부",due="2026-11-02")).single().itemId
        val b=call("가나건재","인사",task("create","벽지 고르기")).single().itemId
        now+=80*day;val both=setOf(id,b)
        for(mode in listOf("","count","off")) {
            // v7.0.3: b looks finished: folded by the store itself, whatever the switch says, and open once it is asked for again.
            sql { p -> p.execute("UPDATE workflow_items SET status='needs_confirmation' WHERE id=?",b) }
            val before=StatusLights.dbFile(context).readBytes()
            switch(if(mode.isEmpty()) "{}" else """{"tasks":{"autoClose":"$mode","rules":["r1","r1b","r2","r3","guard60","now"],"quietDays":14,"pastDays":7}}""")
            now+=day;night();assertEquals(mode,setOf(id),shown().toSet());assertEquals(mode,listOf(b),store { it.foldedItems() }.map { it.id })
            val s=settings.snapshot();assertFalse(s.has(AutoHide.KEY));assertFalse(s.has(AutoHide.STATS));assertFalse(AutoHide.demotes(context))
            store { val t=it.tidyState(true,now);assertFalse(t.has("quiet"));assertFalse(t.has("demotePast"));assertEquals(2,t.getJSONArray("tasks").length()) }
            assertEquals("important",kr.callbrief.pipeline.report.ReportFetch.phoneReport(context,CallRecordStore.kstDay(now)).getJSONArray("today").getJSONObject(0).getString("tag"))
            assertArrayEquals(before,StatusLights.dbFile(context).readBytes())
            // A call of the same company that names one of them again: a duplicate as ever, and the card has both.
            val n=++calls;val t=CallTranscript("rec$n",1,"%064x".format(n),now,60_000,"010-5555-6666","자막 $n",emptyList(),"m","b".repeat(64),true);val r=CallRecordStore.recordId(t)
            store { db -> db.insert(t);assertEquals(mode,1,db.request(db.record(r)!!).openTasks.size)
                val a=db.applyAnalysis(r,ClaudeCallAnalysis.parse(JSONObject().put("summary","인사").put("keyPoints",JSONArray()).put("counterpartCompany","가나건재").put("tasks",JSONArray().put(task("create","벽지 고르기"))))).single()
                assertTrue(a.duplicate);assertFalse(a.applied)
                assertEquals("asked for again: open","open",db.openItems().single { it.id==b }.status)
                ContactCards.flushPending(db);assertEquals(mode,both,ContactCards.get(context,"010-5555-6666")!!.openTasks.map { it.id }.toSet()) }
            assertFalse(settings.snapshot().has(AutoHide.STATS))
        }
    }
    /** An item another rule holds now, or that the longer days hold still, is counted there as hidden and may be met once more. */
    @Test fun aHiddenItemThatChangesItsRuleIsCountedThereToo() {
        switch("""{"tasks":{"autoClose":"on","rules":["now","r2"]}}""");val id=call("가나건재","인사",task("create","현장으로 이동").put("nature","now")).single().itemId
        now+=day;night();call("가나건재","인사만 나눔");assertEquals(1,hide("now").getInt("seen"))
        now+=14*day;night();assertEquals(mapOf(id to "r2"),AutoHide.ids(context));assertEquals(1,hide("r2").getInt("hid"));assertEquals(0,hide("r2").getInt("seen"))
        repeat(2) { call("가나건재","인사만 나눔") };assertEquals(1,hide("r2").getInt("seen"));assertEquals(1,hide("now").getInt("seen"));assertEquals(1,hide("now").getInt("hid"))
        // The stop: longer days from nothing, and the item is quiet for longer than those too.
        now+=15*day;settings.update { it.put(AutoHide.STATS,JSONObject().put("on",JSONArray(listOf("now","r2"))).put("by",JSONObject().put("r2",JSONObject().put("sinceMs",now-15*day).put("hid",51).put("seen",40).put("near",7))).toString()) }
        night();hide("r2").let { assertEquals(1,it.getInt("stage"));assertEquals(1,it.getInt("hid"));assertEquals(0,it.getInt("near")) }
        call("가나건재","인사만 나눔");assertEquals(1,hide("r2").getInt("seen"))
        now+=day;night();assertEquals("the same rule: not again",1,hide("r2").getInt("hid"))
    }
    /** The names of v6.8 are taken, one unknown name still leaves the whole list as it was. */
    @Test fun theSixNames() {
        switch("""{"tasks":{"autoClose":"on","rules":["r1","r1b","r2","r3","guard60","now"]}}""")
        AutoHide.rules(settings.snapshot()).let { r -> assertTrue(r.said && r.now);assertEquals(3,r.confirm);assertEquals(60,r.guard);assertEquals(14,r.quiet);assertEquals(7,r.past) }
        switch("""{"tasks":{"rules":["r1","r7"]}}""");assertEquals(14,AutoHide.rules(settings.snapshot()).quiet)
    }
    /** Hidden, met by a call of the same company that says nothing of it (once), a new item of that company, then brought back. */
    @Test fun eachRuleIsCountedOnItsOwn() {
        on();quietItem();hide("r2").let { assertEquals(1,it.getInt("hid"));assertEquals(0,it.getInt("seen"));assertEquals(now,it.getLong("sinceMs")) }
        now+=day;call("다라설비","인사",task("create","벽지 고르기"));assertEquals("another company",0,hide("r2").getInt("seen"))
        assertEquals(0,AutoHide.heartbeat(settings.snapshot()).getInt("dupAfterHide"))
        repeat(2) { now+=day;call("가나건재","인사만 나눔") };assertEquals("met once",1,hide("r2").getInt("seen"))
        call("가나건재","인사",task("create","타일 색상 회신"))
        assertEquals(1,AutoHide.heartbeat(settings.snapshot()).getInt("dupAfterHide"));assertEquals(1,AutoHide.ids(context).size)
        night();assertEquals("kept through the next night",1,hide("r2").getInt("hid"))
        now+=day;call("가나건재","인사",task("create","창호 도면 송부"))
        hide("r2").let { assertEquals(1,it.getInt("near"));assertEquals(1,it.getInt("seen"));assertEquals(1,it.getInt("hid")) }
        assertTrue(AutoHide.ids(context).isEmpty())
    }
    @Test fun aNewItemLongAfterTheHidingIsNoDuplicate() {
        on();quietItem();now+=15*day;call("가나건재","인사",task("create","타일 색상 회신"))
        assertEquals(0,AutoHide.heartbeat(settings.snapshot()).getInt("dupAfterHide"));assertEquals(1,hide("r2").getInt("seen"))
    }
    /** Asked for again, "끝났는지 확인" is over: the rule for those does not hide it again three days on. A call from before does not. */
    @Test fun askedForAgainItIsOpenAgain() {
        on();val id=quietItem()
        fun status()=store { it.openItems()+it.foldedItems() }.singleOrNull()?.status
        sql { p -> p.execute("UPDATE workflow_items SET status='needs_confirmation' WHERE id=?",id) }
        val late=now;now=start-day;call("가나건재","인사",task("create","창호 도면 송부"));now=late;assertEquals("needs_confirmation",status())
        now+=20*day;night();assertTrue(shown().isEmpty())
        now+=day;call("가나건재","인사",task("create","창호 도면 송부"));assertEquals("open",status());assertEquals(listOf(id),shown())
    }
    private fun numbers(rule:String,hid:Int,seen:Int,upd:Int,near:Int=0,since:Long=now-14*day,stage:Int=0)=settings.update { it.put(AutoHide.STATS,
        JSONObject().put("on",JSONArray(listOf("r1","r2"))).put("by",JSONObject().put(rule,JSONObject().put("sinceMs",since).put("hid",hid).put("seen",seen).put("upd",upd).put("near",near).put("stage",stage))).toString()) }
    private fun judged()=AutoHide.judge(settings.snapshot(),now)?.let { n -> settings.snapshot().put(AutoHide.STATS,n.toString()) }?.let(AutoHide::rules)
    /** 14 days, more than 50 hidden, more than 15% of the ones met came back by a change or a like item: longer days, then off. */
    @Test fun theStop() {
        on()
        numbers("r2",51,40,3,3);assertNull("exactly 15%",judged());numbers("r2",50,40,9);assertNull("50 hidden",judged())
        numbers("r2",51,40,9,since=now-14*day+1);assertNull("the first 14 days",judged());numbers("r2",51,0,0);assertNull(judged())
        numbers("r2",51,40,4,3);assertEquals(21,judged()!!.quiet)
        numbers("r2",51,40,7,stage=AutoHide.LONGER);judged()!!.let { assertNull(it.quiet);assertTrue("the other rule goes on",it.said) }
        numbers("r1",51,40,7);judged()!!.let { assertFalse("no days to lengthen",it.said);assertEquals(14,it.quiet) }
        switch("""{"tasks":{"quietDays":21}}""");numbers("r2",51,40,7);assertNull("on 21 days already",judged()!!.quiet)
    }
    /** The night applies it: items quiet for less than the longer days show again, and a rule switched off and on starts anew. */
    @Test fun theNightStopsAndSwitchingOnAgainStartsAnew() {
        on();val id=call("가나건재","인사",task("create","창호 도면 송부")).single().itemId;now+=15*day;night();assertEquals(setOf(id),AutoHide.ids(context).keys)
        now+=day;numbers("r2",51,40,7);night();assertEquals("16 days, 21 now",listOf(id),shown());assertEquals(1,hide("r2").getInt("stage"));assertEquals(0,hide("r2").getInt("hid"));assertEquals("their own first days",now,hide("r2").getLong("sinceMs"))
        numbers("r2",51,40,7,stage=AutoHide.LONGER);now+=day;night();assertEquals(2,hide("r2").getInt("stage"));assertEquals("the numbers that stopped it stay",51,hide("r2").getInt("hid"))
        now+=30*day;night();assertEquals(listOf(id),shown())
        switch("""{"tasks":{"rules":["r1"]}}""");assertEquals(2,hide("r2").getInt("stage"));on();assertFalse(AutoHide.heartbeat(settings.snapshot()).getJSONObject("hide").has("r2"))
        night();now+=day;night();assertEquals(mapOf(id to "r2"),AutoHide.ids(context))
    }
    /** v7.1.1: a look that took too long leaves the set and is tried again before the next state, [AutoHide.TRIES] times a day. The
     * longer days wait for a look that ends, a stop does not. */
    @Test fun aLookThatFailedIsTriedAgainTheSameNight() {
        fun err()=AutoHide.heartbeat(settings.snapshot()).opt("hideErr")
        on();val id=call("가나건재","인사",task("create","창호 도면 송부")).single().itemId;now+=15*day
        slowNight();assertEquals("FAILED",err());assertTrue(hidden().isEmpty())
        night();assertEquals(org.json.JSONObject.NULL,err());assertEquals(mapOf(id to "r2"),hidden())
        now+=day;numbers("r2",51,40,7);night(inCall=true);assertEquals("a call: nothing kept",0,hide("r2").getInt("stage"));assertEquals(51,hide("r2").getInt("hid"));slowNight()
        assertEquals(mapOf(id to "r2"),hidden());assertEquals(0,hide("r2").getInt("stage"));assertEquals(51,hide("r2").getInt("hid"))
        repeat(AutoHide.TRIES-1) { slowNight() };night();assertEquals("no more today","FAILED",err());assertEquals(mapOf(id to "r2"),hidden())
        now+=day;night();assertEquals(1,hide("r2").getInt("stage"));assertTrue(hidden().isEmpty())
        now+=5*day;night();assertEquals(mapOf(id to "r2"),hidden())
        now+=day;numbers("r2",51,40,7,stage=AutoHide.LONGER);slowNight();assertEquals(AutoHide.STOPPED,hide("r2").getInt("stage"));assertTrue(hidden().isEmpty())
    }
    /** v7.1.1: what a call or the switch brought back while the night's look ran stays shown, and the numbers it left stay. */
    @Test fun whatCameBackDuringTheLookIsNotHiddenByIt() {
        on();val id=quietItem();assertEquals(setOf(id),hidden().keys)
        now+=day;nightWhile { AutoHide.heard(context,AutoHide.Said(mapOf(id to AutoClose.NEAR),setOf(id),emptyList()),now) }
        assertTrue(hidden().isEmpty());assertEquals(listOf(id),shown());hide("r2").let { assertEquals(1,it.getInt("near"));assertEquals(1,it.getInt("hid")) }
        now+=day;night();assertEquals(setOf(id),hidden().keys)
        now+=day;nightWhile { switch("""{"tasks":{"autoClose":"count"}}""") };assertTrue(hidden().isEmpty());assertEquals(listOf(id),shown())
    }
    /** v7.1.1: what a call of today asked for "now" is not hidden before the day is over. */
    @Test fun aNowJobStaysOnItsOwnDay() {
        only("now");now=java.time.LocalDate.parse("2026-11-05").atTime(20,0).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
        val id=call("가나건재","인사",task("create","현장으로 이동").put("nature","now")).single().itemId
        now+=2*3_600_000L;night();assertTrue("22:00 of the same day",hidden().isEmpty());assertEquals(listOf(id),shown())
        now+=3*3_600_000L;night();assertEquals("01:00 of the next",mapOf(id to "now"),hidden())
    }
    /** Only with guard60: from the 8th day past its date an item is no longer "important". */
    @Test fun longPastItsDateIsNotImportant() {
        val today=java.time.LocalDate.parse("2026-12-23")
        fun tag(due:String,demote:Boolean)=kr.callbrief.pipeline.report.ReportFetch.tag(OpenItem("i","견적 회신",due,"open",1,"",null,null,now),today,demote)
        assertEquals("important",tag("2026-12-16",true));assertEquals("request",tag("2026-12-15",true));assertEquals("important",tag("2026-12-15",false));assertEquals("important",tag("2026-12-23",true))
        switch("""{"tasks":{"autoClose":"on","rules":["guard60"]}}""");assertTrue(AutoHide.demotes(context));assertTrue(store { it.tidyState(true,now) }.getBoolean("demotePast"))
    }
    /** v7.1: the tidy writes the draft for the client's meeting only for a phone that sends and shows it. */
    @Test fun theStateAsksForTheClientsDraftUnlessItIsOff() {
        assertTrue(store { it.tidyState(true,now) }.getBoolean("clientDraft"))
        settings.update { it.put(kr.callbrief.pipeline.report.ClientDraft.SWITCH,"guide") };assertTrue(store { it.tidyState(true,now) }.getBoolean("clientDraft"))
        settings.update { it.put(kr.callbrief.pipeline.report.ClientDraft.SWITCH,"off") };assertFalse(store { it.tidyState(true,now) }.has("clientDraft"))
    }
    private fun only(rule:String)=switch("""{"tasks":{"autoClose":"on","rules":["$rule"]}}""")
    private fun hidden()=AutoHide.ids(context)
    /** "끝났는지 확인", three days from the last word on it, and never while its date is ahead. */
    @Test fun lookedDoneAndThreeDaysUnheardOf() {
        only("r1b");val id=call("가나건재","인사",task("create","창호 도면 송부")).single().itemId
        now+=4*day;night();assertTrue("still open",hidden().isEmpty())
        sql { it.execute("UPDATE workflow_items SET status='needs_confirmation',due_text='2026-12-30' WHERE id=?",id) }
        now+=day;night();assertTrue("its date is ahead",hidden().isEmpty())
        sql { it.execute("UPDATE workflow_items SET due_text='' WHERE id=?",id) };now+=day;night();assertEquals(mapOf(id to "r1b"),hidden())
        now+=day;call("가나건재","창호 치수를 다시 재기로 함");now+=2*day;night();assertTrue("spoken of two days ago",hidden().isEmpty())
        now+=day;night();assertEquals(mapOf(id to "r1b"),hidden())
    }
    /** An item with a guarded word: no other rule takes it, this one after 60 days. */
    @Test fun aGuardedItemGoesAfterSixtyDays() {
        val id=call("가나건재","인사",task("create","견적서 회신")).single().itemId
        on();now+=59*day;night();assertTrue(hidden().isEmpty())
        only("guard60");now+=day/2;night();assertTrue("59 days",hidden().isEmpty())
        now+=day;night();assertEquals(mapOf(id to "guard60"),hidden())
    }
    /** A job marked "now" goes the next night; brought back by another caller through its title alone, it is not hidden again. */
    @Test fun aNowJobGoesTheNextNightAndOnceSpokenOfStays() {
        only("now");val id=call("가나건재","인사",task("create","현장으로 이동").put("nature","now"),task("create","벽지 고르기")).first().itemId
        now+=day;night();assertEquals(mapOf(id to "now"),hidden())
        now+=day;val t=CallTranscript("rec9",1,"9".repeat(64),now,60_000,"010-9999-1111","자막",emptyList(),"m","b".repeat(64),true)
        val a=JSONObject().put("summary","인사").put("keyPoints",JSONArray()).put("tasks",JSONArray().put(task("create","현장으로 이동")))
        store { db -> db.insert(t);db.applyAnalysis(CallRecordStore.recordId(t),ClaudeCallAnalysis.parse(a)) }
        assertTrue(hidden().isEmpty());repeat(3) { now+=day;night();assertTrue(hidden().isEmpty()) }
    }
    @Test fun theHeartbeatHasNoWords() {
        on();quietItem()
        val h=PhoneStatus.build(PhoneStatus.Input(now,"6.0",1L,0,null,0L,0L,"READY","","",1,v37=PhoneStatus.V37(autoHide=AutoHide.heartbeat(settings.snapshot())))).getJSONObject("autoClose")
        assertEquals(1,h.getJSONObject("hidden").getInt("r2"));assertEquals("on",h.getString("mode"));assertEquals(now,h.getLong("at"))
        assertFalse(h.toString(),Regex("[가-힣]|wf_item").containsMatchIn(h.toString()))
    }
}
