package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.DbFormat
import kr.callbrief.DbLimit
import kr.callbrief.DbRetire
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.callbrief.pipeline.report.KakaoReport
import kr.callbrief.pipeline.report.Weather
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File

/** v6.1: every switch of app/config.json comes in through [RemoteConfig]; what the removed parts left behind goes once and takes
 * no switch with it. Generated values only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RemoteConfigTest:ProtectedTextHostTestBase() {
    private lateinit var app:Context
    @Before fun setup() { app=RuntimeEnvironment.getApplication();reset() }
    @After fun done()=reset()
    /** What a switch puts in force for the process goes back to the defaults. */
    private fun reset() { TranscriptionPower.resetBudgetForHost();DbFormat.load(null);DbLimit.load(null);UpdateSig.keyHook=null
        File(app.noBackupFilesDir,UpdateSig.MARK_FILE).delete() }

    private class Inbox(private val answer:()->String):CallInboxStore {
        val read=ArrayList<String>()
        override fun put(path:String,json:String) {}
        override fun replace(path:String,json:String) {}
        override fun list(dir:String):List<Pair<String,String>> = emptyList()
        override fun get(path:String):String { read+=path;return answer() }
        override fun delete(path:String,sha:String) {}
    }
    private fun read(text:String)=RemoteConfig.onHeartbeat(app,Inbox { text })
    private fun s()=SecureSettings(app).snapshot()
    /** [text] read, then [other]: [key] holds [want], then [then]. */
    private fun switch(key:String,text:String,want:Any,other:String,then:Any) {
        read(text);assertEquals(key,want.toString(),s().opt(key).toString())
        read(other);assertEquals(key,then.toString(),s().opt(key).toString())
    }

    @Test fun oneFileIsReadOnce() { val box=Inbox { "{}" };RemoteConfig.onHeartbeat(app,box);assertEquals(listOf("app/config.json"),box.read) }
    @Test fun dbFormat()=switch(DbFormat.KEY,"""{"db":{"format":2}}""",2,"""{"db":{"format":1}}""",1)
    @Test fun dbLimit()=switch(DbLimit.KEY,"""{"db":{"limitMiB":24}}""",24,"""{"db":{"limitMiB":16}}""",16)
    @Test fun dbRetireDays()=switch(DbRetire.DAYS_KEY,"""{"db":{"retireDays":90}}""",90,"""{"db":{"retireDays":0}}""",0)
    @Test fun dbRequestKeepDays()=switch(DbRetire.KEEP_KEY,"""{"db":{"requestKeepDays":3}}""",3,"""{"db":{"requestKeepDays":14}}""",14)
    @Test fun tasksAutoClose()=switch(AutoClose.SWITCH,"""{"tasks":{"autoClose":"on"}}""","on","""{"tasks":{"autoClose":"off"}}""","off")
    @Test fun tasksRules() {
        read("""{"tasks":{"rules":["r1","r3"],"quietDays":14,"pastDays":3}}""")
        val o=JSONObject(s().optString(AutoHide.RULES));assertEquals(14,o.getInt("quietDays"));assertEquals(3,o.getInt("pastDays"));assertTrue(o.toString().contains("r3"))
        read("""{"tasks":{"rules":[]}}""");assertFalse(s().optString(AutoHide.RULES).contains("r3"))
    }
    @Test fun tasksSkipNow() {
        switch(NowJobs.SWITCH,"""{"tasks":{"skipNow":"off"}}""","off","""{"tasks":{"skipNow":"count"}}""","count")
        read("""{"tasks":{"skipNow":"on"}}""");assertEquals("gone in v6.8","count",s().optString(NowJobs.SWITCH))
    }
    @Test fun remind() {
        assertEquals(Remind.COUNT,Remind.mode(s()));assertEquals(60,Remind.leadMin(s()))
        read("""{"remind":{"mode":"on","leadMin":30}}""");assertEquals(Remind.ON,Remind.mode(s()));assertEquals(30,Remind.leadMin(s()))
        read("""{"remind":{"mode":"off"}}""");assertEquals(Remind.OFF,Remind.mode(s()));assertEquals("the other part stays",30,Remind.leadMin(s()))
        read("""{"remind":{"mode":"loud","leadMin":45}}""");assertEquals(Remind.OFF,Remind.mode(s()));assertEquals(30,Remind.leadMin(s()))
        read("{}");assertEquals(Remind.OFF,Remind.mode(s()))
    }
    @Test fun powerBudgetMin()=switch(PipelineSettingsKeys.POWER_BUDGET_MIN,"""{"power":{"budgetMin":40}}""",40,"""{"power":{"budgetMin":30}}""",30)
    @Test fun powerBudgetPct()=switch(PipelineSettingsKeys.POWER_BUDGET_PCT,"""{"power":{"budgetPct":10}}""",10,"""{"power":{"budgetPct":7}}""",7)
    @Test fun powerNightMin()=switch(PipelineSettingsKeys.POWER_NIGHT_MIN,"""{"power":{"nightMin":150}}""",150,"""{"power":{"nightMin":0}}""",0)
    @Test fun kakaoWebMax()=switch(KakaoReport.WEB_MAX_KEY,"""{"kakao":{"webMax":5900}}""",5900,"""{"kakao":{"webMax":3000}}""",3000)
    @Test fun kakaoClient() {
        val key=kr.callbrief.pipeline.report.ClientDraft.SWITCH
        switch(key,"""{"kakao":{"webMax":5900,"client":"off"}}""","off","""{"kakao":{"client":"guide"}}""","guide")
        // Back to the default when the key goes, or holds something else.
        read("""{"kakao":{"webMax":5900}}""");assertFalse(s().has(key));assertEquals("on",kr.callbrief.pipeline.report.ClientDraft.mode(s()))
        read("""{"kakao":{"client":"off"}}""");read("""{"kakao":{"client":false}}""");assertFalse(s().has(key))
    }
    @Test fun site() {
        read("""{"site":{"lat":37.4,"lon":126.6,"label":"현장"}}""");assertEquals(37.4,Weather.siteIn(s()).lat,1e-9)
        read("{}");assertFalse(s().has(Weather.SITE_KEY))
    }
    @Test fun updateEnforceWaitsHereToo() {
        val pair=java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        UpdateSig.keyHook={ java.util.Base64.getEncoder().encodeToString(pair.public.encoded) }
        read("""{"update":{"enforce":true}}""")
        assertFalse("no good envelope yet",UpdateSig.enforced(app));assertEquals(1L,JSONObject(s().optString(UpdateSig.KEY,"{}")).optLong("enforceWait"))
    }
    @Test fun noFileAnErrorOrABrokenFileLeaveEverySwitch() {
        read("""{"db":{"format":1,"limitMiB":24},"power":{"budgetMin":40},"kakao":{"webMax":5900},"site":{"lat":37.4,"lon":126.6},"tasks":{"autoClose":"off"}}""")
        val before=s().toString()
        RemoteConfig.onHeartbeat(app,Inbox { throw ClaudeCallException("INBOX_HTTP_404") });assertEquals(before,s().toString())
        RemoteConfig.onHeartbeat(app,Inbox { throw java.io.IOException("offline") });assertEquals(before,s().toString())
        for(bad in listOf("","{oops","[]")) { read(bad);assertEquals(bad,before,s().toString()) }
    }

    // ---- what the removed parts left ----
    // Written out here, not taken from OldParts: a name lost or mistyped there would clean nothing and still say it is done.
    private val works=listOf("ieum.bench","ieum.bench.samples","golden-measure","ieum.review.clips")
    private val keys6=listOf("benchConfig","benchState","samplesState","golden","reviewConfig","reviewState")
    private val files=listOf("bench-models","bench-samples-tmp","review-whole.wav","review-ledger.json","review-ledger.json.bad","review-ledger.json.tmp","golden")
    private fun leave() {
        val d=app.noBackupFilesDir
        files.forEach { n -> if(n.contains('.')) File(d,n).writeText("x") else File(d,n).apply { mkdirs() }.resolve("a.bin").writeText("x") }
        SecureSettings(app).update { s -> keys6.forEach { s.put(it,"{}") } }
    }
    @Test fun theLeftoversGoOnceAndTheSwitchesStay() {
        read("""{"db":{"format":1,"limitMiB":24},"power":{"budgetMin":40},"kakao":{"webMax":5900}}""")
        SecureSettings(app).update { it.put(UpdateSig.ENFORCE,true).put(UpdateSig.KEY,"""{"ok":3}""") }
        val kept=s().toString();val mine=File(app.noBackupFilesDir,"pipeline-stt").apply { mkdirs() }.resolve("m.bin").apply { writeText("m") }
        leave()
        val cancelled=ArrayList<String>();val keys=ArrayList<String>()
        assertFalse(OldParts.gone(app,s()))
        OldParts.clean(app,{ cancelled+=it },{ keys+=it })
        assertEquals(works,cancelled);assertEquals(listOf("callbrief.golden.v1"),keys)
        files.forEach { assertFalse(it,File(app.noBackupFilesDir,it).exists()) };keys6.forEach { assertFalse(it,s().has(it)) }
        assertTrue(OldParts.gone(app,s()))
        assertTrue(mine.isFile)
        val now=s();assertTrue(now.getBoolean("oldPartsGone"));now.remove("oldPartsGone")
        assertEquals(JSONObject(kept).keys().asSequence().toSet(),now.keys().asSequence().toSet())
        JSONObject(kept).let { k -> k.keys().forEach { assertEquals(it,k.get(it).toString(),now.get(it).toString()) } }
        OldParts.clean(app,{ cancelled+=it },{ keys+=it });assertEquals("once",works.size,cancelled.size)
        File(app.noBackupFilesDir,"review-whole.wav").writeText("x");assertFalse("a file is there again",OldParts.gone(app,s()))
    }
    @Test fun aStepThatFailsIsTriedAgain() {
        leave()
        OldParts.clean(app,{},{ error("KEYSTORE") });assertFalse(s().optBoolean(OldParts.DONE_KEY))
        assertFalse("the rest went",File(app.noBackupFilesDir,"review-whole.wav").exists())
        OldParts.clean(app,{},{});assertTrue(s().optBoolean(OldParts.DONE_KEY))
    }

    // ---- the heartbeat without them ----
    @Test fun theHeartbeatHasNoBlockOfTheRemovedParts() {
        val guard=JSONObject().put("number",4).put("note","글자")
        val o=PhoneStatus.build(PhoneStatus.Input(1L,"6.1",1L,0,null,0L,0L,"READY","","",1,v33=PhoneStatus.V33(guard)))
        for(k in listOf("bench","samples","review","golden")) assertFalse(k,o.has(k))
        assertEquals(4,o.getJSONObject("guard").getInt("number"));assertFalse(o.getJSONObject("guard").has("note"))
        assertTrue(PhoneStatus.build(PhoneStatus.Input(1L,"6.1",1L,0,null,0L,0L,"READY","","",1)).isNull("guard"))
    }
    @Test fun onlyNumbersAndCodesPassTheFilter() {
        val dirty=PhoneStatus.safe(JSONObject().put("ok",1).put("t","김 부장님 견적서").put("n","01012345678").put("p","/storage/x.m4a").put("한글",1).put("a",org.json.JSONArray().put("홍길동").put(2)))
        assertEquals("""{"ok":1,"a":[2]}""",dirty.toString())
    }
}
