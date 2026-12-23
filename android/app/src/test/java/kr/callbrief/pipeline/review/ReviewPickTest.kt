package kr.callbrief.pipeline.review

import android.content.Context
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.NumberGuard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
class ReviewPickTest {
    private val lines=listOf("네 안녕하세요","철근 D13 이 톤 월요일에 넣어 드릴게요","견적서는 금요일까지 보내 주세요","단단 이엔씨 쪽에 물어볼게요","네 들어가세요")
    private fun task(quote:String,owner:String="me",tentative:Boolean=false,guard:List<String> =emptyList(),fuzzy:Boolean=false,id:String="w1")=
        ReviewPick.Task(id,"제목 $quote",owner,quote,tentative,guard,fuzzy)
    private fun call(key:String,at:Long,ms:Long=60_000,tasks:List<ReviewPick.Task> =emptyList(),heard:List<String> =emptyList(),
                     times:NumberGuard.Times?=null)=ReviewPick.Call(key,at,ms,lines,times,tasks,heard)

    @Test fun findsTheQuotedLine() {
        assertEquals(1,ReviewPick.lineOf(lines,"철근 D13 이 톤 월요일에"))
        assertEquals(2,ReviewPick.lineOf(lines,"견적서는금요일까지"))
        assertEquals(-1,ReviewPick.lineOf(lines,"전혀 없는 말"))
        assertEquals(-1,ReviewPick.lineOf(emptyList(),"아무거나"))
    }

    @Test fun flagsEveryUnsureLineStrongestFirst() {
        val c=call("a",1,tasks=listOf(task("견적서는 금요일까지",owner="unknown",id="w2"),task("철근 D13 이 톤",tentative=true),task("네 들어가세요")),
            heard=listOf("단단 이엔씨"),times=NumberGuard.Times(lines.indices.map { it*5000L },lines.indices.map { it*5000L+4000 },mapOf(0 to listOf("1"))))
        val f=ReviewPick.flagged(c)
        // v5.3: no cut to three (the fourth, line 0's unsure number, used to be dropped and its probability was undefined).
        assertEquals(listOf(ReviewPick.Kind.OWNER,ReviewPick.Kind.NUMBER,ReviewPick.Kind.NAME,ReviewPick.Kind.HEARD),f.map { it.kind })
        assertEquals(listOf(2,1,3,0),f.map { it.line })
        // A sure item with an exact quote is not asked.
        assertTrue(ReviewPick.flagged(call("b",1,tasks=listOf(task("네 들어가세요")))).isEmpty())
    }

    // ---- v5.3 bundle 2: coins, pi, thinning, expiry ------------------------------------------------------------------------
    private val unsure=NumberGuard.Times(lines.indices.map { it*5000L },lines.indices.map { it*5000L+4000 },mapOf(0 to listOf("1")))
    private fun shortFlagged()=call("s",1,ms=90_000,tasks=listOf(task("견적서는 금요일까지",owner="unknown",id="w2"),task("철근 D13 이 톤",tentative=true)))
    private fun longFlagged()=call("l",2,ms=600_000,tasks=listOf(task("견적서는 금요일까지",owner="unknown",id="w2")),heard=listOf("단단 이엔씨"),times=unsure)

    @Test fun piIsWrittenAtTheDraw() {
        val r=java.util.Random(1)
        // Drawn whole: one item, pi = w, and its flagged lines get no coin of their own.
        assertEquals(listOf(ReviewPick.Kind.WHOLE to 1.0),ReviewPick.coins(shortFlagged(),1.0,1.0,r).map { it.kind to it.pi })
        // Not drawn whole on a call that could have been: every flagged line, pi = q(1-w).
        val s=ReviewPick.coins(shortFlagged(),0.0,1.0,r)
        assertEquals(listOf(2,1),s.map { it.line });assertTrue(s.all { it.pi==1.0 })
        assertTrue(ReviewPick.coins(shortFlagged(),0.25,1.0,java.util.Random(3)).let { it.isEmpty() || it.first().kind==ReviewPick.Kind.WHOLE || it.all { i -> i.pi==0.75 } })
        // A long call can never be drawn whole: pi = q, whatever w.
        val l=ReviewPick.coins(longFlagged(),1.0,1.0,r)
        assertEquals(3,l.size);assertTrue(l.all { it.pi==1.0 && it.kind!=ReviewPick.Kind.WHOLE })
        assertTrue(ReviewPick.coins(longFlagged(),0.5,0.0,r).isEmpty())
        // A short call with no words is not drawn whole.
        assertFalse(ReviewPick.wholeEligible(ReviewPick.Call("e",1,60_000,listOf(""," "),null,emptyList(),emptyList())))
        assertFalse(ReviewPick.wholeEligible(call("x",1,ms=10_000)));assertTrue(ReviewPick.wholeEligible(call("y",1,ms=180_000)))
    }

    @Test fun aFixedSeedGivesTheSameDraw() {
        fun draw(seed:Long)=listOf(shortFlagged(),longFlagged(),call("n",3,ms=120_000)).flatMap { ReviewPick.coins(it,0.3,0.5,java.util.Random(seed+it.atMs)) }
            .map { Triple(it.key,it.kind,it.pi) }
        assertEquals(draw(42),draw(42))
        val t1=ReviewPick.thin((1..9).toList(),{ it<=2 },4,java.util.Random(9));val t2=ReviewPick.thin((1..9).toList(),{ it<=2 },4,java.util.Random(9))
        assertEquals(t1,t2)
    }

    /** Monte Carlo: over many days, how often each item is drawn equals the pi written on it (Poisson sample), and after
     * thinning, 1{kept}/pi averages 1 for every item (the Horvitz-Thompson condition the answers are weighted by). */
    @Test fun drawnFrequencyMatchesPi() {
        val calls=listOf(shortFlagged(),longFlagged(),call("n",3,ms=120_000),call("m",4,ms=150_000,tasks=listOf(task("철근 D13 이 톤",guard=listOf("number")))))
        val w=0.05;val q=0.2;val n=40_000
        val drawn=HashMap<String,Int>();val pis=HashMap<String,Double>()
        val ht=HashMap<String,Double>();val ht2=HashMap<String,Double>()
        val r=java.util.Random(20261207)
        repeat(n) {
            val items=calls.flatMap { ReviewPick.coins(it,w,q,r) }
            for(i in items) { drawn.merge(i.key,1) { a,b -> a+b };pis.putIfAbsent(i.key,i.pi)?.let { p -> assertEquals(p,i.pi,1e-12) } }
            val t=ReviewPick.thin(items,{ it.random },2,r)
            for((i,share) in t.keep) { val v=1.0/(i.pi*share);ht.merge(i.key,v) { a,b -> a+b };ht2.merge(i.key,v*v) { a,b -> a+b } }
        }
        // Every possible item showed up, with the pi the design gives.
        assertEquals(mapOf("s#whole" to w,"n#whole" to w,"m#whole" to w,"s#2" to q*(1-w),"s#1" to q*(1-w),"m#1" to q*(1-w),"l#2" to q,"l#3" to q,"l#0" to q),pis)
        for((k,p) in pis) {
            val f=drawn.getValue(k).toDouble()/n
            assertEquals("drawn share of $k",p,f,4*Math.sqrt(p*(1-p)/n))
            val mean=ht.getValue(k)/n;val sd=Math.sqrt(ht2.getValue(k)/n-mean*mean)
            // Thinning with whole calls first leaves a flagged line no chance on a day when two whole calls are drawn
            // (w² ≈ 0.003 here): that is the only bias, and it is below the tolerance.
            assertEquals("1{kept}/pi of $k",1.0,mean,5*sd/Math.sqrt(n.toDouble())+0.01)
        }
    }

    @Test fun thinningKeepsWholeCallsFirstAndAtRandom() {
        val r=java.util.Random(5)
        // Room for all: nothing changes.
        assertEquals(ReviewPick.Thinned((1..3).map { it to 1.0 },emptyList()),ReviewPick.thin((1..3).toList(),{ false },3,r))
        assertEquals(ReviewPick.Thinned((1..3).map { it to 1.0 },emptyList()),ReviewPick.thin((1..3).toList(),{ false },0,r))
        // 2 whole + 6 flagged, room 4: both whole kept (× 1), 2 of 6 flagged (× 1/3).
        val t=ReviewPick.thin((1..8).toList(),{ it<=2 },4,r)
        assertEquals(listOf(1,2),t.keep.filter { it.second==1.0 }.map { it.first })
        assertEquals(2,t.keep.count { it.first>2 && Math.abs(it.second-1.0/3)<1e-12 });assertEquals(4,t.dropped.size)
        // 3 whole, room 2: 2 of 3 whole (× 2/3), every flagged line goes.
        val u=ReviewPick.thin((1..5).toList(),{ it<=3 },2,r)
        assertEquals(2,u.keep.size);assertTrue(u.keep.all { it.first<=3 && Math.abs(it.second-2.0/3)<1e-12 })
        assertEquals(setOf(4,5),u.dropped.filter { it>3 }.toSet())
        // Uniform: each of 6 flagged lines kept about a third of the time.
        val kept=IntArray(7)
        repeat(30_000) { ReviewPick.thin((1..6).toList(),{ false },2,r).keep.forEach { kept[it.first]++ } }
        for(i in 1..6) assertEquals(1.0/3,kept[i]/30_000.0,0.02)
    }

    @Test fun waitingItemsExpireWithAReason() {
        val day=86_400_000L
        assertEquals("age",ReviewPick.expiry(0,7*day,true,7*day))
        assertEquals("textGone",ReviewPick.expiry(0,3*day,false,7*day))
        assertEquals(null,ReviewPick.expiry(0,3*day,true,7*day))
    }

    /** v5.3 (roadmap 9 rule 4): no file or no block keeps the switch as it is; the new keys take only their sets' values. */
    @Test fun configKeepsWhatTheFileDoesNotSay() {
        assertEquals(ReviewConfig(),ReviewConfig.parse(JSONObject().put("on","true")).copy(present=false))
        assertTrue(ReviewConfig.parse(JSONObject().put("on",true).put("perDay",99)).let { it.on && it.perDay==20 })
        val on=ReviewConfig(on=true,present=true,flagQ=0.3,wholeW=0.1)
        assertEquals(on,ReviewConfig.parse(JSONObject().put("on",true),on))
        assertEquals(on.copy(flagQ=0.5),ReviewConfig.parse(JSONObject().put("on",true).put("flagQ",0.5).put("wholeW",0.07),on))
        assertEquals(on,ReviewConfig.parse(JSONObject().put("on",true).put("flagQ","0.5").put("wholeW",true),on))
        assertEquals(ReviewPick.DEFAULT_Q to ReviewPick.DEFAULT_W,ReviewConfig().let { it.flagQ to it.wholeW })
        assertEquals(on,ReviewConfig.parse(on.toJson()))
        val app=RuntimeEnvironment.getApplication() as Context
        val settings=SecureSettings(app)
        settings.update { it.put(ReviewConfig.KEY,on.toJson().toString()) }
        for(text in listOf(null,"{oops","{}","""{"bench":{"on":false}}""")) { ReviewConfig.apply(settings,text);assertEquals(on,ReviewConfig.stored(settings.snapshot())) }
        ReviewConfig.apply(settings,"""{"review":{"on":true,"flagQ":0.05}}""")
        assertEquals(on.copy(flagQ=0.05),ReviewConfig.stored(settings.snapshot()))
        ReviewConfig.apply(settings,"""{"review":{"on":false}}""")
        assertFalse(ReviewConfig.stored(settings.snapshot()).on)
    }

    @Test fun answersBecomeEffects() {
        val a=JSONObject().put("task",JSONObject().put("itemId","w1").put("status","notPromise"))
            .put("tasks",JSONArray().put(JSONObject().put("itemId","w2").put("status","owner")).put(JSONObject().put("itemId","w3").put("status","wrong").put("text","2톤이 아니라 12톤"))
                .put(JSONObject().put("itemId","w4").put("status","ok")).put(JSONObject().put("status","wrong"))
                .put(JSONObject().put("itemId","w5").put("status","number").put("text","3시가 아니라 4시")))
        val e=Review.effects(a)
        assertEquals(listOf("w1","w2","w3","w5"),e.map { it.itemId })
        assertTrue(e[0].wrong)
        assertEquals("관리자 확인: 2톤이 아니라 12톤",e[2].note)
    }

    /** v5.3 bundle 3: the sealed meta is v2: the item's hash, call hash, pi and sample kind; each check item's due, flags,
     * applied and line; a number mark per line. Lines stay strings (either page reads either clip). */
    @Test fun metaV2CarriesWhatAnAnswerIsCountedBy() {
        val t1=ReviewPick.Task("w1","철근 2톤 납품","me","철근 D13 이 톤",true,listOf("number"),false,"2026-12-10",true)
        val t2=ReviewPick.Task(null,"견적서","them","견적서는 금요일까지",false,emptyList(),true)
        val c=call("k",1_800_000_000_000L,ms=90_000,tasks=listOf(t1,t2))
        val whole=ReviewPick.Item(ReviewPick.Kind.WHOLE,c,-1,null,0.05)
        val m=Review.meta("c_x",whole,"상대",0,lines.size,0,90_000)
        assertEquals("ieum.review.v2",m.getString("schema"));assertEquals(Review.META_V,2)
        assertEquals(Review.hash("k#whole"),m.getString("h"));assertEquals(Review.hash("k"),m.getString("c"))
        assertEquals(0.05,m.getDouble("pi"),0.0);assertEquals(0.05,m.getDouble("pi0"),0.0);assertEquals("whole",m.getString("sample"));assertFalse(m.getBoolean("retest"))
        assertEquals(lines.size,m.getJSONArray("lines").length());assertEquals(lines[0],m.getJSONArray("lines").getString(0))
        assertEquals(listOf(false,true,false,false,false),(0 until lines.size).map { m.getJSONArray("lineN").getBoolean(it) })
        val a=m.getJSONArray("tasks").getJSONObject(0);val b=m.getJSONArray("tasks").getJSONObject(1)
        assertEquals("2026-12-10",a.getString("due"));assertTrue(b.isNull("due"))
        assertTrue(a.getJSONObject("flag").getBoolean("tentative"));assertEquals("number",a.getJSONObject("flag").getJSONArray("guard").getString(0))
        assertTrue(b.getJSONObject("flag").getBoolean("fuzzy"))
        assertTrue(a.getBoolean("applied"));assertFalse(b.getBoolean("applied"))
        assertEquals(1,a.getInt("line"));assertEquals(2,b.getInt("line"))
        // A flagged line: the window's lines, the line relative to it; a quote outside the window is -1. pi as thinned.
        val flag=ReviewPick.Item(ReviewPick.Kind.NUMBER,c,1,t1,0.19)
        val f=Review.meta("c_y",flag,"상대",0,3,0,5_000,pi=0.19*0.5)
        assertEquals("flag",f.getString("sample"));assertEquals(0.095,f.getDouble("pi"),1e-12);assertEquals(1,f.getInt("focus"))
        assertEquals(1,f.getJSONObject("task").getInt("line"))
        assertEquals(-1,Review.meta("c_z",ReviewPick.Item(ReviewPick.Kind.QUOTE,c,2,t2),"상대",3,5,0,1).getJSONObject("task").getInt("line"))
        // The answer can say the date is wrong.
        assertEquals("관리자 확인: 날짜가 달라요",Review.effects(JSONObject().put("task",JSONObject().put("itemId","w1").put("status","date"))).single().note)
    }

    private class FakeHub(var branch:Boolean=true):ReviewHub {
        val files=LinkedHashMap<String,String>()
        override fun ensureBranch() { branch=true }
        override fun branchExists()=branch
        override fun putBytes(path:String,bytes:ByteArray) { files[path]="x" }
        override fun list(dir:String)=files.keys.filter { it.startsWith("$dir/") }.map { it.removePrefix("$dir/") to "sha" }
        override fun getText(path:String)=files.getValue(path)
        override fun delete(path:String,sha:String) { files.remove(path) }
        override fun deleteBranch() { branch=false;files.clear() }
    }

    @Test fun sweepAppliesAnswersDeletesOldAndDropsTheEmptyBranch() {
        val app=RuntimeEnvironment.getApplication() as Context
        val settings=SecureSettings(app)
        val now=1_800_000_000_000L
        settings.update { it.put(ReviewConfig.KEY,ReviewConfig(on=true).toJson().toString())
            .put(Review.KEY,JSONObject().put("live",JSONArray().put(JSONObject().put("id","c_a").put("atMs",now-3_600_000))
                .put(JSONObject().put("id","c_old").put("atMs",now-8*86_400_000L))).toString()) }
        val hub=FakeHub()
        hub.files["clips/c_a.bin"]="x";hub.files["clips/c_old.bin"]="x";hub.files["clips/c_orphan.bin"]="x"
        hub.files["answers/c_a.json"]=JSONObject().put("id","c_a").put("task",JSONObject().put("itemId","w9").put("status","notPromise")).toString()
        // An answer to a clip this phone never sent changes nothing (and is taken down).
        hub.files["answers/c_zz.json"]=JSONObject().put("id","c_zz").put("task",JSONObject().put("itemId","w8").put("status","notPromise")).toString()
        val applied=ArrayList<Review.Effect>()
        val key=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public
        var queued=0
        Review.onHeartbeat(app,null,now,hub={ hub },queue={ queued++ },apply={ applied+=it;true },key={ key },population={ emptyList() },
            dir=java.nio.file.Files.createTempDirectory("rv").toFile())
        assertEquals(listOf("w9"),applied.map { it.itemId })
        assertTrue(hub.files.isEmpty())
        assertFalse(hub.branch) // nothing waits: the branch goes
        val s=Review.parse(settings.snapshot().optString(Review.KEY))
        assertEquals(1,s.optLong("answered"));assertEquals(1,s.optLong("expired"));assertEquals(0,Review.live(s).size)
        assertEquals(1,queued)
        val hb=Review.heartbeat(settings.snapshot())!!
        assertEquals(1,hb.optLong("answered"));assertEquals(1,hb.optLong("applied"))
    }

    /** v5.7 prep: what the answers asked for (asked) and what did not go in (applyMiss), apart from applied, so a "맞아요"
     * answer (nothing asked) and a failed apply are told apart. Numbers only in the heartbeat. */
    @Test fun askedAndApplyMissAreCountedApart() {
        val app=RuntimeEnvironment.getApplication() as Context
        val settings=SecureSettings(app)
        val now=1_800_000_000_000L
        settings.update { it.put(ReviewConfig.KEY,ReviewConfig(on=true).toJson().toString())
            .put(Review.KEY,JSONObject().put("live",JSONArray().apply { listOf("c_a","c_b","c_c").forEach { id -> put(JSONObject().put("id",id).put("atMs",now-3_600_000)) } }).toString()) }
        val hub=FakeHub()
        listOf("c_a","c_b","c_c").forEach { hub.files["clips/$it.bin"]="x" }
        hub.files["answers/c_a.json"]=JSONObject().put("id","c_a").put("task",JSONObject().put("itemId","w1").put("status","notPromise")).toString()
        hub.files["answers/c_b.json"]=JSONObject().put("id","c_b").put("task",JSONObject().put("itemId","w2").put("status","notPromise")).toString()
        hub.files["answers/c_c.json"]=JSONObject().put("id","c_c").toString()  // "맞아요": nothing to change
        val key=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public
        Review.onHeartbeat(app,null,now,hub={ hub },queue={},apply={ it.itemId=="w1" },key={ key },population={ emptyList() },
            dir=java.nio.file.Files.createTempDirectory("rv").toFile())
        val hb=Review.heartbeat(settings.snapshot())!!
        assertEquals(3,hb.optLong("answered"));assertEquals(2,hb.optLong("asked"));assertEquals(1,hb.optLong("applied"));assertEquals(1,hb.optLong("applyMiss"))
        for(k in listOf("asked","applyMiss")) assertTrue(k,hb.get(k) is Number)
    }

    @Test fun offTakesEverythingDownOnce() {
        val app=RuntimeEnvironment.getApplication() as Context
        val settings=SecureSettings(app)
        settings.update { it.put(ReviewConfig.KEY,ReviewConfig(on=false,present=true).toJson().toString())
            .put(Review.KEY,JSONObject().put("live",JSONArray().put(JSONObject().put("id","c_a").put("atMs",1))).toString()) }
        val hub=FakeHub();hub.files["clips/c_a.bin"]="x"
        Review.onHeartbeat(app,null,10,hub={ hub },queue={ error("not while off") },key={ null })
        assertTrue(hub.files.isEmpty());assertFalse(hub.branch)
        assertTrue(Review.parse(settings.snapshot().optString(Review.KEY)).optBoolean("cleared"))
    }

    @Test fun wavHeaderAndLength() {
        val w=Review.wav(FloatArray(100) { 0.5f },10,30)
        assertEquals(44+40,w.size)
        assertEquals("RIFF",String(w,0,4,Charsets.US_ASCII))
    }
}
