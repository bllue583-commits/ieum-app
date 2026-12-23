package kr.callbrief.pipeline

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/** v5.9 (design v5.9 7절): the replay of the closing rules, pure. Made-up companies and jobs only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class AutoCloseTest {
    private val day=AutoClose.DAY
    private val start=LocalDate.parse("2026-10-01").atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli()+10*3_600_000L
    /** Day [d] of the made-up time, 10 o'clock. */
    private fun at(d:Int)=start+d*day
    private val now=at(80)
    private val a="c:a"
    private fun op(op:String,id:String,title:String="철근 반입",due:String="",applied:Boolean=true)=AutoClose.Op(op,id,title,due,applied)
    private fun ev(ms:Long,vararg ops:AutoClose.Op,key:String=a,text:String="인사",known:Long=ms+60_000,cut:Boolean=false)=AutoClose.Event(ms,known,setOf(key),ops.toList(),NameKey.bare(text),cut)
    private fun item(id:String="i",title:String="철근 반입",status:String="open",done:Long?=null,due:String="",quote:String="")=AutoClose.Item(id,title,quote,due,status,done,"a")
    private fun run(events:List<AutoClose.Event>,vararg items:AutoClose.Item,at:Long=now)=AutoClose.replay(events,items.toList(),emptyList(),at)
    private fun JSONObject.r(rule:String):JSONObject=rule.split('.').fold(this) { o,k -> o.getJSONObject(k) }
    private fun JSONObject.are(vararg want:Pair<String,Int>) { val w=want.toMap()
        for(k in listOf("seen","upd","near","done","talk2","talk1","quiet","young","guarded","noKey","tidyMade")) assertEquals("$k in $this",w[k] ?: if(k=="talk1") w["talk2"] ?: 0 else 0,getInt(k)) }

    @Test fun aCallThatSaysDoneClosesAndAnyLaterMentionCountsOnce() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"),text="철근 반입 끝났다")
        run(listOf(made,done,ev(at(8))),item()).r("r1").are("seen" to 1)
        run(listOf(made,done,ev(at(8),op("update","i",applied=false),op("create","",applied=false),text="철근 반입")),item()).r("r1").are("seen" to 1,"upd" to 1)
        run(listOf(made,done,ev(at(8),op("create","j","철근 반입"))),item()).r("r1").are("seen" to 1,"near" to 1)
        run(listOf(made,done,ev(at(8),op("create","","철근 반입",applied=false))),item()).r("r1").are("seen" to 1,"near" to 1)
        run(listOf(made,done,ev(at(8),text="철근이 아직 안 왔다고 함")),item()).r("r1").are("seen" to 1,"talk1" to 1)
        run(listOf(made,done,ev(at(8),text="철근 반입이 아직 안 됐다고 함")),item()).r("r1").are("seen" to 1,"talk2" to 1)
        // Said done a second time: not a coming back by itself, and only the first closing counts.
        run(listOf(made,done,ev(at(8),op("done_suggested","i"),text="철근 반입 끝")),item()).r("r1").are("seen" to 1)
        // Only suggested (the item was the user's own): the rule had nothing to close.
        run(listOf(made,ev(at(5),op("done_suggested","i",applied=false)),ev(at(8))),item()).r("r1").are()
    }
    /** After R2 or R3 a "done" shows the item was still alive; after R1 it is no news. */
    @Test fun saidDoneAfterAQuietClosingIsAComingBack() {
        val made=ev(at(0),op("create","i"));val done=ev(at(20),op("done_suggested","i"),text="철근 반입 끝")
        val r=run(listOf(made,done),item());r.r("r2.d14").are("seen" to 1,"done" to 1)
        run(listOf(made,done,ev(at(21),op("update","i"))),item()).r("r2.d14").are("seen" to 1,"upd" to 1)
        run(listOf(made,done,ev(at(21),text="철근 반입")),item()).r("r2.d14").are("seen" to 1,"done" to 1)
        run(listOf(ev(at(0),op("create","i",due="2026-10-05")),done),item()).r("r3.d3").are("seen" to 1,"done" to 1)
    }
    /** v6.5: an item marked "now" is looked at from the next day (KST) on, for 14 days. */
    @Test fun aJobMarkedNowIsCountedFromTheNextDay() {
        val now=AutoClose.Op("create","i","철근 반입","",true,now=true);val made=ev(at(0),now)
        val midnight=CallRecordStore.kstDay(at(0)).plusDays(1).atStartOfDay(CallRecordStore.KST).toInstant().toEpochMilli()
        run(listOf(made),item()).r("skipNow").apply { are("quiet" to 1);assertEquals(1,getInt("made"));assertEquals(0,getInt("left")) }
        run(listOf(made,ev(midnight-1,op("update","i"),known=midnight+day)),item()).r("skipNow").are("quiet" to 1)
        run(listOf(made,ev(midnight)),item()).r("skipNow").are("seen" to 1)
        run(listOf(made,ev(midnight,op("update","i"))),item()).r("skipNow").are("seen" to 1,"upd" to 1)
        run(listOf(made,ev(at(20),op("update","i"))),item()).r("skipNow").are("quiet" to 1)
        run(listOf(made),item(status="done",done=at(1))).r("skipNow").are()
        run(listOf(made),item(),at=at(10)).r("skipNow").are("young" to 1);run(listOf(made),item(),at=midnight-1).r("skipNow").are()
        run(listOf(ev(at(0),op("create","i")),ev(at(3),op("update","i"))),item()).r("skipNow").apply { are();assertEquals(0,getInt("made")) }
        // Left out ("on"): no item to follow, only the number.
        run(listOf(ev(at(0),AutoClose.Op("create","","철근 반입","",false,now=true)))).r("skipNow").apply { are();assertEquals(1,getInt("left")) }
    }
    /** v:4 (review 12/23): what a now job comes to is told apart from the job coming up again. */
    @Test fun howAJobMarkedNowComesBack() {
        val made=ev(at(0),AutoClose.Op("create","i","철근 반입","",true,now=true));val said=ev(at(2),op("done_suggested","i"),text="다 됨");val talk=ev(at(3),text="철근 반입 이야기")
        run(listOf(made,said),item()).r("skipNow").are("seen" to 1,"done" to 1);run(listOf(made,said,talk),item()).r("skipNow").are("seen" to 1,"talk2" to 1)
        run(listOf(made),item(status="merged",done=at(3))).r("skipNow").are();run(listOf(made,talk),item(status="merged",done=at(4))).r("skipNow").are("seen" to 1,"talk2" to 1)
        // Analysed three days late: from the day after that on.
        val late=ev(at(0),AutoClose.Op("create","i","철근 반입","",true,now=true),known=at(3))
        run(listOf(late,ev(at(1),op("update","i"),known=at(3)+1)),item()).r("skipNow").are("quiet" to 1);run(listOf(late,ev(at(5),op("update","i"))),item()).r("skipNow").are("seen" to 1,"upd" to 1)
        run(listOf(late),item(),at=at(16)).r("skipNow").are("young" to 1)
    }
    /** A later call that brings an amount shows that the item was alive; the words it had at the closing decide whether a rule could close it. */
    @Test fun anAmountALaterCallBringsDoesNotTakeTheComingBackOut() {
        val list=listOf(ev(at(0),op("create","i")),ev(at(5),op("done_suggested","i")),ev(at(8),op("update","i","철근 30톤 반입")))
        val r=run(list,item(title="철근 30톤 반입",quote="30톤 들어와요"));r.r("r1").are("seen" to 1,"upd" to 1);assertEquals("held from now on",0,r.getJSONObject("now").getInt("r2d21"))
        run(listOf(ev(at(0),op("create","i","철근 30톤 반입")),ev(at(5),op("done_suggested","i")),ev(at(8),op("update","i"))),item()).r("r1").are("guarded" to 1)
        val now=ev(at(0),AutoClose.Op("create","i","철근 반입","",true,now=true));run(listOf(now,ev(at(3),op("update","i","철근 30톤 반입"))),item(title="철근 30톤 반입")).r("skipNow").are("seen" to 1,"upd" to 1)
    }
    @Test fun anItemChangedAgainAndThenFinishedCameBack() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"));val again=ev(at(8),op("update","i"))
        run(listOf(made,done,again),item(status="done",done=at(9))).r("r1").are("seen" to 1,"upd" to 1);run(listOf(made,done,again),item(status="done",done=at(7))).r("r1").are()
        run(listOf(made,done,ev(at(8),text="철근 반입")),item(status="done",done=at(9))).r("r1").are()
    }
    /** Joined with another item after the closing: the same job came up again, also when no call of its own tells it. */
    @Test fun anItemMergedAfterTheClosingCameBackAsAnotherOne() {
        val list=listOf(ev(at(0),op("create","i")),ev(at(5),op("done_suggested","i")));val c=AutoClose.night(at(5))
        run(list,item(status="merged",done=c+day)).r("r1").are("seen" to 1,"near" to 1);run(list,item(status="merged",done=c)).r("r1").are()
        run(list,item(status="merged",done=c+AutoClose.WINDOW+1)).r("r1").are("quiet" to 1)
        run(list+ev(at(8),op("update","i")),item(status="merged",done=c+day)).r("r1").are("seen" to 1,"upd" to 1)
    }
    @Test fun theTitleTheTidyGaveCountsToo() {
        val list=listOf(ev(at(0),op("create","i","그거 보내기")),ev(at(5),op("done_suggested","i","그거 보내기")),ev(at(8),text="창호 도면 다시 달라고 함"))
        run(list,item(title="그거 보내기")).r("r1").are("seen" to 1);run(list,item(title="창호 도면 보내기")).r("r1").are("seen" to 1,"talk2" to 1)
    }
    @Test fun whatTheTidyMadeIsCountedApart() {
        val t=AutoClose.Item("t","철근 회신 받았는지","","","open",null,"a",at(10))
        val r=run(listOf(ev(at(0),op("create","i")),ev(at(3))),item(),t)
        r.r("r2.d14").are("quiet" to 1,"tidyMade" to 1);assertEquals(1,r.getInt("items"));assertEquals(2,r.getJSONObject("now").getInt("r2d21"))
    }
    /** v:3: a call of someone else that names the item's company in a task is heard; what the making call said of other
     * companies is not the item's. */
    @Test fun aCallThatNamesTheCompanyInATaskIsHeard() {
        fun staff(d:Int,text:String,vararg about:String)=AutoClose.Event(at(d),at(d)+60_000,setOf("k:s"),emptyList(),NameKey.bare(text),false,about.toSet())
        val made=AutoClose.Event(at(0),at(0)+60_000,setOf("k:1"),listOf(op("create","i")),"",false,setOf(a,"c:b"));val done=ev(at(5),op("done_suggested","i"))
        run(listOf(made,done,staff(8,"철근 반입",a)),item()).r("r1").are("seen" to 1,"talk2" to 1)
        run(listOf(made,done,staff(8,"철근 반입","c:b")),item()).r("r1").are("quiet" to 1);run(listOf(made,done,staff(8,"철근 반입")),item()).r("r1").are("quiet" to 1)
        val e=AutoClose.event(1,2,setOf("k:s"),"""{"analysis":{"summary":"인사","tasks":[{"op":"create","company":"가나건재"},{"op":"create","company":null},{"op":"create","company":"모름"}]}}""") { if(it=="가나건재") a else null }!!
        assertEquals(setOf(a),e.about);assertEquals(setOf("k:s"),e.keys)
    }
    /** What holds now goes by the store's last call too; a "done" is not a mention there either. */
    @Test fun theStoresLastCallKeepsAnItemThatNoAnalysisSpeaksOf() {
        fun quiet(events:List<AutoClose.Event>,heard:Long?,said:Boolean=true,days:Int?=14,at:Long=at(20))=
            AutoClose.quiet(events,listOf(AutoClose.Item("i","철근 반입","","","open",null,"a",null,heard)),emptyList(),at,AutoClose.Rules(said,days,null))["i"]
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"))
        assertEquals("r2",quiet(listOf(made),at(0)));assertNull(quiet(listOf(made),at(19)));assertEquals("r2",quiet(listOf(made),at(19),at=at(40)))
        assertEquals("r1",quiet(listOf(made,done),at(5)));assertNull(quiet(listOf(made,done),at(19)))
        assertEquals("the done is no mention for the quiet either","r2",quiet(listOf(made,done),at(5),said=false,at=at(15)))
    }
    @Test fun anItemOfNoOneIsHeld() {
        val made=AutoClose.Event(at(0),at(0)+60_000,emptySet(),listOf(op("create","i")),"",false);val i=AutoClose.Item("i","철근 반입","","","open",null,null)
        run(listOf(made),i).apply { r("r2.d14").are("noKey" to 1);assertEquals(0,getJSONObject("now").getInt("r2d21")) }
        assertTrue(AutoClose.quiet(listOf(made),listOf(i),emptyList(),now,AutoClose.Rules(true,14,3)).isEmpty())
    }
    @Test fun aTradeThatIsAlsoANameStaysInTheTitleAndWordsThatBeginAlikeAreOne() {
        val cuts=AutoClose.cuts(listOf("타일 반장","김민수"));assertFalse("타일" in cuts);assertTrue("김민수" in cuts && "감리" in cuts)
        assertEquals(listOf("타일","색상"),AutoClose.words("타일 색상 확인",cuts));assertEquals(listOf("견적"),AutoClose.words("견적서 견적 확인",cuts))
        fun kind(title:String,text:String)=AutoClose.Judge(cuts).kind(ev(1,text=text),"i",setOf(a),listOf(title))
        assertEquals(AutoClose.TALK2,kind("견적서 보내기","견적을 달라고 함"));assertEquals(AutoClose.TALK1,kind("타일 색상 확인","타일 도착"));assertEquals(AutoClose.TALK2,kind("타일 색상 확인","타일은 색상이 다름"));assertEquals(AutoClose.NONE,kind("타일 색상 확인","인사"))
    }
    /** A failed day keeps the last good numbers and says so; a count made the old way is not kept. */
    @Test fun aFailedDayKeepsTheLastGoodCount() {
        val good=JSONObject().put("v",AutoClose.VERSION).put("day","2026-12-24").put("ms",12).put("items",3);val bad=JSONObject().put("v",AutoClose.VERSION).put("day","2026-12-25").put("ms",5001).put("err","SLOW")
        assertTrue(AutoClose.due(null,"2026-12-24"));assertTrue(AutoClose.due("""{"v":1,"day":"2026-12-24"}""","2026-12-24"));assertFalse(AutoClose.due(good.toString(),"2026-12-24"));assertTrue(AutoClose.due(good.toString(),"2026-12-25"))
        val k=AutoClose.kept(good.toString(),bad);val h=AutoClose.heartbeat(k.toString())!!
        assertEquals("2026-12-24",h.getString("day"));assertEquals(3,h.getInt("items"));assertEquals(12,h.getInt("ms"));assertEquals("SLOW",h.getString("err"))
        assertFalse(AutoClose.due(k.toString(),"2026-12-25"));assertTrue(AutoClose.due(k.toString(),"2026-12-26"))
        val next=AutoClose.kept(k.toString(),JSONObject(good.toString()).put("day","2026-12-26"));assertFalse(next.has("err"));assertFalse(next.has("tried"))
        val first=AutoClose.kept("""{"v":1,"day":"2026-12-24","items":9}""",bad);assertFalse(first.has("items"));assertTrue(AutoClose.heartbeat(first.toString())!!.isNull("day"))
    }
    @Test fun withoutAChanceToHearItIsQuietNotSeen() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"))
        run(listOf(made,done),item()).r("r1").are("quiet" to 1)
        // Another company's call about the same thing is neither a chance nor a mention.
        run(listOf(made,done,ev(at(8),op("create","j","철근 반입"),key="c:b",text="철근 반입")),item()).r("r1").are("quiet" to 1)
    }
    /** A rule closes at the next 05:00, when the night's look would hide the item; the window runs from there. */
    @Test fun theWindowIsFourteenDaysFromTheNextFiveInTheMorningToTheMillisecond() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"),known=at(5))
        val c=at(5)+19*3_600_000L;assertEquals(c,AutoClose.night(at(5)));assertEquals(c,AutoClose.night(c));assertEquals(c+day,AutoClose.night(c+1))
        val end=c+AutoClose.WINDOW
        run(listOf(made,done,ev(end,text="철근")),item()).r("r1").are("seen" to 1,"talk1" to 1)
        run(listOf(made,done,ev(end+1,text="철근")),item()).r("r1").are("quiet" to 1)
        run(listOf(made,done),item(),at=c-1).r("r1").are();run(listOf(made,done),item(),at=c).r("r1").are("young" to 1)
        run(listOf(made,done),item(),at=end-1).r("r1").are("young" to 1);run(listOf(made,done),item(),at=end).r("r1").are("quiet" to 1)
        // Heard again before that night: never hidden, so never closed.
        run(listOf(made,done,ev(at(5)+3_600_000,text="철근")),item()).r("r1").are()
        // Calls from long ago that all came in during one night close nothing on the way.
        val old=(0..3).map { ev(at(20*it),if(it==0) op("create","i") else op("","",""),text="철근",known=at(62)+it*60_000L) }
        run(old,item(),at=at(75)).r("r2.d14").are("young" to 1);run(old,item()).r("r2.d21").are()
    }
    @Test fun aLateAnalysisIsNotUsedToCloseButCountsAsComingBack() {
        val made=ev(at(0),op("create","i"))
        // Said on day 10, known on day 20: R2 closed on day 14 without knowing it.
        run(listOf(made,ev(at(10),text="철근",known=at(20))),item()).r("r2.d14").are("seen" to 1,"talk1" to 1)
        // Known in time, the same call moves the closing on instead (day 24), and nothing comes after it.
        run(listOf(made,ev(at(10),text="철근")),item()).r("r2.d14").are("quiet" to 1)
        // A call from before "it is done" that is analysed after it is no news.
        run(listOf(made,ev(at(5),op("done_suggested","i")),ev(at(4),text="철근",known=at(6))),item()).r("r1").are("quiet" to 1)
    }
    @Test fun theDueDateIsFollowedThroughAppliedChangesOnly() {
        val made=ev(at(0),op("create","i",due="2026-10-05"))
        // Closed 3 days after the end of 10/5, that is at the start of 10/9 (day 8 less ten hours).
        run(listOf(made,ev(at(7)),ev(at(9),text="철근")),item()).r("r3.d3").are("seen" to 1,"talk1" to 1)
        // An applied change moves it; an empty date keeps it; a change that was not applied moves nothing.
        val moved=run(listOf(made,ev(at(2),op("update","i",due="2026-10-20")),ev(at(3),op("update","i",due="")),ev(at(9))),item())
        moved.r("r3.d3").are("quiet" to 1);assertEquals(0,moved.r("r2.d14").getInt("quiet"))
        run(listOf(made,ev(at(2),op("update","i",due="2026-10-20",applied=false)),ev(at(9))),item()).r("r3.d3").are("seen" to 1)
        // A mention after the due date starts the days again.
        run(listOf(made,ev(at(6),text="철근"),ev(at(8),text="철근")),item()).r("r3.d3").are("quiet" to 1)
    }
    @Test fun aCutAnalysisHasNoDueDateToGoBy() {
        // The date of an analysis older than 90 days is gone: "" there is not "no due date".
        val made=ev(at(-20),op("create","i"),cut=true)
        val r=run(listOf(made),item());for(k in listOf("r2.d14","r2.d21","r3.d3","r3.d7","r3.d14")) r.r(k).are()
        assertEquals(1,r.getInt("items"))
        run(listOf(made,ev(at(2),op("update","i",due="2026-10-05"))),item()).r("r3.d3").are("quiet" to 1)
        // Closings older than 90 days are not counted.
        run(listOf(ev(at(-60),op("create","i")),ev(at(-30),op("done_suggested","i"))),item()).r("r1").are()
    }
    @Test fun itemsTheUserOrTheNightClosedAreLeftOut() {
        val list=listOf(ev(at(0),op("create","i")),ev(at(5),op("done_suggested","i"),known=at(5)),ev(at(8)))
        run(list,item(status="merged",done=at(5))).r("r1").are();run(list,item(status="merged",done=null)).r("r1").are();run(list,item(status="wrong",done=at(30))).r("r1").are()
        run(list,item(status="done",done=at(5)+AutoClose.WINDOW-1)).r("r1").are();run(list,item(status="done",done=null)).r("r1").are()
        val end=AutoClose.night(at(5))+AutoClose.WINDOW
        run(list,item(status="done",done=end-1)).r("r1").are();run(list,item(status="done",done=end)).r("r1").are("seen" to 1)
        run(list).r("r1").are();run(list.drop(1),item()).r("r1").are() // no row, or not made by a call
        val now=run(list,item(status="merged"),item("x",status="done"),item("y",status="wrong"),item("z",status="needs_confirmation",due="2026-10-01"),item("w")).getJSONObject("now")
        assertEquals(listOf(2,1,1,1),listOf("open","confirm","noDue","past").map { now.getInt(it) })
    }
    /** v6.7 (design v6.6~v7.0 6-2): every open item once, by the first rule that holds or by why none does. */
    @Test fun thePlanCountsEveryOpenItemOnce() {
        fun two(e:List<AutoClose.Event>,vararg i:AutoClose.Item)=run(e,*i).r("plan").let { p -> listOf("talk1","talk2").map { k -> p.r(k).let { o -> o.keys().asSequence().filter { it!="left" && o.getInt(it)>0 }.associateWith { o.getInt(it) }.also { m -> assertEquals(i.count { it.status!="done" },m.values.sum())
            assertEquals(m.filterKeys { it !in AutoClose.RULE_NAMES }.values.sum(),o.getInt("left")) } } } }
        fun one(e:List<AutoClose.Event>,i:AutoClose.Item=item())=two(e,i).let { (x,y) -> assertEquals(x,y);x.keys.single() }
        fun made(d:Int,due:String="",title:String="철근 반입",now:Boolean=false)=ev(at(d),AutoClose.Op("create","i",title,due,true,now))
        val d=80 // today
        assertEquals("r2",one(listOf(made(d-15))));assertEquals("young",one(listOf(made(d-13))))
        assertEquals("r1",one(listOf(made(d-2),ev(at(d-1),op("done_suggested","i")))))
        val confirm=item(status="needs_confirmation");assertEquals("r1b",one(listOf(made(d-4)),confirm));assertEquals("young",one(listOf(made(d-2)),confirm))
        fun due(back:Long)=CallRecordStore.kstDay(now).minusDays(back).toString()
        for((back,want) in listOf(1L to "r1b",0L to "young",-3L to "young")) assertEquals(want,one(listOf(made(d-10,due(back))),item(status="needs_confirmation",due=due(back))))
        assertEquals("r3",one(listOf(made(d-20,due(9))),item(due=due(9))));assertEquals("young",one(listOf(made(d-20,due(6))),item(due=due(6))))
        assertEquals("guarded",one(listOf(made(d-59,title="철근 30톤 반입")),item(title="철근 30톤 반입")));assertEquals("guard60",one(listOf(made(d-61,title="철근 30톤 반입")),item(title="철근 30톤 반입")))
        assertEquals("a date less than sixty days ago","guarded",one(listOf(made(d-70,due(50),"철근 30톤 반입")),item(title="철근 30톤 반입",due=due(50))))
        assertEquals("now",one(listOf(made(d-1,now=true))));assertEquals("said again","young",one(listOf(made(d-2,now=true),ev(at(d-1),op("update","i")))))
        assertEquals("lost",one(emptyList()));assertEquals("user",one(listOf(made(d-30)),AutoClose.Item("i","철근 반입","","","open",null,"a",ours=false)))
        assertEquals("noKey",one(listOf(AutoClose.Event(at(1),at(1)+1,emptySet(),listOf(op("create","i")),"",false)),AutoClose.Item("i","철근 반입","","","open",null,null)))
        // One word said again: kept by the clock in use, gone by the slower one; two words keep it by both.
        assertEquals(listOf(mapOf("wound" to 1),mapOf("r2" to 1)),two(listOf(made(d-30),ev(at(d-5),text="철근이 온다")),item()))
        assertEquals("young",one(listOf(made(d-30),ev(at(d-5),text="철근 반입이 늦는다"))))
        two(listOf(made(d-30)),item(),item("x",status="done"),item("y"))
    }
    @Test fun whatTheSlowerClockClosesIsCountedApart() {
        val made=ev(at(0),op("create","i"));val word=ev(at(10),text="철근이 온다")
        run(listOf(made,ev(at(20),op("update","i"))),item()).r("clock").apply { r("both").are("seen" to 1,"upd" to 1);r("two").are() }
        run(listOf(made,word,ev(at(20),op("update","i"))),item()).r("clock").apply { r("both").are();r("two").are("seen" to 1,"upd" to 1) }
    }
    /** v6.8: whatever a call said of it, an item whose date is today or ahead stays. */
    @Test fun nothingIsHiddenBeforeItsDateIsOver() {
        val zone=ZoneId.of("Asia/Seoul");val today=java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val made=ev(now-90*day,AutoClose.Op("create","i","철근 반입","",true,true));val done=ev(now-80*day,op("done_suggested","i"))
        fun rule(e:List<AutoClose.Event>,due:LocalDate,title:String="철근 반입",status:String="needs_confirmation")=AutoClose.quiet(e,listOf(item(title=title,due=due.toString(),status=status)),emptyList(),now,AutoClose.PLANNED)["i"]
        for(d in 0L..1L) { val due=today.plusDays(d)
            assertNull("done $d",rule(listOf(made,done),due));assertNull("now $d",rule(listOf(made),due,status="open"));assertNull("guarded $d",rule(listOf(made,done),due,"철근 30톤 반입")) }
        assertEquals("r1",rule(listOf(made,done),today.minusDays(1)));assertEquals("now",rule(listOf(made),today.minusDays(1),status="open"))
    }
    /** What v6.8 turns on: none of the new rules holds unless it is asked for. */
    @Test fun theNewRulesHoldOnlyWhenAskedFor() {
        val e=listOf(ev(at(0),AutoClose.Op("create","i","철근 30톤 반입","",true,true)));val i=listOf(item(title="철근 30톤 반입",status="needs_confirmation"))
        assertTrue(AutoClose.quiet(e,i,emptyList(),now,AutoClose.Rules(true,14,3)).isEmpty());assertEquals(mapOf("i" to "guard60"),AutoClose.quiet(e,i,emptyList(),now,AutoClose.PLANNED))
    }
    @Test fun moneyAmountsAndSafetyAreHeldBackFromTheQuietRules() {
        for(t in listOf("철근 30톤 반입","기성 청구","안전 점검표 보내기","도급 계약서 받기","3,500만원 송금","삼백만 원 보내기","돈 보내기","레미콘 24루베","펌프카 2대")) assertTrue(t,AutoClose.guarded(t))
        for(t in listOf("3층 타설 일정 확인","11/5 철근 반입","도면 보내기","2공구 회의","5월 3일 오전 9시 미팅","3개월 뒤 연락","돈까스집 예약")) assertFalse(t,AutoClose.guarded(t))
        val list=listOf(ev(at(0),op("create","i")),ev(at(30),op("done_suggested","i")),ev(at(33)))
        val r=run(list,item(quote="삼십 톤, 30톤 들어와요"))
        r.r("r2.d14").are("guarded" to 1);r.r("r1").are("guarded" to 1)
        assertEquals("never hidden, so not in now either",0,r.getJSONObject("now").getInt("r1"))
    }
    @Test fun nowSaysWhatEachRuleWouldCloseToday() {
        val r=run(listOf(ev(at(0),op("create","i")),ev(at(1),op("create","j","도면 송부","2026-10-20")),ev(at(70),op("create","k","벽지 고르기")),ev(at(71),op("done_suggested","k"),text="다 됨")),
            item(),item("j","도면 송부",due="2026-10-20"),item("k","벽지 고르기",status="needs_confirmation"))
        val n=r.getJSONObject("now")
        assertEquals("$n",listOf(3,1,2,1,1,1,1),listOf("open","confirm","noDue","past","r1","r2d21","r3d7").map { n.getInt(it) })
        assertEquals(3,r.getInt("items"));assertEquals(1,r.r("r2.d14").getInt("quiet"))
    }
    @Test fun aLaterMentionKnownFirstKeepsAnOlderDoneFromClosing() {
        val made=ev(at(0),op("create","i"));val talk=ev(at(6),text="철근")
        // "Done" said on day 5 but known on day 7, after the mention of day 6: nothing to close; said again on day 9: closed.
        run(listOf(made,talk,ev(at(5),op("done_suggested","i"),known=at(7))),item()).r("r1").are()
        run(listOf(made,talk,ev(at(5),op("done_suggested","i"),known=at(7)),ev(at(9),op("done_suggested","i"))),item()).r("r1").are("quiet" to 1)
    }
    /** Every closing of the past, looked at from its own moment, is one the rule sees "now" (v6.0 hides by that). */
    @Test fun thePastAndTheNowGoByTheSameRules() {
        val rnd=java.util.Random(7)
        repeat(300) { n ->
            val events=mutableListOf(ev(at(0),op("create","i",due=if(rnd.nextBoolean()) "" else "2026-10-0${1+rnd.nextInt(9)}")))
            repeat(rnd.nextInt(5)) { val d=1+rnd.nextInt(40);val known=at(d)+rnd.nextInt(5)*day
                events+=when(rnd.nextInt(4)) { 0 -> ev(at(d),op("done_suggested","i"),known=known);1 -> ev(at(d),op("update","i",due=if(rnd.nextBoolean()) "" else "2026-10-1${rnd.nextInt(9)}"),known=known)
                    2 -> ev(at(d),text="철근",known=known);else -> ev(at(d),known=known) } }
            // The first night at which the replay counts a closing is the first at which "now" holds.
            val rules=listOf("r1" to "r1","r2.d21" to "r2d21","r3.d7" to "r3d7")
            val firstPast=HashMap<String,Int>();val firstNow=HashMap<String,Int>()
            for(d in 0..80) { val t=AutoClose.night(at(d)) // when the night looks
                val due=events.filter { it.knownMs<=t }.sortedWith(compareBy({ it.knownMs },{ it.callMs })).flatMap { it.ops }.filter { it.op!="done_suggested" && it.due.isNotEmpty() }.lastOrNull()?.due.orEmpty()
                val r=run(events,item(due=due),at=t)
                for((past,name) in rules) { val c=r.r(past)
                    if(listOf("seen","quiet","young").sumOf { c.getInt(it) }>0) firstPast.putIfAbsent(name,d)
                    if(r.getJSONObject("now").getInt(name)>0) firstNow.putIfAbsent(name,d) } }
            assertEquals("round $n",firstPast,firstNow)
        }
    }
    private val all=AutoClose.Rules(true,14,3)
    private fun quiet(events:List<AutoClose.Event>,at:Long=now,rules:AutoClose.Rules=all,vararg items:AutoClose.Item)=AutoClose.quiet(events,items.toList().ifEmpty { listOf(item()) },emptyList(),at,rules)
    /** v6.0: what the replay closed at C is hidden when looked at from C, by the same rule, and not a moment before. */
    @Test fun whatTheReplayClosedIsHiddenFromThatMoment() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"))
        assertEquals(mapOf("i" to "r1"),quiet(listOf(made,done),done.knownMs));assertEquals(emptyMap<String,String>(),quiet(listOf(made,done),done.knownMs-1))
        val c=at(0)+14*day
        assertEquals(mapOf("i" to "r2"),quiet(listOf(made),c));assertEquals(emptyMap<String,String>(),quiet(listOf(made),c-1))
        val n=AutoClose.night(c);assertEquals(mapOf("i" to "r2"),quiet(listOf(made),n))
        run(listOf(made),item(),at=n).r("r2.d14").are("young" to 1);run(listOf(made),item(),at=n-1).r("r2.d14").are()
        val due=ev(at(0),op("create","i",due="2026-10-05"));val end=LocalDate.parse("2026-10-09").atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli()
        assertEquals(mapOf("i" to "r3"),quiet(listOf(due),end,all,item(due="2026-10-05")));assertEquals(emptyMap<String,String>(),quiet(listOf(due),end-1,all,item(due="2026-10-05")))
    }
    @Test fun aMentionShowsItAgainAndOneThatOnlySaysDoneDoesNot() {
        val made=ev(at(0),op("create","i"))
        for(e in listOf(ev(at(15),op("update","i",applied=false)),ev(at(15),op("create","","철근 반입",applied=false)),ev(at(15),text="철근 이야기")))
            assertEquals(emptyMap<String,String>(),quiet(listOf(made,e),at(16)))
        assertEquals(mapOf("i" to "r1"),quiet(listOf(made,ev(at(15),op("done_suggested","i"),text="철근 반입 끝")),at(16)))
        assertEquals("only r2 on: still quiet",mapOf("i" to "r2"),quiet(listOf(made,ev(at(15),op("done_suggested","i"),text="철근 반입 끝")),at(16),AutoClose.Rules(false,14,null)))
        assertEquals("another company's",mapOf("i" to "r2"),quiet(listOf(made,ev(at(15),op("create","j","철근 반입"),key="c:b")),at(16)))
    }
    @Test fun onlyTheRulesInForceHideAndTheGuardHoldsForAll() {
        val done=listOf(ev(at(0),op("create","i")),ev(at(5),op("done_suggested","i")))
        assertEquals(emptyMap<String,String>(),quiet(done,rules=AutoClose.Rules.NONE));assertEquals(mapOf("i" to "r2"),quiet(done,rules=AutoClose.Rules(false,21,7)))
        assertEquals(emptyMap<String,String>(),quiet(done,now,all,item(quote="30톤")));for(s in listOf("done","merged","wrong")) assertEquals(emptyMap<String,String>(),quiet(done,now,all,item(status=s)))
    }
    /** An item the morning tidy made has no call: its making is its last mention. The replay does not count it. */
    @Test fun anItemTheTidyMadeGoesQuietFromItsMaking() {
        val tidy=AutoClose.Item("t","철근 회신 받았는지","","","open",null,"a",at(10))
        val older=ev(at(5),text="철근");val later=ev(at(12),text="철근")
        assertEquals(mapOf("t" to "r2"),quiet(listOf(older),at(24),all,tidy));assertEquals(emptyMap<String,String>(),quiet(listOf(older),at(24)-1,all,tidy))
        assertEquals(emptyMap<String,String>(),quiet(listOf(older,later),at(25),all,tidy));assertEquals(mapOf("t" to "r2"),quiet(listOf(older,later),at(26),all,tidy))
        assertEquals(mapOf("t" to "r2"),quiet(emptyList(),at(24),all,tidy))
    }
    @Test fun theRulesComeOnlyFromAllowedValues() {
        fun s(mode:String?,rules:String?)=JSONObject().apply { mode?.let { put(AutoClose.SWITCH,it) };AutoHide.of("""{"tasks":${rules ?: "{}"}}""")?.let { put(AutoHide.RULES,it.toString()) } }
        val r=AutoHide.rules(s("on","""{"rules":["r1","r3"],"quietDays":14,"pastDays":3}"""));assertTrue(r.said);assertNull(r.quiet);assertEquals(3,r.past)
        assertEquals(14,AutoHide.rules(s("on","""{"rules":["r2"]}""")).quiet);assertEquals(7,AutoHide.rules(s("on","""{"rules":["r3"],"pastDays":5}""")).past)
        for(m in listOf("off","count",null)) assertTrue(AutoHide.rules(s(m,"""{"rules":["r1"]}""")).none)
        assertTrue(AutoHide.rules(s("on",null)).none);assertTrue(AutoHide.rules(s("on","""{"rules":["r9"]}""")).none);assertNull(AutoHide.of("x"));assertNull(AutoHide.of("""{"tasks":{"rules":"r1"}}"""))
    }
    @Test fun aStoredAnalysisIsReadAndAPersonalOneIsNot() {
        val json=JSONObject().put("analysis",JSONObject().put("summary","철근 이야기").put("keyPoints",JSONArray().put("내일 반입")).put("business",true))
            .put("applied",JSONArray().put(JSONObject().put("op","create").put("itemId","i").put("title","철근 반입").put("due","2026-10-05").put("applied",true)))
        val e=AutoClose.event(1,2,setOf(a),json.toString())!!
        assertEquals("철근이야기내일반입",e.text);assertFalse(e.cut);assertEquals("2026-10-05",e.ops.single().due);assertTrue(e.ops.single().applied)
        assertTrue(AutoClose.event(1,2,setOf(a),"""{"analysis":{"summary":"요약","business":true}}""")!!.cut)
        assertNull(AutoClose.event(1,2,setOf(a),"""{"analysis":{"summary":"개인 내용","business":false}}"""));assertNull(AutoClose.event(1,2,setOf(a),"x"))
    }
    @Test fun theWordsOfATitleLeaveOutNamesAndCheckWords() {
        assertEquals(listOf("철근","반입","일정"),AutoClose.words("김민수 과장 철근 반입 일정 확인",NameKey.cuts(listOf("김민수"))))
        assertEquals(listOf("확인"),AutoClose.words("확인",NameKey.cuts(emptyList())))
    }
    @Test fun titlesTakenApartCompareAsBefore() {
        val names=listOf("김민수","△△철강")
        val t=listOf("김민수 과장 철근 반입 일정 확인","김민수 과장 철근 반입 수량 확인","△△철강 김민수 과장 3층 철근 견적서 회신 확인","3층 철근 견적서 회신 여부 확인","4층 철근 견적서 회신 여부 확인","확인","3층철근견적서회신여부확인","","도면")
        val cuts=NameKey.cuts(names)
        for(x in t) for(y in t) assertEquals("$x / $y",NameKey.sameWords(x,y) || NameKey.nearTitle(x,y,names),NameKey.near(NameKey.Title(x,cuts),NameKey.Title(y,cuts)))
    }
    @Test fun theHeartbeatCarriesNumbersAndTwoCodesOnly() {
        val r=run(listOf(ev(at(0),op("create","i")),ev(at(5),op("done_suggested","i")),ev(at(8))),item()).put("day","2026-12-24").put("ms",12).put("title","철근 반입").put("err","한글")
        r.getJSONObject("r1").put("name","김민수").put("seen","셋")
        val h=AutoClose.heartbeat(r.toString())!!
        assertFalse(h.toString(),Regex("[가-힣]").containsMatchIn(h.toString()));assertTrue(h.isNull("err"));assertEquals("2026-12-24",h.getString("day"))
        assertEquals(setOf("v","day","ms","items","err","r1","r2","r3","now","skipNow","clock","plan","mentionMs"),h.keys().asSequence().toSet())
        assertEquals(setOf("seen","upd","near","done","talk2","talk1","quiet","young","guarded","noKey","tidyMade","cos"),h.r("r3.d14").keys().asSequence().toSet())
        assertEquals("SLOW",AutoClose.heartbeat("""{"v":5,"day":"2026-12-24","ms":5001,"err":"SLOW"}""")!!.getString("err"))
        assertNull("counted the old way: not sent",AutoClose.heartbeat("""{"v":4,"day":"2026-12-24","ms":12,"items":3}"""))
        assertNull(AutoClose.heartbeat(null));assertNull(AutoClose.heartbeat("x"))
    }
    @Test fun aStopEndsTheReplay() {
        val list=listOf(ev(at(0),op("create","i")))
        assertEquals("SLOW",assertThrows(AutoClose.Stopped::class.java) { AutoClose.replay(list,listOf(item()),emptyList(),now) { throw AutoClose.Stopped("SLOW") } }.code)
    }
    @Test fun aStoreAsLargeAsThePhonesIsCountedInTime() {
        val rnd=java.util.Random(3);val nouns=listOf("철근","거푸집","도면","타설","벽지","창호","방수","전기","배관","타일","석고","단열")
        val events=(0 until 4000).map { i -> val d=(i/50);AutoClose.Event(at(d)+i,at(d)+i+60_000,setOf("k:${rnd.nextInt(150)}","c:${rnd.nextInt(60)}"),
            listOf(op(if(i%5==0) "create" else "create",if(i%5==0) "i$i" else "",nouns[rnd.nextInt(12)]+" "+nouns[rnd.nextInt(12)]+" $i",applied=i%5==0)),"요약".repeat(200)+nouns[rnd.nextInt(12)],false) }
        val items=events.flatMap { it.ops }.filter { it.applied }.map { AutoClose.Item(it.itemId,it.title,"","","open",null,"${rnd.nextInt(60)}") }
        val names=(0 until 600).map { "가나다$it" }
        val began=System.nanoTime();val r=AutoClose.replay(events,items,names,now);val ms=(System.nanoTime()-began)/1_000_000
        println("autoClose 4000 events, ${items.size} items: $ms ms");assertEquals(800,r.getInt("items"));assertTrue("$ms",ms<5_000)
    }
    @Test fun onlyTheThreeWordsSwitchIt() {
        assertEquals("off",AutoClose.of("""{"tasks":{"autoClose":"off"}}"""));assertEquals("count",AutoClose.of("""{"tasks":{"autoClose":"count"}}"""));assertEquals("on",AutoClose.of("""{"tasks":{"autoClose":"on"}}"""));assertTrue(AutoClose.on(JSONObject().put(AutoClose.SWITCH,"on")))
        for(t in listOf(null,"","{}","""{"tasks":{}}""","""{"tasks":{"autoClose":"hide"}}""","""{"tasks":{"autoClose":true}}""")) assertNull(AutoClose.of(t))
        assertTrue(AutoClose.on(JSONObject()));assertFalse(AutoClose.on(JSONObject().put(AutoClose.SWITCH,"off")));assertTrue(AutoClose.on(JSONObject().put(AutoClose.SWITCH,"x")))
    }
}
