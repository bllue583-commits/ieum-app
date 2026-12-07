package kr.callbrief.pipeline.review

import android.content.Context
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.CallInboxStore
import kr.callbrief.pipeline.NumberGuard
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
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/** v5.3 bundle 4 (design v5.3 10): the sample's record — coins once per call, the queue, expiry, thinning, states, counts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
class ReviewLedgerTest {
    private val day=86_400_000L
    private val now=1_796_000_000_000L // 2026-11-30 KST, a fixed instant
    private val lines=listOf("네 안녕하세요","철근 D13 이 톤 월요일에 넣어 드릴게요","견적서는 금요일까지 보내 주세요","단단 이엔씨 쪽에 물어볼게요","네 들어가세요")
    private val unsure=NumberGuard.Times(lines.indices.map { it*5000L },lines.indices.map { it*5000L+4000 },mapOf(0 to listOf("1")))
    private fun task(quote:String,owner:String="me",tentative:Boolean=false)=ReviewPick.Task("w","제목",owner,quote,tentative,emptyList(),false)
    private fun short(key:String,at:Long)=ReviewPick.Call(key,at,90_000,lines,null,listOf(task("견적서는 금요일까지",owner="unknown")),emptyList())
    private fun long(key:String,at:Long)=ReviewPick.Call(key,at,600_000,lines,unsure,listOf(task("견적서는 금요일까지",owner="unknown"),task("철근 D13 이 톤",tentative=true)),emptyList())
    private fun st(s:JSONObject)=ReviewLedger.items(s).map { it.optString("st") }

    @Test fun eachCallGetsItsCoinsOnceAndTheDayIsCounted() {
        val s=ReviewLedger.fresh()
        val calls=listOf(short("a",now-3_600_000),long("b",now-7_200_000),long("old",now-4*day))
        val drawn=ReviewLedger.throwCoins(s,calls,now,1.0,1.0,java.util.Random(1))
        assertEquals(listOf("a#whole","b#2","b#1","b#0"),drawn.map { it.key })
        assertEquals(listOf("queued","queued","queued","queued"),st(s))
        val e=ReviewLedger.items(s)[1]
        assertEquals(ReviewLedger.hash("b#2"),e.getString("h"));assertEquals(ReviewLedger.hash("b"),e.getString("c"))
        assertEquals("flag",e.getString("kind"));assertEquals("owner",e.getString("r"));assertEquals(1.0,e.getDouble("pi"),0.0)
        assertEquals(20261130,e.getInt("day"));assertEquals(2,e.getInt("line"))
        // Again, an hour later: nothing new (the mark), whatever the coins would say now.
        assertTrue(ReviewLedger.throwCoins(s,calls,now+3_600_000,1.0,1.0,java.util.Random(2)).isEmpty())
        assertEquals(4,ReviewLedger.items(s).size)
        val hb=ReviewLedger.heartbeat(s)
        assertEquals(2,hb.getInt("metaV"))
        val pop=hb.getJSONObject("pop")
        assertEquals(20261130,pop.getInt("day"));assertEquals(2,pop.getInt("eligible"));assertEquals(2,pop.getInt("thrown"));assertEquals(1,pop.getInt("late"))
        assertEquals(1,hb.getJSONObject("k").getJSONObject("whole").getInt("selected"));assertEquals(3,hb.getJSONObject("k").getJSONObject("flag").getInt("selected"))
        assertEquals(4,hb.getInt("queued"));assertEquals(2,hb.getInt("thrown"))
        // No hash list in the heartbeat.
        assertFalse(hb.toString().contains(ReviewLedger.hash("a")))
        // A coin that comes up empty is still a throw: the call is counted and never thrown on again.
        val t=ReviewLedger.fresh()
        assertTrue(ReviewLedger.throwCoins(t,listOf(short("c",now)),now,0.0,0.0,java.util.Random(1)).isEmpty())
        assertTrue(ReviewLedger.throwCoins(t,listOf(short("c",now)),now,1.0,1.0,java.util.Random(1)).isEmpty())
        assertEquals(1,ReviewLedger.heartbeat(t).getJSONObject("pop").getInt("thrown"))
    }

    @Test fun waitingItemsExpireWithTheirReason() {
        val s=ReviewLedger.fresh()
        ReviewLedger.throwCoins(s,listOf(short("a",now),long("b",now-2*day)),now,1.0,1.0,java.util.Random(1))
        // b's words are gone (not in the population any more); a is still there.
        assertEquals(3,ReviewLedger.expire(s,setOf(ReviewLedger.hash("a")),now+3_600_000))
        assertEquals(listOf("queued","expired","expired","expired"),st(s))
        assertEquals("textGone",ReviewLedger.items(s)[1].getString("why"))
        // A week after the call: age, even with the words there.
        assertEquals(1,ReviewLedger.expire(s,setOf(ReviewLedger.hash("a")),now+7*day))
        assertEquals("age",ReviewLedger.items(s)[0].getString("why"))
        assertEquals(1,ReviewLedger.heartbeat(s).getJSONObject("k").getJSONObject("whole").getInt("expired"))
    }

    @Test fun thinningKeepsTheDaysShareAtRandomAndWritesTheShareIntoPi() {
        val s=ReviewLedger.fresh()
        ReviewLedger.throwCoins(s,listOf(long("b",now-2*day),long("c",now-day)),now,0.05,1.0,java.util.Random(1))
        ReviewLedger.throwCoins(s,listOf(short("a",now)),now,1.0,1.0,java.util.Random(1))
        assertEquals(7,ReviewLedger.queued(s).size) // 1 whole + 6 flagged lines
        val q=ReviewLedger.thin(s,3,now,java.util.Random(4))
        assertEquals(3,q.size);assertEquals("whole",q[0].getString("kind"));assertEquals(1.0,q[0].getDouble("pi"),0.0)
        // Two of six flagged lines, each pi × 2/6.
        assertTrue(q.drop(1).all { Math.abs(it.getDouble("pi")-1.0/3)<1e-12 })
        assertEquals(4,st(s).count { it=="thinned" });assertEquals(3,ReviewLedger.queued(s).size)
        // Within the share: nothing more is thinned and pi stays.
        assertEquals(3,ReviewLedger.thin(s,3,now,java.util.Random(5)).size);assertEquals(4,st(s).count { it=="thinned" })
        assertEquals(4,ReviewLedger.heartbeat(s).getJSONObject("pop").getInt("thinned"))
    }

    @Test fun statesMoveOnlyForward() {
        val s=ReviewLedger.fresh()
        ReviewLedger.throwCoins(s,listOf(long("b",now)),now,0.0,1.0,java.util.Random(1))
        val (h1,h2,h3)=ReviewLedger.items(s).map { it.getString("h") }
        ReviewLedger.answered(s,h1,now) // not sent yet: nothing
        ReviewLedger.sent(s,h1,now);ReviewLedger.sent(s,h2,now);ReviewLedger.clipFail(s,h3,now,"REVIEW_NO_TIMES")
        ReviewLedger.answered(s,h1,now+day);ReviewLedger.noAnswer(s,h2,now+7*day);ReviewLedger.sent(s,h3,now)
        assertEquals(listOf("answered","expired","clipFail"),st(s))
        assertEquals("noAnswer",ReviewLedger.items(s)[1].getString("why"));assertEquals("REVIEW_NO_TIMES",ReviewLedger.items(s)[2].getString("why"))
        ReviewLedger.skip(s,now,"skipUnplugged")
        val k=ReviewLedger.heartbeat(s).getJSONObject("k").getJSONObject("flag")
        assertEquals(listOf(3,2,1,1,1),listOf("selected","sent","answered","expired","clipFail").map { k.getInt(it) })
        assertEquals(1,ReviewLedger.heartbeat(s).getInt("skipUnplugged"))
    }

    @Test fun aNewDayMovesTheCountsAndOldRecordsGo() {
        val s=ReviewLedger.fresh()
        ReviewLedger.throwCoins(s,listOf(short("a",now)),now,1.0,1.0,java.util.Random(1))
        ReviewLedger.throwCoins(s,listOf(short("b",now+day)),now+day,1.0,1.0,java.util.Random(1))
        val hb=ReviewLedger.heartbeat(s)
        assertEquals(1,hb.getJSONObject("pop1").getInt("eligible"));assertEquals(20261130,hb.getJSONObject("pop1").getInt("day"))
        assertEquals(1,hb.getJSONObject("pop").getInt("thrown"));assertEquals(20261201,hb.getJSONObject("pop").getInt("day"))
        ReviewLedger.sent(s,ReviewLedger.hash("a#whole"),now+day)
        ReviewLedger.prune(s,now+40*day)
        assertEquals(2,ReviewLedger.items(s).size) // a sent 39 days ago stays; b still queued
        ReviewLedger.prune(s,now+47*day)
        assertEquals(listOf("queued"),st(s))
        assertEquals(0,s.getJSONObject("thrown").length())
    }

    @Test fun thePublishedLedgerHoldsHashesAndNumbersOnly() {
        val s=ReviewLedger.fresh()
        ReviewLedger.throwCoins(s,listOf(long("b",now)),now,0.0,1.0,java.util.Random(1))
        val p=ReviewLedger.published(s,now)
        assertEquals("ieum.review.ledger.v1",p.getString("schema"))
        val e=p.getJSONArray("items").getJSONObject(0)
        assertEquals(setOf("h","c","kind","r","pi","st","why","day"),e.keys().asSequence().toSet())
        for(l in lines) assertFalse(p.toString().contains(l.take(4)))
        assertEquals(ReviewLedger.signature(s),ReviewLedger.signature(JSONObject(s.toString())))
        val sig=ReviewLedger.signature(s);ReviewLedger.sent(s,e.getString("h"),now);assertFalse(sig==ReviewLedger.signature(s))
    }

    @Test fun theFileSurvivesAndAnUnreadableOneStartsFresh() {
        val dir=Files.createTempDirectory("ledger").toFile()
        assertNull(ReviewFiles.read(dir))
        ReviewFiles.edit(dir) { s -> ReviewLedger.throwCoins(s,listOf(short("a",now)),now,1.0,1.0,java.util.Random(1)) }
        assertEquals(1,ReviewLedger.queued(ReviewFiles.read(dir)!!).size)
        File(dir,ReviewFiles.NAME).writeText("{oops")
        assertEquals(0,ReviewLedger.items(ReviewFiles.read(dir)!!).size)
        assertFalse(File(dir,ReviewFiles.NAME+".tmp").exists())
    }

    private class Store:CallInboxStore {
        val replaced=ArrayList<Pair<String,String>>()
        override fun put(path:String,json:String) {}
        override fun replace(path:String,json:String) { replaced+=path to json }
        override fun list(dir:String):List<Pair<String,String>> = emptyList()
        override fun get(path:String):String = error("INBOX_HTTP_404")
        override fun delete(path:String,sha:String) {}
    }
    private class Hub:ReviewHub {
        val files=LinkedHashMap<String,String>();var branch=true
        override fun ensureBranch() { branch=true }
        override fun branchExists()=branch
        override fun putBytes(path:String,bytes:ByteArray) { files[path]="x" }
        override fun list(dir:String)=files.keys.filter { it.startsWith("$dir/") }.map { it.removePrefix("$dir/") to "sha" }
        override fun getText(path:String)=files.getValue(path)
        override fun delete(path:String,sha:String) { files.remove(path) }
        override fun deleteBranch() { branch=false;files.clear() }
    }

    /** The hourly sweep throws the coins, marks answers and unanswered clips in the ledger, and uploads the ledger only when
     * it changed; the heartbeat shows the counts. */
    @Test fun theHourlySweepKeepsTheLedger() {
        val app=RuntimeEnvironment.getApplication() as Context
        val settings=SecureSettings(app)
        val dir=Files.createTempDirectory("sweep").toFile()
        val ha=ReviewLedger.hash("a#whole")
        settings.update { it.put(ReviewConfig.KEY,ReviewConfig(on=true,wholeW=0.2,flagQ=0.5).toJson().toString())
            .put(Review.KEY,JSONObject().put("live",JSONArray().put(JSONObject().put("id","c_a").put("atMs",now-3_600_000).put("h",ha))).toString()) }
        // The clip for a was sent before; its answer is on the branch now.
        ReviewFiles.edit(dir) { s -> ReviewLedger.throwCoins(s,listOf(short("a",now-day)),now-day,1.0,1.0,java.util.Random(1));ReviewLedger.sent(s,ha,now-day) }
        val hub=Hub();hub.files["clips/c_a.bin"]="x";hub.files["answers/c_a.json"]=JSONObject().put("id","c_a").toString()
        val key=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public
        val store=Store()
        val pop=listOf(short("a",now-day),long("b",now-3_600_000))
        Review.onHeartbeat(app,store,now,hub={ hub },queue={ },apply={ true },key={ key },population={ pop },dir=dir,random=java.util.Random(3))
        val s=ReviewFiles.read(dir)!!
        assertEquals("answered",ReviewLedger.items(s).first { it.getString("h")==ha }.getString("st"))
        assertTrue(s.getJSONObject("thrown").has(ReviewLedger.hash("b")))
        val up=store.replaced.filter { it.first==ReviewLedger.PATH }
        assertEquals(1,up.size);assertEquals("ieum.review.ledger.v1",JSONObject(up[0].second).getString("schema"))
        // status/review.json keeps its own shape (the 05:05 routine reads it).
        assertEquals(setOf("on","pending","oldestH","atMs"),JSONObject(store.replaced.last { it.first==Review.STATUS_PATH }.second).keys().asSequence().toSet())
        // Unchanged an hour later: nothing uploaded again.
        Review.onHeartbeat(app,store,now+3_600_000,hub={ hub },queue={ },apply={ true },key={ key },population={ pop },dir=dir,random=java.util.Random(3))
        assertEquals(1,store.replaced.count { it.first==ReviewLedger.PATH })
        val hb=Review.heartbeat(settings.snapshot(),ReviewFiles.read(dir))!!
        assertEquals(2,hb.getInt("metaV"));assertEquals(0.5,hb.getDouble("flagQ"),0.0)
        assertEquals(1,hb.getJSONObject("k").getJSONObject("whole").getInt("answered"))
        assertEquals(1,hb.getJSONObject("pop").getInt("eligible"));assertEquals(1,hb.getJSONObject("pop").getInt("thrown"))
        assertTrue(hb.isNull("lastCode"))
    }
}
