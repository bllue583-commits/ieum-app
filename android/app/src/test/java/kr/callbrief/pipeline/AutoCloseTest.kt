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
        for(k in listOf("seen","upd","near","talk","quiet","young","held")) assertEquals("$k in $this",w[k] ?: 0,getInt(k)) }

    @Test fun aCallThatSaysDoneClosesAndAnyLaterMentionCountsOnce() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"),text="철근 반입 끝났다")
        run(listOf(made,done,ev(at(8))),item()).r("r1").are("seen" to 1)
        run(listOf(made,done,ev(at(8),op("update","i",applied=false),op("create","",applied=false),text="철근 반입")),item()).r("r1").are("seen" to 1,"upd" to 1)
        run(listOf(made,done,ev(at(8),op("create","j","철근 반입"))),item()).r("r1").are("seen" to 1,"near" to 1)
        run(listOf(made,done,ev(at(8),op("create","","철근 반입",applied=false))),item()).r("r1").are("seen" to 1,"near" to 1)
        run(listOf(made,done,ev(at(8),text="철근이 아직 안 왔다고 함")),item()).r("r1").are("seen" to 1,"talk" to 1)
        // Said done a second time: not a coming back by itself, and only the first closing counts.
        run(listOf(made,done,ev(at(8),op("done_suggested","i"),text="철근 반입 끝")),item()).r("r1").are("seen" to 1)
        // Only suggested (the item was the user's own): the rule had nothing to close.
        run(listOf(made,ev(at(5),op("done_suggested","i",applied=false)),ev(at(8))),item()).r("r1").are()
    }
    @Test fun withoutAChanceToHearItIsQuietNotSeen() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"))
        run(listOf(made,done),item()).r("r1").are("quiet" to 1)
        // Another company's call about the same thing is neither a chance nor a mention.
        run(listOf(made,done,ev(at(8),op("create","j","철근 반입"),key="c:b",text="철근 반입")),item()).r("r1").are("quiet" to 1)
    }
    @Test fun theWindowIsFourteenDaysToTheMillisecond() {
        val made=ev(at(0),op("create","i"));val done=ev(at(5),op("done_suggested","i"),known=at(5))
        val end=at(5)+AutoClose.WINDOW
        run(listOf(made,done,ev(end,text="철근")),item()).r("r1").are("seen" to 1,"talk" to 1)
        run(listOf(made,done,ev(end+1,text="철근")),item()).r("r1").are("quiet" to 1)
        run(listOf(made,done),item(),at=end-1).r("r1").are("young" to 1)
        run(listOf(made,done),item(),at=end).r("r1").are("quiet" to 1)
    }
    @Test fun aLateAnalysisIsNotUsedToCloseButCountsAsComingBack() {
        val made=ev(at(0),op("create","i"))
        // Said on day 10, known on day 20: R2 closed on day 14 without knowing it.
        run(listOf(made,ev(at(10),text="철근",known=at(20))),item()).r("r2.d14").are("seen" to 1,"talk" to 1)
        // Known in time, the same call moves the closing on instead (day 24), and nothing comes after it.
        run(listOf(made,ev(at(10),text="철근")),item()).r("r2.d14").are("quiet" to 1)
        // A call from before "it is done" that is analysed after it is no news.
        run(listOf(made,ev(at(5),op("done_suggested","i")),ev(at(4),text="철근",known=at(6))),item()).r("r1").are("quiet" to 1)
    }
    @Test fun theDueDateIsFollowedThroughAppliedChangesOnly() {
        val made=ev(at(0),op("create","i",due="2026-10-05"))
        // Closed 3 days after the end of 10/5, that is at the start of 10/9 (day 8 less ten hours).
        run(listOf(made,ev(at(7)),ev(at(9),text="철근")),item()).r("r3.d3").are("seen" to 1,"talk" to 1)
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
        run(list,item(status="merged",done=at(30))).r("r1").are();run(list,item(status="wrong",done=at(30))).r("r1").are()
        run(list,item(status="done",done=at(5)+AutoClose.WINDOW-1)).r("r1").are();run(list,item(status="done",done=null)).r("r1").are()
        run(list,item(status="done",done=at(5)+AutoClose.WINDOW)).r("r1").are("seen" to 1)
        run(list).r("r1").are();run(list.drop(1),item()).r("r1").are() // no row, or not made by a call
        val now=run(list,item(status="merged"),item("x",status="done"),item("y",status="wrong"),item("z",status="needs_confirmation",due="2026-10-01"),item("w")).getJSONObject("now")
        assertEquals(listOf(2,1,1,1),listOf("open","confirm","noDue","past").map { now.getInt(it) })
    }
    @Test fun moneyAmountsAndSafetyAreHeldBackFromTheQuietRules() {
        for(t in listOf("철근 30톤 반입","기성 청구","안전 점검표 보내기","도급 계약서 받기","3,500만원 송금","삼백만 원 보내기","돈 보내기","레미콘 24루베","펌프카 2대")) assertTrue(t,AutoClose.guarded(t))
        for(t in listOf("3층 타설 일정 확인","11/5 철근 반입","도면 보내기","2공구 회의","5월 3일 오전 9시 미팅","3개월 뒤 연락","돈까스집 예약")) assertFalse(t,AutoClose.guarded(t))
        val list=listOf(ev(at(0),op("create","i")),ev(at(30),op("done_suggested","i")),ev(at(33)))
        val r=run(list,item(quote="삼십 톤, 30톤 들어와요"))
        r.r("r2.d14").are("held" to 1);r.r("r1").are("held" to 1,"seen" to 1)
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
            // The first day-step at which the replay counts a closing is the first at which "now" holds.
            val rules=listOf("r1" to "r1","r2.d21" to "r2d21","r3.d7" to "r3d7")
            val firstPast=HashMap<String,Int>();val firstNow=HashMap<String,Int>()
            for(d in 0..160) { val t=at(0)+d*day/2-3_600_000 // 9 and 21 o'clock: between any two things known (10 o'clock)
                val due=events.filter { it.knownMs<=t }.sortedWith(compareBy({ it.knownMs },{ it.callMs })).flatMap { it.ops }.filter { it.op!="done_suggested" && it.due.isNotEmpty() }.lastOrNull()?.due.orEmpty()
                val r=run(events,item(due=due),at=t)
                for((past,name) in rules) { val c=r.r(past)
                    if(listOf("seen","quiet","young").sumOf { c.getInt(it) }>0) firstPast.putIfAbsent(name,d)
                    if(r.getJSONObject("now").getInt(name)>0) firstNow.putIfAbsent(name,d) } }
            assertEquals("round $n",firstPast,firstNow)
        }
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
        assertEquals(setOf("v","day","ms","items","err","r1","r2","r3","now"),h.keys().asSequence().toSet())
        assertEquals(setOf("seen","upd","near","talk","quiet","young","held","cos"),h.r("r3.d14").keys().asSequence().toSet())
        assertEquals("SLOW",AutoClose.heartbeat("""{"v":1,"day":"2026-12-24","ms":5001,"err":"SLOW"}""")!!.getString("err"))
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
    @Test fun onlyTheTwoWordsSwitchIt() {
        assertEquals("off",AutoClose.of("""{"tasks":{"autoClose":"off"}}"""));assertEquals("count",AutoClose.of("""{"tasks":{"autoClose":"count"}}"""))
        for(t in listOf(null,"","{}","""{"tasks":{}}""","""{"tasks":{"autoClose":"on"}}""","""{"tasks":{"autoClose":true}}""")) assertNull(AutoClose.of(t))
        assertTrue(AutoClose.on(JSONObject()));assertFalse(AutoClose.on(JSONObject().put(AutoClose.SWITCH,"off")));assertTrue(AutoClose.on(JSONObject().put(AutoClose.SWITCH,"x")))
    }
}
