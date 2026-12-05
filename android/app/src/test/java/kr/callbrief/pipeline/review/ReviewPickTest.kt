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

    @Test fun flagsTheUnsureOnesStrongestFirstAtMostThree() {
        val c=call("a",1,tasks=listOf(task("견적서는 금요일까지",owner="unknown",id="w2"),task("철근 D13 이 톤",tentative=true),task("네 들어가세요")),
            heard=listOf("단단 이엔씨"),times=NumberGuard.Times(lines.indices.map { it*5000L },lines.indices.map { it*5000L+4000 },mapOf(0 to listOf("1"))))
        val f=ReviewPick.flagged(c)
        assertEquals(listOf(ReviewPick.Kind.OWNER,ReviewPick.Kind.NUMBER,ReviewPick.Kind.NAME),f.map { it.kind })
        assertEquals(listOf(2,1,3),f.map { it.line })
        // A sure item with an exact quote is not asked.
        assertTrue(ReviewPick.flagged(call("b",1,tasks=listOf(task("네 들어가세요")))).isEmpty())
    }

    @Test fun drawsWholeShortCallsFirstThenFlags() {
        val calls=listOf(call("long",3,ms=600_000,tasks=listOf(task("견적서는 금요일까지",owner="unknown"))),
            call("short1",2,ms=90_000,tasks=listOf(task("철근 D13 이 톤",tentative=true))),call("short2",1,ms=120_000))
        val day=ReviewPick.day(calls,emptySet(),total=3,randomCount=1,random=java.util.Random(7))
        assertEquals(1,day.count { it.random })
        val whole=day.first { it.random }
        assertTrue(whole.call.key in setOf("short1","short2"))
        // The call drawn whole is not asked again line by line.
        assertFalse(day.any { !it.random && it.call.key==whole.call.key })
        assertTrue(day.any { it.call.key=="long" && it.kind==ReviewPick.Kind.OWNER })
        // Sent items are not asked twice; nothing left gives nothing.
        val again=ReviewPick.day(calls,day.map { it.key }.toSet()+setOf("short1#whole","short2#whole","short1#1"),3,1,java.util.Random(7))
        assertTrue(again.none { it.key in day.map { d -> d.key } })
    }

    @Test fun randomShareIsAtLeastOneWhileOn() {
        assertEquals(1,ReviewConfig(on=true,perDay=6,randomShare=0.2).randomPerDay)
        assertEquals(2,ReviewConfig(on=true,perDay=10,randomShare=0.2).randomPerDay)
        assertEquals(0,ReviewConfig(on=false).randomPerDay)
        assertEquals(ReviewConfig(),ReviewConfig.parse(JSONObject().put("on","true")).copy(present=false))
        assertTrue(ReviewConfig.parse(JSONObject().put("on",true).put("perDay",99)).let { it.on && it.perDay==20 })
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
        Review.onHeartbeat(app,null,now,hub={ hub },queue={ queued++ },apply={ applied+=it;true },key={ key })
        assertEquals(listOf("w9"),applied.map { it.itemId })
        assertTrue(hub.files.isEmpty())
        assertFalse(hub.branch) // nothing waits: the branch goes
        val s=Review.parse(settings.snapshot().optString(Review.KEY))
        assertEquals(1,s.optLong("answered"));assertEquals(1,s.optLong("expired"));assertEquals(0,Review.live(s).size)
        assertEquals(1,queued)
        val hb=Review.heartbeat(settings.snapshot())!!
        assertEquals(1,hb.optLong("answered"));assertEquals(1,hb.optLong("applied"))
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
