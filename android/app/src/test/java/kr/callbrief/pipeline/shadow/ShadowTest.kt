package kr.callbrief.pipeline.shadow

import android.content.Context
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.CallTranscript
import kr.callbrief.pipeline.NumberGuard
import kr.callbrief.pipeline.PipelineAudioMath
import kr.callbrief.pipeline.PipelineSpeechAssembler
import kr.callbrief.pipeline.PipelineSpeechPlan
import kr.callbrief.pipeline.review.Review
import kr.callbrief.pipeline.review.ReviewConfig
import kr.callbrief.pipeline.review.ReviewHub
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/** v6.1 (DESIGN v6.5 2, plan ieum-impl-v6.1-v6.4 7절): the shadow's pure parts and its counting. Made-up lines only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
class ShadowTest {
    private fun l(s:Long,e:Long,t:String)=ShadowDiff.Line(s,e,t)

    @Test fun sameTextHasNoRegionsAndSpacingOrFillersDoNotCount() {
        val a=listOf(l(0,3000,"철근 넣어 드릴게요."),l(3000,6000,"음 견적서 보내 주세요"))
        val b=listOf(l(0,3000,"철근 넣어드릴게요"),l(3000,6000,"견적서 보내 주세요!"))
        assertTrue(ShadowDiff.diff(a,b).regions.isEmpty())
    }

    @Test fun aNumberDifferenceIsOneNumberRegionWithItsTimeAndContext() {
        val a=listOf(l(10_000,14_000,"철근 D13 3천 개 월요일에 넣어 드릴게요"))
        val b=listOf(l(10_000,14_000,"철근 D13 3만 개 월요일에 넣어 드릴게요"))
        val r=ShadowDiff.diff(a,b).regions
        assertEquals(1,r.size)
        assertTrue(r[0].number);assertEquals(ShadowDiff.Kind.DIFFER,r[0].kind)
        assertTrue(r[0].fromMs in 10_000..14_000 && r[0].toMs in r[0].fromMs..14_000)
        assertFalse(r[0].a==r[0].b)
        assertTrue(r[0].before.isNotEmpty() && r[0].after.isNotEmpty())
        // Widened to the whole changed word on both sides (not one inserted letter on one side).
        assertTrue(r[0].a.isNotEmpty() && r[0].b.isNotEmpty() && ' ' !in r[0].a && ' ' !in r[0].b)
    }

    @Test fun wordsOnOneSideOnlyAreOneSided() {
        val a=listOf(l(0,2000,"네 알겠습니다"))
        val b=listOf(l(0,2000,"네 알겠습니다"),l(30_000,32_000,"시청해 주셔서 감사합니다 다음에 봬요"))
        val r=ShadowDiff.diff(a,b).regions
        assertEquals(1,r.size);assertEquals(ShadowDiff.Kind.B_ONLY,r[0].kind);assertEquals("",r[0].a)
        assertTrue(r[0].fromMs>=30_000)
    }

    @Test fun regionsCloseInTimeAreMerged() {
        val a=listOf(l(0,1500,"가나다 라마바 사아자 차카타"))
        val b=listOf(l(0,1500,"가나다 라마X 사아자 차카Y"))
        assertEquals(1,ShadowDiff.diff(a,b).regions.size)
        val far=listOf(l(0,2000,"가나다 라마바"),l(20_000,22_000,"사아자 차카타"))
        val far2=listOf(l(0,2000,"가나다 라마X"),l(20_000,22_000,"사아자 차카Y"))
        assertEquals(2,ShadowDiff.diff(far,far2).regions.size)
    }

    @Test fun regionsAreWholeWordsOnBothSidesAndContextIsShared() {
        // A letter added at the end of a word on one side only: still a change of that word on both sides.
        val r=ShadowDiff.diff(listOf(l(0,3000,"자재 창고 들어가요 확인")),listOf(l(0,3000,"자재 창고로 들어가요 확인"))).regions
        assertEquals(1,r.size);assertEquals(ShadowDiff.Kind.DIFFER,r[0].kind)
        assertEquals("창고",r[0].a);assertEquals("창고로",r[0].b)
        assertEquals("자재",r[0].before);assertEquals("들어가요 확인",r[0].after)
        // A decimal point is part of the number.
        assertEquals(1,ShadowDiff.diff(listOf(l(0,1000,"3.5 미터")),listOf(l(0,1000,"35 미터"))).regions.size)
    }

    @Test fun tooManyLettersAreNotCompared() {
        val long=listOf(l(0,1000,"가".repeat(ShadowDiff.MAX_LETTERS+1)))
        assertTrue(ShadowDiff.diff(long,long).tooLong)
    }

    @Test fun pickTakesAtMostOneMainAndOneNumberPerCall() {
        fun reg(n:Boolean,i:Int)=ShadowDiff.Region(ShadowDiff.Kind.DIFFER,n,i*1000L,i*1000L+500,"a$i","b$i","","")
        val regions=(0 until 5).map { reg(false,it) }+(5 until 8).map { reg(true,it) }
        repeat(50) { seed ->
            val p=Shadow.pick(regions,java.util.Random(seed.toLong()))
            assertEquals(1,p.count { it.type=="main" && !it.repeat })
            assertEquals(1,p.count { it.type=="num" })
            assertTrue(p.count { it.repeat }<=1)
            p.filter { it.repeat }.forEach { r -> assertEquals(!p.first { it.type=="main" && !it.repeat }.candLeft,r.candLeft) }
            assertEquals(0.2,p.first { it.type=="main" }.pi,1e-9);assertEquals(1.0/3,p.first { it.type=="num" }.pi,1e-9)
        }
        assertTrue(Shadow.pick(emptyList(),java.util.Random(1)).isEmpty())
    }

    @Test fun armIsAlwaysAaWithoutACandidateAndSometimesAaWithOne() {
        assertTrue((0 until 100).all { Shadow.arm("aa",java.util.Random(it.toLong()))==Shadow.Arm.AA })
        val r=java.util.Random(11)
        val n=(0 until 2000).count { Shadow.arm("loud015",r)==Shadow.Arm.AA }
        assertTrue(n in 350..650) // about a quarter
    }

    @Test fun numberDrawSkipsUncertainLinesAndKeepsPi() {
        assertEquals(0.05,Shadow.numberPi(9,0.3),1e-9) // 0.3*0.05=0.015 -> floor 0.05
        assertEquals(0.3*0.95,Shadow.numberPi(0,0.3),1e-9)
        val d=Shadow.numberDraw(mapOf(0 to 0,1 to 0,2 to 9),setOf(1),1.0,java.util.Random(3))
        assertTrue(d.none { it.first==1 })
        d.forEach { (line,pi) -> assertEquals(Shadow.numberPi(mapOf(0 to 0,2 to 9).getValue(line),1.0),pi,1e-9) }
    }

    @Test fun configParsesNamesOnlyAndTurnsOffForAnUnknownCandidate() {
        val c=ShadowConfig.parseFile("""{"shadow":{"on":true,"cand":"noise2","min":25},"quick":{"perDay":5,"numC":0.4}}""")
        assertTrue(c.on);assertEquals("noise2",c.cand);assertEquals(25,c.min);assertEquals(5,c.perDay);assertEquals(0.4,c.numC,1e-9)
        assertEquals(2f,c.candidate!!.noiseMul,0f)
        assertFalse(ShadowConfig.parseFile("""{"shadow":{"on":true,"cand":"beam5"}}""").on)
        assertFalse(ShadowConfig.parseFile("""{"shadow":{"on":"true"}}""").on)
        assertEquals(ShadowConfig.DEFAULT_MIN,ShadowConfig.parseFile("""{"shadow":{"on":true,"min":500}}""").min)
        assertEquals(ShadowConfig(),ShadowConfig.parseFile(null))
        val app=RuntimeEnvironment.getApplication() as Context
        val settings=SecureSettings(app)
        ShadowConfig.apply(settings,"""{"shadow":{"on":true,"cand":"loud015"}}""")
        assertEquals("loud015",ShadowConfig.stored(settings.snapshot()).cand)
        assertEquals(PipelineAudioMath.LOUD_SHARE_LOW,ShadowCandidates.of("loud015")!!.loudShare,0f)
    }

    @Test fun countMapsLeftAndRightToTheCandidatesWinAndKeepsLayersApart() {
        val s=JSONObject()
        fun pend(id:String,type:String,candLeft:Boolean,key:String="loud015",repeat:Boolean=false,oneSided:String="")=
            Shadow.sub(s,"pending").put(id,JSONObject().put("type",type).put("key",key).put("candLeft",candLeft).put("repeat",repeat).put("c","c_x").put("oneSided",oneSided).put("pi",0.5))
        pend("p1","main",true);pend("p2","main",false);pend("p3","main",true);pend("p4","num",false);pend("p5","main",true,repeat=true)
        pend("p6","main",false,key="aa",oneSided="cand");pend("n1","nc",false)
        Shadow.sub(s,"pending").getJSONObject("n1").put("pi",0.25)
        assertTrue(Shadow.count(s,"p1",JSONObject().put("choice","left")))   // cand on the left, left chosen: win
        assertTrue(Shadow.count(s,"p2",JSONObject().put("choice","left")))   // cand on the right, left chosen: loss
        assertTrue(Shadow.count(s,"p3",JSONObject().put("choice","same")))
        assertTrue(Shadow.count(s,"p4",JSONObject().put("choice","right")))  // number layer: win
        assertTrue(Shadow.count(s,"p5",JSONObject().put("choice","right")))  // repeat: counted apart
        assertTrue(Shadow.count(s,"p6",JSONObject().put("choice","left")))   // aa, cand side has words, left (cur, empty) chosen: loss = cand invented
        assertTrue(Shadow.count(s,"n1",JSONObject().put("choice","wrong")))
        assertFalse(Shadow.count(s,"p1",JSONObject().put("choice","left")))  // once only
        assertFalse(Shadow.count(s,"zz",JSONObject().put("choice","left")))  // never sent by this phone
        pend("p7","main",true)
        assertFalse(Shadow.count(s,"p7",JSONObject().put("choice","maybe")))  // a broken answer keeps the pair pending
        assertTrue(Shadow.pending(s,"p7")!=null);Shadow.sub(s,"pending").remove("p7")
        val t=s.getJSONObject("tally").getJSONObject("loud015")
        assertEquals(1,t.getJSONObject("main").optLong("win"));assertEquals(1,t.getJSONObject("main").optLong("loss"));assertEquals(1,t.getJSONObject("main").optLong("same"))
        assertEquals(1,t.getJSONObject("num").optLong("win"))
        assertEquals(1,t.getJSONObject("repeat").optLong("loss"))
        assertEquals(1,s.getJSONObject("tally").getJSONObject("aa").getJSONObject("main").getJSONObject("oneSided").optLong("candInvented"))
        assertEquals(1,s.getJSONObject("nc").optLong("wrong"))
        assertEquals(0.25,s.getJSONArray("numbers").getJSONArray(0).getDouble(0),1e-9)
        assertEquals(5,s.getJSONArray("pairs").length()) // p1..p4, p6 (the repeat goes to repeats)
        assertEquals(1,s.getJSONArray("repeats").length())
        assertEquals(0,s.getJSONObject("pending").length())
    }

    @Test fun pendingOlderThanEightDaysGoes() {
        val s=JSONObject();Shadow.sub(s,"pending").put("a",JSONObject().put("atMs",0L)).put("b",JSONObject().put("atMs",Shadow.PENDING_MS))
        Shadow.prune(s,Shadow.PENDING_MS)
        assertFalse(s.getJSONObject("pending").has("a"));assertTrue(s.getJSONObject("pending").has("b"))
        assertEquals(1,s.getJSONObject("counts").optLong("expired"))
    }

    @Test fun nightRunsFromNoonToNoon() {
        // 2026-12-06 23:00 KST and 2026-12-07 05:00 KST are the same night; 2026-12-07 13:00 KST is the next.
        val d23=java.time.ZonedDateTime.of(2026,12,6,23,0,0,0,java.time.ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli()
        assertEquals(Shadow.nightKey(d23),Shadow.nightKey(d23+6*3_600_000L))
        assertFalse(Shadow.nightKey(d23)==Shadow.nightKey(d23+14*3_600_000L))
    }

    @Test fun reviewSweepCountsAQuickAnswerInsteadOfApplyingIt() {
        val app=RuntimeEnvironment.getApplication() as Context
        val settings=SecureSettings(app)
        val now=1_800_000_000_000L
        settings.update { it.put(ReviewConfig.KEY,ReviewConfig(on=true).toJson().toString())
            .put(Review.KEY,JSONObject().put("live",JSONArray().put(JSONObject().put("id","c_q").put("atMs",now-60_000).put("kind","quick"))).toString()) }
        Shadow.update(settings) { s -> Shadow.sub(s,"pending").put("c_q",JSONObject().put("type","main").put("key","aa").put("candLeft",false).put("c","c_1").put("atMs",now)) }
        val files=LinkedHashMap<String,String>()
        val hub=object:ReviewHub {
            var branch=true
            override fun ensureBranch() { branch=true }
            override fun branchExists()=branch
            override fun putBytes(path:String,bytes:ByteArray) { files[path]="x" }
            override fun list(dir:String)=files.keys.filter { it.startsWith("$dir/") }.map { it.removePrefix("$dir/") to "sha" }
            override fun getText(path:String)=files.getValue(path)
            override fun delete(path:String,sha:String) { files.remove(path) }
            override fun deleteBranch() { branch=false;files.clear() }
        }
        files["clips/c_q.bin"]="x"
        // The answer file says "whole" with a task: the phone goes by its own record (quick) and applies nothing.
        files["answers/c_q.json"]=JSONObject().put("id","c_q").put("kind","whole").put("choice","right").put("task",JSONObject().put("itemId","w1").put("status","notPromise")).toString()
        val key=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public
        val applied=ArrayList<Review.Effect>()
        Review.onHeartbeat(app,null,now,hub={ hub },queue={},apply={ applied+=it;true },key={ key })
        assertTrue(applied.isEmpty())
        val t=Shadow.state(settings).getJSONObject("tally").getJSONObject("aa").getJSONObject("main")
        assertEquals(1,t.optLong("win")) // cand (side b) on the right, right chosen
        assertTrue(files.isEmpty())
    }

    @Test fun heartbeatIsNullWhileNeverOn() {
        assertNull(Shadow.heartbeat(JSONObject()))
        val hb=Shadow.heartbeat(JSONObject().put(ShadowConfig.KEY,ShadowConfig(on=true).toJson().toString()))!!
        assertTrue(hb.getBoolean("on"));assertEquals("aa",hb.getString("cand"))
    }

    // ---- the audio parts the shadow relies on ---------------------------------------------------------------------------
    private fun speechy(seconds:Int,quietFrom:Int,quietTo:Int):FloatArray {
        val rate=PipelineAudioMath.TARGET_RATE;val r=java.util.Random(7)
        return FloatArray(seconds*rate) { i -> val t=i/rate;if(t in quietFrom until quietTo) (r.nextFloat()-0.5f)*0.001f else (r.nextFloat()-0.5f)*0.4f }
    }

    @Test fun theDefaultNoiseBoundIsThreeAndPlansCompare() {
        val x=speechy(40,10,25)
        fun plan(noise:Float=PipelineAudioMath.NOISE_MUL,loud:Float=PipelineAudioMath.LOUD_SHARE)=PipelineSpeechPlan(noiseMul=noise,loudShare=loud).also { it.add(0,x,0,x.size) }
        val base=plan();val again=plan()
        assertTrue(base.sameAs(again))
        assertEquals(3f,PipelineAudioMath.NOISE_MUL,0f)
        assertTrue(base.byFloor+base.byNoise+base.byLoud==1)
        assertTrue(base.applies())
    }

    @Test fun assemblerTellsWhichPartsWentIntoEachPiece() {
        val rate=PipelineAudioMath.TARGET_RATE
        val x=speechy(40,10,25)
        val plan=PipelineSpeechPlan().also { it.add(0,x,0,x.size) }
        val got=ArrayList<Pair<List<PipelineSpeechPlan.Part>?,Int>>()
        var parts:List<PipelineSpeechPlan.Part>?=null
        PipelineSpeechAssembler(plan,emit={ _,pcm -> got+=parts to pcm.size },parts={ parts=it }).also { it.raw(0,x,0,x.size);it.finish() }
        assertEquals(1,got.size)
        val (ps,size)=got[0]
        assertEquals(size,ps!!.sumOf { it.to-it.from })
        // The quiet stretch (10 s .. 25 s) is gone: the second part starts after it on the original timeline.
        assertTrue(ps.size>=2 && ps[1].from>=20*rate)
    }

    @Test fun timesKeepTheNumberProbabilities() {
        val segs=listOf(CallTranscript.Segment(0,1000,"철근 3천 개",numberP=4),CallTranscript.Segment(1000,2000,"네"))
        val t=NumberGuard.Times.of(segs,"철근 3천 개\n네")!!
        assertEquals(mapOf(0 to 4),t.numberP)
        assertEquals(mapOf(0 to 4),NumberGuard.Times.parse(t.toJson())!!.numberP)
        assertFalse(NumberGuard.Times(listOf(0L),listOf(1L)).toJson().contains("\"p\""))
    }

    @Test fun numberProbabilityAndNoSpeechWindows() {
        val toks=JSONArray().put(JSONArray().put("철근").put(0.9)).put(JSONArray().put(" 3").put(0.42)).put(JSONArray().put("0").put(0.8)).put(JSONArray().put("개").put(0.1))
        assertEquals(4,kr.callbrief.AndroidWhisperEngine.numberP(toks))
        assertEquals(-1,kr.callbrief.AndroidWhisperEngine.numberP(JSONArray().put(JSONArray().put("네").put(0.1))))
        val segs=listOf(0.7f,0.7f,0.2f,0.9f,-1f,0.9f).map { CallTranscript.Segment(0,1,"x",noSpeech=it) }
        assertEquals(3,kr.callbrief.AndroidWhisperEngine.noSpeechWindows(segs)) // 0.7 run, 0.9, (unknown breaks) 0.9
    }

    // ---- v6.2 extraction disagreements ---------------------------------------------------------------------------------------
    private fun task(op:String,quote:String,due:String?=null,owner:String="them",id:String?=null)=JSONObject().put("op",op).put("taskId",id ?: JSONObject.NULL)
        .put("title","t").put("due",due ?: JSONObject.NULL).put("owner",owner).put("quote",quote)
    private fun an(vararg t:JSONObject,chased:Boolean=false)=JSONObject().put("tasks",JSONArray().apply { t.forEach { put(it) } }).put("chased",chased)

    @Test fun extractRegions() {
        val q1="견적서는 금요일까지 메일로 보내드릴게요";val q2="자재는 다음 주 화요일에 들어가요"
        // Same task, same date and owner, quote cut differently: no disagreement.
        assertTrue(ShadowTasks.regions(an(task("create",q1,"2026-12-11")),an(task("create","견적서는 금요일까지 메일로",  "2026-12-11"))).isEmpty())
        // Different date: one DIFFER; a task only one side made: aOnly / bOnly.
        val r=ShadowTasks.regions(an(task("create",q1,"2026-12-11"),task("create",q2)),an(task("create",q1,"2026-12-12")))
        assertEquals(listOf(ShadowTasks.Kind.DIFFER,ShadowTasks.Kind.A_ONLY),r.map { it.kind })
        assertEquals(ShadowTasks.Kind.B_ONLY,ShadowTasks.regions(an(),an(task("update",q2,id="w3"))).single().kind)
        // An update matches by its task id even with another quote; another op on the same id is a difference.
        assertTrue(ShadowTasks.regions(an(task("update",q1,id="w3")),an(task("update",q2,id="w3"))).isEmpty())
        assertEquals(ShadowTasks.Kind.DIFFER,ShadowTasks.regions(an(task("update",q1,id="w3")),an(task("done_suggested",q2,id="w3"))).single().kind)
        // them vs unknown reads differently; a difference the reviewer cannot see is not asked.
        assertEquals(1,ShadowTasks.regions(an(task("create",q1,owner="them")),an(task("create",q1,owner="unknown"))).size)
        val g=ShadowTasks.regions(an(task("update",q1,id="w3")),an(task("done_suggested",q2,id="w3"))).single()
        assertEquals(q1,g.quote(true));assertEquals(q2,g.quote(false))
        assertEquals(q2,ShadowTasks.regions(an(),an(task("create",q2))).single().quote(true))
        // No quote: not a task the routine may make.
        assertTrue(ShadowTasks.regions(an(task("create","")),an()).isEmpty())
        assertTrue(ShadowTasks.chasedDiffers(an(chased=true),an()))
        assertEquals("",ShadowTasks.describe(null))
        assertTrue(ShadowTasks.describe(ShadowTasks.tasks(an(task("create",q1,owner="me"))).single()).contains("내가 할 일"))
    }

    @Test fun extractConfigOffByDefault() {
        assertFalse(ShadowConfig.parse(JSONObject().put("on",true),JSONObject()).tasks)
        val c=ShadowConfig.parse(JSONObject().put("on",true),JSONObject().put("tasks",true))
        assertTrue(c.tasks)
        assertTrue(ShadowConfig.stored(JSONObject().put(ShadowConfig.KEY,c.toJson().toString())).tasks)
    }

    // ---- v6.4 preparation: the app's speech setting by name, recorded with each transcript --------------------------------------
    @Test fun asrProfileIsRecordedAndReadBack() {
        assertEquals("base",PipelineAudioMath.ASR_PROFILE)
        assertEquals(ShadowCandidates.ORIGINAL,ShadowCandidates.CURRENT)
        assertEquals(ShadowCandidates.ORIGINAL,ShadowCandidates.of("base"))
        assertEquals(ShadowCandidates.CURRENT,ShadowCandidates.of(ShadowCandidates.AA))
        assertNull(ShadowCandidates.profile("nope"))
        val segs=listOf(CallTranscript.Segment(0,1500,"가"),CallTranscript.Segment(2000,3000,"나"))
        val base=NumberGuard.Times.of(segs,"가\n나")!!
        assertFalse("base is not written",base.toJson().contains("\"a\""))
        assertEquals("base",NumberGuard.Times.parse(base.toJson())!!.profile)
        val other=NumberGuard.Times.of(segs,"가\n나","loud015")!!
        assertEquals("loud015",NumberGuard.Times.parse(other.toJson())!!.profile)
    }
}
