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
        // B4: the chance at the draw stays beside it.
        assertTrue(q.drop(1).all { it.getDouble("pi0")==1.0 })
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
        assertEquals(setOf("h","c","kind","r","pi0","pi","st","why","day"),e.keys().asSequence().toSet())
        for(l in lines) assertFalse(p.toString().contains(l.take(4)))
        assertEquals(ReviewLedger.signature(s,now),ReviewLedger.signature(JSONObject(s.toString()),now))
        val sig=ReviewLedger.signature(s,now);ReviewLedger.sent(s,e.getString("h"),now);assertFalse(sig==ReviewLedger.signature(s,now))
        // B5: what ended more than 14 days ago leaves the published file (open items stay), and at most PUBLISH_MAX.
        val h0=e.getString("h");ReviewLedger.answered(s,h0,now)
        assertEquals(3,ReviewLedger.published(s,now+13*day).getJSONArray("items").length())
        assertEquals(2,ReviewLedger.published(s,now+15*day).getJSONArray("items").length())
        val many=ReviewLedger.fresh()
        ReviewLedger.throwCoins(many,(0 until 250).map { long("m$it",now) },now,0.0,1.0,java.util.Random(1))
        // All open: every one is published (G2), the cap is for closed ones.
        assertEquals(750,ReviewLedger.published(many,now).getJSONArray("items").length())
    }

    @Test fun theFileSurvivesAndAnUnreadableOneStartsFresh() {
        val dir=Files.createTempDirectory("ledger").toFile()
        assertNull(ReviewFiles.read(dir))
        ReviewFiles.edit(dir) { s -> ReviewLedger.throwCoins(s,listOf(short("a",now)),now,1.0,1.0,java.util.Random(1)) }
        assertEquals(1,ReviewLedger.queued(ReviewFiles.read(dir)!!).size)
        File(dir,ReviewFiles.NAME).writeText("{oops")
        assertEquals(0,ReviewLedger.items(ReviewFiles.read(dir)!!).size)
        assertFalse(File(dir,ReviewFiles.NAME+".tmp").exists())
        // B2: the next edit keeps the unreadable file aside and counts the reset; the heartbeat shows it.
        ReviewFiles.edit(dir) { }
        assertEquals("{oops",File(dir,ReviewFiles.NAME+".bad").readText())
        assertEquals(1,ReviewLedger.heartbeat(ReviewFiles.read(dir)).getInt("ledgerReset"))
        assertFalse(ReviewFiles.read(dir)!!.has("seeded")) // so the next sweep marks what is there instead of throwing on it
        File(dir,ReviewFiles.NAME).writeText("{\"v\":7}")
        ReviewFiles.edit(dir) { }
        assertEquals(1,ReviewLedger.heartbeat(ReviewFiles.read(dir)).getInt("ledgerReset"))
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
        ReviewFiles.edit(dir) { s -> s.put("seeded",now-2*day);ReviewLedger.throwCoins(s,listOf(short("a",now-day)),now-day,1.0,1.0,java.util.Random(1));ReviewLedger.sent(s,ha,now-day) }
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

    private fun onAt(app:Context,live:JSONArray=JSONArray(),extra:(JSONObject)->Unit={ }) { SecureSettings(app).update { it.put(ReviewConfig.KEY,ReviewConfig(on=true,wholeW=0.2,flagQ=0.5).toJson().toString())
        .put(Review.KEY,JSONObject().put("live",live).also(extra).toString()) } }
    private val key by lazy { KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public }

    /** B1: the first v5.3 sweep after v5.2 (its `sent` list, live clips without h) throws no coins; the calls there are
     * marked `pre`, so nothing v5.2 sent can be drawn again. Only calls that come later get coins. */
    @Test fun theFirstSweepAfterV52MarksWhatIsThereAndDrawsNothing() {
        val app=RuntimeEnvironment.getApplication() as Context
        val dir=Files.createTempDirectory("seed").toFile()
        onAt(app,JSONArray().put(JSONObject().put("id","c_old").put("atMs",now-3_600_000).put("kind","whole"))) {
            it.put("sent",JSONArray().put("a#whole").put("b#2")) }
        val hub=Hub();hub.files["clips/c_old.bin"]="x";hub.files["answers/c_old.json"]=JSONObject().put("id","c_old").toString()
        val store=Store()
        val pop=listOf(short("a",now-day),long("b",now-3_600_000))
        Review.onHeartbeat(app,store,now,hub={ hub },queue={ },apply={ true },key={ key },population={ pop },dir=dir,random=java.util.Random(3),stamp={ null })
        val s=ReviewFiles.read(dir)!!
        assertTrue(s.has("seeded"));assertEquals(0,ReviewLedger.items(s).size)
        val hb=ReviewLedger.heartbeat(s)
        assertEquals(2,hb.getInt("pre"));assertEquals(0,hb.getInt("thrown"));assertEquals(2,hb.getJSONObject("pop").getInt("pre"))
        // The v5.2 answer was handled (no h: nothing for the ledger) and v5.2's sent list is gone from the settings.
        assertFalse(hub.files.containsKey("answers/c_old.json"))
        assertFalse(JSONObject(SecureSettings(app).snapshot().getString(Review.KEY)).has("sent"))
        // An hour later, with a new call: only the new one gets coins.
        Review.onHeartbeat(app,store,now+3_600_000,hub={ hub },queue={ },apply={ true },key={ key },population={ pop+short("c",now) },dir=dir,
            random=java.util.Random(3),stamp={ null })
        val t=ReviewFiles.read(dir)!!
        assertEquals(1,ReviewLedger.heartbeat(t).getInt("thrown"))
        assertTrue(ReviewLedger.items(t).all { it.getString("c")==ReviewLedger.hash("c") })
    }

    /** B6: when the stamp says nothing changed, the population is not read; waiting items still expire by age. */
    @Test fun anUnchangedStampSkipsThePopulation() {
        val app=RuntimeEnvironment.getApplication() as Context
        val dir=Files.createTempDirectory("stamp").toFile()
        onAt(app)
        var reads=0
        val pop={ reads++;listOf(short("z",now-day)) }
        // z was drawn whole before; it is still in the population, so it waits.
        ReviewFiles.edit(dir) { s -> s.put("seeded",now-2*day);ReviewLedger.throwCoins(s,listOf(short("z",now-day)),now-day,1.0,1.0,java.util.Random(1)) }
        Review.onHeartbeat(app,Store(),now,hub={ Hub() },queue={ },apply={ true },key={ key },population=pop,dir=dir,random=java.util.Random(3),stamp={ "1:5:0" })
        assertEquals(1,reads)
        Review.onHeartbeat(app,Store(),now+3_600_000,hub={ Hub() },queue={ },apply={ true },key={ key },population=pop,dir=dir,random=java.util.Random(3),stamp={ "1:5:0" })
        assertEquals(1,reads)
        Review.onHeartbeat(app,Store(),now+2*3_600_000,hub={ Hub() },queue={ },apply={ true },key={ key },population=pop,dir=dir,random=java.util.Random(3),stamp={ "2:9:0" })
        assertEquals(2,reads)
        assertEquals(1,ReviewLedger.queued(ReviewFiles.read(dir)!!).size)
        // A skipped hour still ends what is too old: z expires by age a week after the call, with no read.
        Review.onHeartbeat(app,Store(),now+7*day,hub={ Hub() },queue={ },apply={ true },key={ key },population=pop,dir=dir,random=java.util.Random(3),stamp={ "2:9:0" })
        assertEquals(2,reads)
        assertEquals(listOf("expired"),st(ReviewFiles.read(dir)!!))
        assertEquals("age",ReviewLedger.items(ReviewFiles.read(dir)!!)[0].getString("why"))
    }

    /** B3: turned off, what was waiting or out ends as expired (off). */
    @Test fun turningOffClosesTheOpenItems() {
        val app=RuntimeEnvironment.getApplication() as Context
        val dir=Files.createTempDirectory("off").toFile()
        ReviewFiles.edit(dir) { s -> s.put("seeded",now-day)
            ReviewLedger.throwCoins(s,listOf(long("b",now)),now,0.0,1.0,java.util.Random(1))
            ReviewLedger.sent(s,ReviewLedger.items(s)[0].getString("h"),now) }
        SecureSettings(app).update { it.put(ReviewConfig.KEY,ReviewConfig(on=false).toJson().toString()).put(Review.KEY,JSONObject().put("live",JSONArray()).toString()) }
        val store=Store()
        Review.onHeartbeat(app,store,now+day,hub={ Hub() },queue={ error("not while off") },key={ key },dir=dir)
        val s=ReviewFiles.read(dir)!!
        // The published ledger follows once (no sweep runs while off).
        val up=store.replaced.filter { it.first==ReviewLedger.PATH }
        assertEquals(1,up.size)
        val items=JSONObject(up[0].second).getJSONArray("items")
        assertTrue((0 until items.length()).all { items.getJSONObject(it).getString("why")=="off" })
        assertEquals(listOf("expired","expired","expired"),st(s))
        assertTrue(ReviewLedger.items(s).all { it.getString("why")=="off" })
        assertEquals(1,ReviewLedger.heartbeat(s).getJSONObject("k").getJSONObject("flag").getInt("sent"))
    }

    /** M1 (12/8 second review): a send run's start. Recovered uploads use the day's room; with none left nothing is sent
     * (thinning keeps everything at a share of 0, so it is never asked). The count is today's, tEnd the upload's (G1). */
    @Test fun aRecoveredUploadTakesItsRoomAndNothingMoreGoes() {
        val s=ReviewLedger.fresh()
        ReviewLedger.throwCoins(s,listOf(long("b",now-day),long("c",now-day)),now-day,0.0,1.0,java.util.Random(1))
        val today=now+3_600_000
        ReviewLedger.throwCoins(s,listOf(short("t",today)),today,0.0,0.0,java.util.Random(1)) // today's population: one throw
        val hs=ReviewLedger.queued(s).map { it.getString("h") }
        assertEquals(6,hs.size)
        val avail=setOf(ReviewLedger.hash("b"),ReviewLedger.hash("c"))
        // Two clips are up already; the day's room is 2: both recovered, nothing else goes, nothing is thinned.
        val (back,q)=ReviewLedger.prepare(s,mapOf(hs[0] to now-day+60_000,hs[1] to now-day+60_000),avail,2,today,java.util.Random(4))
        assertEquals(listOf("flag","flag"),back);assertTrue(q.isEmpty())
        assertEquals(4,ReviewLedger.queued(s).size);assertEquals(0,st(s).count { it=="thinned" })
        val e=ReviewLedger.items(s).first { it.getString("h")==hs[0] }
        assertEquals("sent",e.getString("st"));assertEquals(now-day+60_000,e.getLong("tEnd"))
        // G1: counted today; today's population (eligible, thrown) is still there.
        val pop=ReviewLedger.heartbeat(s).getJSONObject("pop")
        assertEquals(ReviewLedger.dayOf(today),pop.getInt("day"));assertEquals(2,pop.getInt("sent"));assertEquals(1,pop.getInt("thrown"))
        // Room 3 with one recovered: two go, the rest thinned.
        val (back2,q2)=ReviewLedger.prepare(s,mapOf(hs[2] to today),avail,3,today,java.util.Random(4))
        assertEquals(1,back2.size);assertEquals(2,q2.size);assertEquals(1,st(s).count { it=="thinned" })
        // An earlier time (within a day) never moves the day back.
        ReviewLedger.pop(s,today-12*3_600_000L);assertEquals(ReviewLedger.dayOf(today),ReviewLedger.heartbeat(s).getJSONObject("pop").getInt("day"))
    }

    /** 12/10 review 5: more recovered than the room (room below 0) and nothing recovered. */
    @Test fun prepareWithNegativeRoomOrNothingRecovered() {
        val s=ReviewLedger.fresh()
        ReviewLedger.throwCoins(s,listOf(long("b",now),long("c",now)),now,0.0,1.0,java.util.Random(1))
        val hs=ReviewLedger.queued(s).map { it.getString("h") }
        val avail=setOf(ReviewLedger.hash("b"),ReviewLedger.hash("c"))
        // Three clips up, room 1: all three recovered (they are up whatever the room), nothing else goes, nothing thinned.
        val (back,q)=ReviewLedger.prepare(s,hs.take(3).associateWith { now },avail,1,now,java.util.Random(2))
        assertEquals(3,back.size);assertTrue(q.isEmpty())
        assertEquals(0,st(s).count { it=="thinned" });assertEquals(hs.size-3,ReviewLedger.queued(s).size)
        // Nothing up, room 1: one goes, the rest thinned; nothing recovered.
        val (back2,q2)=ReviewLedger.prepare(s,emptyMap(),avail,1,now,java.util.Random(2))
        assertTrue(back2.isEmpty());assertEquals(1,q2.size);assertEquals(hs.size-4,st(s).count { it=="thinned" })
    }

    /** 12/10 review 1: a day stamped far ahead (the clock once ran into the future) comes back to today; its counts stay. */
    @Test fun aPopDayFromTheFutureComesBackToToday() {
        val s=ReviewLedger.fresh()
        ReviewLedger.skip(s,now+10*day,"skipBusy")
        assertEquals(ReviewLedger.dayOf(now+10*day),ReviewLedger.heartbeat(s).getJSONObject("pop").getInt("day"))
        ReviewLedger.skip(s,now,"skipBusy")
        val pop=ReviewLedger.heartbeat(s).getJSONObject("pop")
        assertEquals(ReviewLedger.dayOf(now),pop.getInt("day"));assertEquals(2,pop.getInt("skipBusy"))
        // Tomorrow (a day ahead at most, a run that began before midnight) is left alone.
        val t=ReviewLedger.fresh();ReviewLedger.skip(t,now+day,"skipBusy");ReviewLedger.skip(t,now,"skipBusy")
        assertEquals(ReviewLedger.dayOf(now+day),ReviewLedger.heartbeat(t).getJSONObject("pop").getInt("day"))
    }

    /** G2: the cap never cuts an open item; G3: turning off clears the seed; G4: the published file says seeded and resets. */
    @Test fun openItemsAlwaysPublishAndOffClearsTheSeed() {
        val s=ReviewLedger.fresh().put("seeded",now)
        ReviewLedger.throwCoins(s,(0 until 250).map { long("m$it",now) },now,0.0,1.0,java.util.Random(1))
        val all=ReviewLedger.items(s)
        all.drop(10).forEach { ReviewLedger.sent(s,it.getString("h"),now);ReviewLedger.answered(s,it.getString("h"),now) }
        val p=ReviewLedger.published(s,now)
        val hs=(0 until p.getJSONArray("items").length()).map { p.getJSONArray("items").getJSONObject(it).getString("h") }.toSet()
        assertEquals(ReviewLedger.PUBLISH_MAX,hs.size)
        assertTrue(all.take(10).all { it.getString("h") in hs }) // the oldest ten, still queued, are in
        assertEquals(now,p.getLong("seeded"));assertEquals(0,p.getInt("ledgerReset"))
        ReviewLedger.off(s,now)
        assertFalse(s.has("seeded"))
        assertEquals(0L,ReviewLedger.published(s,now).getLong("seeded"))
    }
}

