package kr.callbrief.pipeline.review

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import kr.callbrief.SecureSettings
import kr.callbrief.pipeline.BatterySnapshot
import kr.callbrief.pipeline.CallInboxStore
import kr.callbrief.pipeline.CallRecordStore
import kr.callbrief.pipeline.EmulatorInbox
import kr.callbrief.pipeline.NumberGuard
import kr.callbrief.pipeline.PipelineAudioDecoder
import kr.callbrief.pipeline.PipelineAudioMath
import kr.callbrief.pipeline.bench.Bench
import kr.callbrief.pipeline.bench.BenchAudio
import kr.callbrief.pipeline.bench.BenchCall
import kr.callbrief.pipeline.bench.BenchSource
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 확인 요청 switch, from the mailbox's app/config.json `review` block (ops/inbox-config.json → inbox-config workflow).
 * Off unless `on` is the JSON value true. Nothing is sent without a reviewer key built into the app ([Review.reviewerKey]).
 *
 * v5.3 (design 10, roadmap 9 rule 4): a missing file or a missing `review` block changes **nothing** (it used to mean off).
 * New keys `flagQ` (each flagged line's coin) and `wholeW` (a short call's whole coin) take only the values in
 * [ReviewPick.FLAG_Q] and [ReviewPick.WHOLE_W]; missing or anything else keeps the current value. `randomShare` is not read
 * any more (the whole calls are a coin now, not a share of the day). */
internal data class ReviewConfig(val on:Boolean=false,val perDay:Int=DEFAULT_PER_DAY,val present:Boolean=false,
                                 val flagQ:Double=ReviewPick.DEFAULT_Q,val wholeW:Double=ReviewPick.DEFAULT_W) {
    fun toJson():JSONObject=JSONObject().put("on",on).put("perDay",perDay).put("present",present).put("flagQ",flagQ).put("wholeW",wholeW)
    companion object {
        const val KEY="reviewConfig"
        const val DEFAULT_PER_DAY=6
        private fun inSet(o:JSONObject,k:String,set:List<Double>,keep:Double):Double =
            (o.opt(k) as? Number)?.toDouble()?.let { v -> set.firstOrNull { Math.abs(it-v)<1e-9 } } ?: keep
        /** [prev]: the value kept where the block says nothing valid about a new key. */
        fun parse(o:JSONObject?,prev:ReviewConfig=ReviewConfig()):ReviewConfig { o ?: return ReviewConfig()
            return ReviewConfig(o.opt("on")==true,o.optInt("perDay",DEFAULT_PER_DAY).coerceIn(1,20),o.optBoolean("present",true),
                inSet(o,"flagQ",ReviewPick.FLAG_Q,prev.flagQ),inSet(o,"wholeW",ReviewPick.WHOLE_W,prev.wholeW)) }
        fun stored(s:JSONObject)=runCatching { parse(JSONObject(s.optString(KEY))) }.getOrDefault(ReviewConfig())
        /** From the config file's text (the heartbeat's read): writes only on a change; no file or no block: as it is. */
        fun apply(settings:SecureSettings,text:String?) {
            val block=runCatching { JSONObject(text ?: return) }.getOrNull()?.optJSONObject("review") ?: return
            val old=stored(settings.snapshot())
            val cfg=parse(block,old)
            if(old!=cfg) settings.update { it.put(KEY,cfg.toJson().toString()) }
        }
    }
}

/** The mailbox's `review` branch, where the sealed clips and the reviewer's answers live. A branch, not the main history: once
 * nothing is waiting, the phone deletes the branch, and its commits are no longer reachable from any ref. */
internal interface ReviewHub {
    fun ensureBranch()
    fun branchExists():Boolean
    fun putBytes(path:String,bytes:ByteArray)
    fun list(dir:String):List<Pair<String,String>>
    fun getText(path:String):String
    fun delete(path:String,sha:String)
    fun deleteBranch()
}

internal class GitHubReviewHub(private val repo:String,private val token:String,private val client:OkHttpClient=CLIENT):ReviewHub {
    private fun req(url:String)=Request.Builder().url(url).header("Authorization","Bearer $token").header("X-GitHub-Api-Version","2022-11-28").header("Accept","application/vnd.github+json")
    private fun call(r:Request):Pair<Int,String> = client.newCall(r).execute().use { it.code to (it.body?.string() ?: "") }
    private fun ok(code:Int) { if(code !in 200..299) throw if(code>=500 || code==429) IOException("REVIEW_HTTP_$code") else IllegalStateException("REVIEW_HTTP_$code") }
    private val json="application/json".toMediaType()
    private val contents="$API/repos/$repo/contents"
    override fun branchExists():Boolean { val (c,_)=call(req("$API/repos/$repo/git/ref/heads/$BRANCH").get().build());if(c==404) return false;ok(c);return true }
    override fun ensureBranch() {
        if(branchExists()) return
        val (c,t)=call(req("$API/repos/$repo/git/ref/heads/main").get().build());ok(c)
        val sha=JSONObject(t).getJSONObject("object").getString("sha")
        val (c2,_)=call(req("$API/repos/$repo/git/refs").post(JSONObject().put("ref","refs/heads/$BRANCH").put("sha",sha).toString().toRequestBody(json)).build())
        if(c2!=422) ok(c2) // 422: made in between
    }
    override fun putBytes(path:String,bytes:ByteArray) {
        val body=JSONObject().put("message","review clip").put("branch",BRANCH).put("content",Base64.getEncoder().encodeToString(bytes))
        val (c,_)=call(req("$contents/$path").put(body.toString().toRequestBody(json)).build());ok(c)
    }
    override fun list(dir:String):List<Pair<String,String>> {
        val (c,t)=call(req("$contents/$dir?ref=$BRANCH").get().build());if(c==404) return emptyList();ok(c)
        val a=JSONArray(t);return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("type")=="file" }.map { it.getString("name") to it.getString("sha") }
    }
    override fun getText(path:String):String { val (c,t)=call(req("$contents/$path?ref=$BRANCH").header("Accept","application/vnd.github.raw").get().build());ok(c);return t }
    override fun delete(path:String,sha:String) {
        val body=JSONObject().put("message","review done").put("branch",BRANCH).put("sha",sha)
        val (c,_)=call(req("$contents/$path").delete(body.toString().toRequestBody(json)).build());if(c!=404) ok(c)
    }
    override fun deleteBranch() { val (c,_)=call(req("$API/repos/$repo/git/refs/heads/$BRANCH").delete().build());if(c!=404 && c!=422) ok(c) }
    companion object {
        const val API="https://api.github.com"
        const val BRANCH="review"
        private val CLIENT by lazy { OkHttpClient.Builder().connectTimeout(20,TimeUnit.SECONDS).readTimeout(120,TimeUnit.SECONDS).writeTimeout(300,TimeUnit.SECONDS).build() }
        /** Null without a token and on an emulator ([EmulatorInbox]): CI never sends or deletes a review clip. */
        fun make(emulator:Boolean=EmulatorInbox.here):GitHubReviewHub? = if(emulator) null else
            kr.callbrief.BuildConfig.IEUM_INBOX_TOKEN.takeIf { it.isNotBlank() }?.let { GitHubReviewHub(kr.callbrief.BuildConfig.IEUM_INBOX_REPO,it) }
    }
}

/** 확인 요청 (user 12/4, DESIGN_V8 10): the phone's side. Each hour (the heartbeat): read the reviewer's answers and apply them to
 * the check items, delete what is answered or older than [KEEP_MS], publish the waiting count (numbers only) for the 05:05
 * routine's request, and queue [ReviewWork] for today's new clips. State under [KEY], numbers and opaque ids only. */
internal object Review {
    const val KEY="reviewState"
    const val KEEP_MS=7*86_400_000L
    const val CLIP_PAD_MS=1_500L
    const val CLIP_MAX_MS=30_000L
    const val STATUS_PATH="status/review.json"
    private val KST:ZoneId=ZoneId.of("Asia/Seoul")
    private val CODE=Regex("[A-Za-z0-9_]{1,60}")
    fun code(e:Throwable)=e.message?.takeIf { CODE.matches(it) } ?: e.javaClass.simpleName.take(60)
    fun parse(text:String?):JSONObject = runCatching { JSONObject(text ?: "") }.getOrNull() ?: JSONObject()
    fun live(s:JSONObject):List<JSONObject> = s.optJSONArray("live")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
    fun hash(key:String)=ReviewLedger.hash(key)
    private fun add(s:JSONObject,k:String,n:Long=1) { if(n!=0L) s.put(k,s.optLong(k,0)+n) }
    fun day(now:Long)=Instant.ofEpochMilli(now).atZone(KST).toLocalDate().toString()

    /** The reviewer's public key built into the app (ops/review-key.pub → BuildConfig): a pinned value, so nobody holding the
     * mailbox token can swap in a key of their own. Empty (the default) = the feature stays off whatever the config says. */
    fun reviewerKey()=ReviewCrypto.publicKey(kr.callbrief.BuildConfig.IEUM_REVIEW_KEY)

    /** One answer from the review page (answers/<id>.json on the branch). What it asks of the check items. */
    data class Effect(val itemId:String,val wrong:Boolean,val note:String?)
    fun effects(answer:JSONObject):List<Effect> {
        val out=ArrayList<Effect>()
        fun one(t:JSONObject?) { t ?: return
            val id=t.optString("itemId").takeIf { it.isNotBlank() } ?: return
            when(t.optString("status")) {
                "notPromise" -> out+=Effect(id,true,null)
                "owner" -> out+=Effect(id,false,"관리자 확인: 맡는 쪽이 반대예요"+(t.optString("text").trim().takeIf { it.isNotEmpty() }?.let { ", $it" } ?: ""))
                "wrong","number" -> out+=Effect(id,false,"관리자 확인: "+(t.optString("text").trim().takeIf { it.isNotEmpty() }?.take(80) ?: "내용이 달라요"))
                // v5.3 (design 7): the page can judge a date now (meta v2 carries it).
                "date" -> out+=Effect(id,false,"관리자 확인: "+(t.optString("text").trim().takeIf { it.isNotEmpty() }?.take(80) ?: "날짜가 달라요"))
            }
        }
        one(answer.optJSONObject("task"))
        answer.optJSONArray("tasks")?.let { a -> for(i in 0 until a.length()) one(a.optJSONObject(i)) }
        return out
    }

    /** One sweep. [hub] null: nothing (no token, emulator). Never throws. */
    fun onHeartbeat(app:Context,store:CallInboxStore?,now:Long=System.currentTimeMillis(),hub:()->ReviewHub? ={ GitHubReviewHub.make() },
                    queue:(Context)->Unit={ ReviewWork.enqueue(it) },apply:(Effect)->Boolean={ e -> applyEffect(app,e) },
                    key:()->java.security.PublicKey? ={ reviewerKey() },
                    /** v5.3: the population for the coins ([calls]) and the ledger's folder ([ReviewFiles]). */
                    population:()->List<ReviewPick.Call> ={ calls(app,now).map { it.second } },dir:java.io.File=app.noBackupFilesDir,
                    random:java.util.Random=SecureRandom(),
                    /** 12/8 review B6: a cheap mark of the population ([popStamp]); null = always read it. */
                    stamp:()->String? ={ popStamp(app,now) }) { runCatching {
        val settings=SecureSettings(app)
        val snap=settings.snapshot()
        val cfg=ReviewConfig.stored(snap)
        val s=parse(snap.optString(KEY))
        if(!cfg.on && s.length()==0 && !cfg.present) return@runCatching
        val h=hub() ?: return@runCatching
        if(!cfg.on || key()==null) {
            // Off: everything goes, then the branch. Only after it is seen gone does the phone stop asking.
            if(s.optBoolean("cleared",false)) return@runCatching
            // 12/8 review B3: what was waiting or out ends as expired (off), never left as sent for 45 days.
            // The published ledger follows once (it is not swept while off).
            if(ReviewFiles.file(dir).isFile) runCatching {
                val pub=ReviewFiles.edit(dir) { l -> ReviewLedger.off(l,now);val sig=ReviewLedger.signature(l,now)
                    if(l.optString("pubSig")==sig) null else ReviewLedger.published(l,now).toString() to sig }
                if(pub!=null && store!=null) { store.replace(ReviewLedger.PATH,pub.first);ReviewFiles.edit(dir) { it.put("pubSig",pub.second) } }
            }
            for(dir in listOf("clips","answers")) for((n,sha) in h.list(dir)) h.delete("$dir/$n",sha)
            h.deleteBranch()
            val gone=!h.branchExists()
            settings.update { val c=parse(it.optString(KEY));c.put("live",JSONArray());if(gone) c.put("cleared",true);it.put(KEY,c.toString()) }
            store?.let { runCatching { it.replace(STATUS_PATH,JSONObject().put("on",false).put("pending",0).put("atMs",now).toString()) } }
            return@runCatching
        }
        if(s.optBoolean("cleared",false)) settings.update { val c=parse(it.optString(KEY));c.remove("cleared");it.put(KEY,c.toString()) }
        val byId=live(s).associateBy { it.optString("id") }
        var answered=0;var applied=0;var expired=0;var asked=0;var applyMiss=0
        val done=HashSet<String>()
        // Answers first: apply, then take the answer and its clip down.
        val clips=h.list("clips").toMap()
        val seen=(s.optJSONArray("answeredIds") ?: JSONArray()).let { a -> (0 until a.length()).map { a.optString(it) }.toMutableList() }
        for((name,sha) in h.list("answers")) {
            val id=name.removeSuffix(".json")
            // Review M3: only an answer to a clip this phone sent, and only once (a failed delete must not apply it again).
            if(id in byId && id !in seen) {
                runCatching { effects(JSONObject(h.getText("answers/$name"))).forEach { asked++;if(apply(it)) applied++ else applyMiss++ } }
                seen+=id
                settings.update { val c=parse(it.optString(KEY));c.put("answeredIds",JSONArray(seen.takeLast(100)));it.put(KEY,c.toString()) }
            }
            h.delete("answers/$name",sha)
            clips["$id.bin"]?.let { h.delete("clips/$id.bin",it) }
            if(id in byId) { answered++;done+=id
                byId[id]?.optString("h")?.takeIf { it.isNotEmpty() }?.let { hh -> runCatching { ReviewFiles.edit(dir) { s -> ReviewLedger.answered(s,hh,now) } } } }
        }
        // Then the old and the unknown: a clip older than KEEP_MS, or one the phone has no record of (after an hour).
        for((name,sha) in clips) {
            val id=name.removeSuffix(".bin");if(id in done) continue
            val e=byId[id]
            if(e==null || now-e.optLong("atMs",now)>=KEEP_MS) { h.delete("clips/$name",sha);done+=id;if(e!=null) expired++
                e?.optString("h")?.takeIf { it.isNotEmpty() }?.let { hh -> runCatching { ReviewFiles.edit(dir) { s -> ReviewLedger.noAnswer(s,hh,now) } } } }
        }
        val onServer=clips.keys.map { it.removeSuffix(".bin") }.toSet()
        val keep=live(s).filter { it.optString("id") !in done && (it.optString("id") in onServer || now-it.optLong("atMs",now)<3_600_000L) }
        // Nothing waiting: the branch goes too (its commits become unreachable).
        if(keep.isEmpty() && h.branchExists() && h.list("clips").isEmpty() && h.list("answers").isEmpty()) h.deleteBranch()
        settings.update { val c=parse(it.optString(KEY))
            val ids=keep.map { e -> e.optString("id") }.toSet()
            c.put("live",JSONArray(live(c).filter { e -> e.optString("id") in ids || now-e.optLong("atMs",now)<3_600_000L }))
            add(c,"answered",answered.toLong());add(c,"applied",applied.toLong());add(c,"asked",asked.toLong());add(c,"applyMiss",applyMiss.toLong());add(c,"expired",expired.toLong());c.remove("lastCode")
            c.remove("sent") // v5.2's sent-item list: the ledger's states replace it
            it.put(KEY,c.toString()) }
        val pending=keep.size
        val oldest=keep.minOfOrNull { it.optLong("atMs",now) }
        store?.let { runCatching { it.replace(STATUS_PATH,JSONObject().put("on",true).put("pending",pending)
            .put("oldestH",oldest?.let { o -> (now-o)/3_600_000L } ?: JSONObject.NULL).put("atMs",now).toString()) } }
        // v5.3 bundle 4: the coins, every hour (not only on the charger), so a call is thrown on while its words are there.
        val swept=runCatching { sweepLedger(store,now,cfg,population,dir,random,stamp) }
        queue(app)
        swept.getOrThrow() // a failure shows as lastCode, after the clips were queued
    }.onFailure { e -> runCatching { SecureSettings(app).update { val c=parse(it.optString(KEY));c.put("lastCode",code(e));it.put(KEY,c.toString()) } } } }

    /** The hourly part of the sample (design v5.3 10, bundle 4): waiting items that can no longer be sent expire with their
     * reason, each call of the population not thrown on yet gets its coins once ([ReviewLedger.throwCoins]), old records go,
     * and `status/review-ledger.json` goes up when it changed. Coins are thrown here, after the result was applied (the
     * population holds analyzed calls only), never where a result file arrives (a file that failed is processed again).
     *
     * 12/8 review: the first sweep only marks what is there ([ReviewLedger.seed], B1). When [stamp] says nothing changed
     * since the last read (no new analyzed call, no words cleared, none aged out), the population is not read at all (B6:
     * it costs two 7-day reads on battery each hour); then waiting items expire by age only, and [ReviewWork] still checks
     * each call before it sends. */
    fun sweepLedger(store:CallInboxStore?,now:Long,cfg:ReviewConfig,population:()->List<ReviewPick.Call>,dir:java.io.File,random:java.util.Random,
                    stamp:()->String? ={ null }) {
        val mark=runCatching { stamp() }.getOrNull()
        val before=ReviewFiles.read(dir)
        val same=mark!=null && before!=null && before.has("seeded") && before.optString("popStamp")==mark
        val list=if(same) null else population()
        val pub=ReviewFiles.edit(dir) { s ->
            if(list==null) { ReviewLedger.pop(s,now);ReviewLedger.expire(s,null,now) }
            else {
                ReviewLedger.expire(s,list.map { hash(it.key) }.toSet(),now)
                if(!s.has("seeded")) ReviewLedger.seed(s,list,now) else ReviewLedger.throwCoins(s,list,now,cfg.wholeW,cfg.flagQ,random)
                if(mark!=null) s.put("popStamp",mark) else s.remove("popStamp")
            }
            ReviewLedger.prune(s,now)
            val sig=ReviewLedger.signature(s,now)
            if(s.optString("pubSig")==sig) null else ReviewLedger.published(s,now).toString() to sig
        }
        if(pub!=null && store!=null) { store.replace(ReviewLedger.PATH,pub.first);ReviewFiles.edit(dir) { it.put("pubSig",pub.second) } }
    }
    /** What decides the population, cheaply (B6): the analyzed work-call texts of the last [KEEP_MS] (how many, the newest
     * result) and the personal numbers. One indexed count, no text read. */
    fun popStamp(app:Context,now:Long):String? = runCatching { kr.callbrief.IeumApplication.store(app).reviewStamp(now-KEEP_MS) }.getOrNull()

    fun applyEffect(app:Context,e:Effect):Boolean = runCatching { kr.callbrief.IeumApplication.store(app).reviewMark(e.itemId,e.wrong,e.note) }.getOrDefault(false)

    // ---- building today's clips ------------------------------------------------------------------------------------------
    private val WHEN=DateTimeFormatter.ofPattern("M/d(E) HH:mm",Locale.KOREAN)
    /** The calls the review may draw from: the bench's work calls of the last [KEEP_MS] (recording in the vault, not personal,
     * not excluded), with their lines, line times and analysis. */
    fun calls(app:Context,now:Long):List<Pair<BenchCall,ReviewPick.Call>> {
        val store=kr.callbrief.IeumApplication.store(app)
        val since=now-KEEP_MS
        val rows=store.benchRows(since).associateBy { it.recordingId }
        return BenchSource(app).calls(since).mapNotNull { b ->
            val row=rows[b.recordingId] ?: return@mapNotNull null
            val rec=store.record(b.key) ?: return@mapNotNull null
            val lines=row.transcript.split("\n")
            val times=NumberGuard.Times.parse(row.segmentsJson)?.takeIf { it.size==lines.size }
            val applied=rec.applied
            val tasks=rec.analysis?.tasks.orEmpty().filter { it.op=="create" || it.op=="update" }.map { t ->
                val a=applied.firstOrNull { a -> a.applied && a.title==t.title }
                ReviewPick.Task(a?.itemId ?: t.taskId,t.title,t.owner,t.quote,t.tentative,t.guard,t.quoteFuzzy,t.due,a!=null) }
            b to ReviewPick.Call(b.key,row.startedMs,row.durationMs,lines,times,tasks,ReviewPick.heard(rec.analysis?.corrected))
        }
    }

    const val META_SCHEMA="ieum.review.v2"
    const val META_V=2
    /** The clip's plaintext JSON: what the reviewer needs to answer, nothing else. No phone number, no file name.
     *
     * v2 (design v5.3 A2 and 10, bundle 3): what an answer must carry so it can be counted again later under any definition.
     *  - the item: `h` (its hash, the ledger's key), `c` (the call's hash), `pi` (its inclusion probability at the draw, times
     *    the thinning share), `sample` (whole / flag), `retest` (false: the second sealed copy is v5.9's; the page counts a
     *    retest answer for agreement only);
     *  - each check item: `due` (the app's date, null when none: the page judges dates from it), `flag{tentative, guard,
     *    fuzzy}` (what the phone marked), `applied` (the phone put it in the ledger), `line` (the line of [lines] its quote
     *    points at, −1 when not in this clip);
     *  - `lineN`: for each line, whether it has a number or amount ([ReviewPick.hasNumber]). Per-line `p` and `fb` (v5.4) are
     *    not written yet.
     * `lines` stays a list of strings, so the page of either version reads a clip of either version. */
    fun meta(id:String,item:ReviewPick.Item,who:String,from:Int,to:Int,clipFromMs:Long,clipToMs:Long,pi:Double=item.pi,pi0:Double=pi):JSONObject {
        val c=item.call
        fun task(t:ReviewPick.Task)=JSONObject().put("itemId",t.itemId ?: JSONObject.NULL).put("title",t.title).put("owner",t.owner).put("quote",t.quote)
            .put("due",t.due?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("flag",JSONObject().put("tentative",t.tentative).put("guard",JSONArray(t.guard)).put("fuzzy",t.quoteFuzzy))
            .put("applied",t.applied)
            .put("line",ReviewPick.lineOf(c.lines,t.quote).let { l -> if(l in from until to) l-from else -1 })
        return JSONObject().put("schema",META_SCHEMA).put("app",kr.callbrief.BuildConfig.VERSION_NAME).put("id",id).put("kind",item.kind.code)
            .put("h",hash(item.key)).put("c",hash(c.key)).put("pi",pi).put("pi0",pi0).put("sample",if(item.random) "whole" else "flag").put("retest",false)
            .put("call",JSONObject().put("at",WHEN.format(Instant.ofEpochMilli(c.atMs).atZone(KST))).put("durationS",c.durationMs/1000).put("who",who))
            .put("lines",JSONArray().apply { for(i in from until to) put(c.lines[i]) })
            .put("lineN",JSONArray().apply { for(i in from until to) put(ReviewPick.hasNumber(c.lines[i])) })
            .put("focus",if(item.line<0) -1 else item.line-from)
            .put("clip",JSONObject().put("rate",PipelineAudioMath.TARGET_RATE).put("fromMs",clipFromMs).put("toMs",clipToMs).put("silenceRemoved",item.line>=0))
            .apply { item.task?.let { put("task",task(it)) } }
            .apply { if(item.kind==ReviewPick.Kind.WHOLE) put("tasks",JSONArray().apply { c.tasks.forEach { put(task(it)) } }) }
    }

    fun randomId(random:java.util.Random=SecureRandom()):String { val a="abcdefghijklmnopqrstuvwxyz0123456789";return "c_"+(1..10).map { a[random.nextInt(a.length)] }.joinToString("") }

    /** 16-bit little-endian PCM of [pcm] in [from, to) as a WAV file. */
    fun wav(pcm:FloatArray,from:Int,to:Int):ByteArray {
        val n=(to-from).coerceAtLeast(0)
        val b=java.nio.ByteBuffer.allocate(44+n*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put(kr.callbrief.pipeline.bench.Samples.wavHeader(n.toLong()))
        for(i in from until to) b.putShort((pcm[i].coerceIn(-1f,1f)*32767f).toInt().toShort())
        return b.array()
    }

    /** The heartbeat's `review{on,keyed,sent,answered,applied,asked,applyMiss,expired,live,lastCode}`; null while never on. Counts only.
     * v5.3 bundle 4: plus the sample's record ([ReviewLedger.heartbeat]: `metaV`, `pop`/`pop1` with `eligible` and `thrown`,
     * `k` by kind, stop reasons, `queued`), from the app-only file [ledger]. */
    fun heartbeat(snapshot:JSONObject,ledger:JSONObject?=null):JSONObject? = runCatching {
        val s=parse(snapshot.optString(KEY));val cfg=ReviewConfig.stored(snapshot)
        if(!cfg.on && s.length()==0) return@runCatching null
        val o=JSONObject().put("on",cfg.on).put("keyed",kr.callbrief.BuildConfig.IEUM_REVIEW_KEY.isNotBlank()).put("sent",s.optLong("sent_total",0))
            .put("random",s.optLong("random_total",0)).put("answered",s.optLong("answered",0)).put("applied",s.optLong("applied",0))
            .put("asked",s.optLong("asked",0)).put("applyMiss",s.optLong("applyMiss",0))
            .put("expired",s.optLong("expired",0)).put("live",live(s).size).put("failed",s.optLong("failed",0))
            .put("lastCode",s.optString("lastCode").takeIf { s.has("lastCode") && CODE.matches(it) } ?: JSONObject.NULL)
            .put("flagQ",cfg.flagQ).put("wholeW",cfg.wholeW)
        val l=ReviewLedger.heartbeat(ledger)
        for(k in l.keys().asSequence().toList()) o.put(k,l.get(k))
        o
    }.getOrNull()
}

/** Sends the waiting items ([ReviewLedger]'s queue), on the charger and Wi-Fi only (like the samples), never during a call or a
 * transcription run. v5.3: it no longer chooses anything. The coins were thrown by the hourly sweep; here the queue is only
 * expired, thinned against the day's share left ([ReviewLedger.thin]) and sent. What cannot be sent now stays queued for the
 * next run (that is the only thing carried to another day); why the run stopped is counted. */
class ReviewWork(context:Context,params:WorkerParameters):Worker(context,params) {
    override fun doWork():Result {
        val app=applicationContext
        val settings=SecureSettings(app)
        val cfg=ReviewConfig.stored(settings.snapshot())
        val key=Review.reviewerKey()
        if(!cfg.on || key==null) return Result.success()
        val hub=GitHubReviewHub.make() ?: return Result.success()
        val now=System.currentTimeMillis()
        val today=Review.day(now)
        val dir=app.noBackupFilesDir
        val s0=Review.parse(settings.snapshot().optString(Review.KEY))
        val doneToday=if(s0.optString("day")==today) s0.optInt("dayCount",0) else 0
        val left=cfg.perDay-doneToday
        if(left<=0) return Result.success()
        val pairs=runCatching { Review.calls(app,now) }.getOrElse { return Result.retry() }
        val byHash=pairs.associateBy { Review.hash(it.second.key) }
        // 12/8 review B7: an item whose clip is already up (the run died between the upload and the ledger) is marked sent
        // first, before expiry and thinning (which would drop it or multiply its pi again), and counted as sent.
        // 12/10 review 2: a listing that failed is not "nothing up" (that would expire or thin what is already up): try later.
        val up=runCatching { hub.list("clips").map { it.first.removeSuffix(".bin") }.toSet() }.getOrElse { return Result.retry() }
        val liveUp=Review.live(s0).filter { it.optString("id") in up && it.optString("h").isNotEmpty() }.associate { it.optString("h") to it.optLong("atMs",now) }
        val (recovered,queue)=ReviewFiles.edit(dir) { s -> ReviewLedger.prepare(s,liveUp,byHash.keys,left,now,SecureRandom()) }
        if(recovered.isNotEmpty()) settings.update { o -> val c=Review.parse(o.optString(Review.KEY))
            if(c.optString("day")!=today) { c.put("day",today).put("dayCount",0).put("dayRandom",0) }
            val whole=recovered.count { it==ReviewLedger.WHOLE }
            c.put("dayCount",c.optInt("dayCount",0)+recovered.size).put("dayRandom",c.optInt("dayRandom",0)+whole)
            c.put("sent_total",c.optLong("sent_total",0)+recovered.size).put("random_total",c.optLong("random_total",0)+whole)
            o.put(Review.KEY,c.toString()) }
        val store=kr.callbrief.IeumApplication.store(app)
        for(e in queue) {
            if(isStopped) break
            val b=BatterySnapshot.read(app)
            val stop=when { !b.isPlugged -> "skipUnplugged";b.inCall -> "skipCall";Bench.transcriptionBusy(app) -> "skipBusy";else -> null }
            if(stop!=null) { runCatching { ReviewFiles.edit(dir) { s -> ReviewLedger.skip(s,System.currentTimeMillis(),stop) } };break }
            if(!ReviewConfig.stored(settings.snapshot()).on) break
            val h=e.optString("h");val pi=e.optDouble("pi")
            val (bench,call)=byHash[e.optString("c")] ?: continue // expired just above
            val item=if(e.optString("kind")==ReviewLedger.WHOLE) ReviewPick.Item(ReviewPick.Kind.WHOLE,call,-1,null,pi)
                else ReviewPick.flagged(call).firstOrNull { it.line==e.optInt("line",-1) }?.copy(pi=pi)
            // The clip: a failure here is the item's own (no times, no piece, unreadable audio) and is not tried again.
            val made=runCatching {
                val one=item ?: error("REVIEW_LINE_GONE")
                val (wav,from,to)=clip(app,bench,one)
                val window=if(one.line<0) 0 to one.call.lines.size else (one.line-2).coerceAtLeast(0) to (one.line+3).coerceAtMost(one.call.lines.size)
                Triple(one,wav,Triple(window,from,to))
            }
            if(made.isFailure) {
                val code=Review.code(made.exceptionOrNull()!!)
                runCatching { ReviewFiles.edit(dir) { s -> ReviewLedger.clipFail(s,h,System.currentTimeMillis(),code) } }
                settings.update { o -> val c=Review.parse(o.optString(Review.KEY));c.put("failed",c.optLong("failed",0)+1).put("lastCode",code);o.put(Review.KEY,c.toString()) }
                continue
            }
            val (it0,wav,where)=made.getOrThrow();val (window,from,to)=where
            val id=Review.randomId()
            val who=runCatching { store.record(call.key)?.displayName }.getOrNull() ?: "상대"
            val meta=Review.meta(id,it0,who,window.first,window.second,from,to,pi,e.optDouble("pi0",pi))
            val at=System.currentTimeMillis()
            try {
                // Known before it is on the server (review M2): a sweep in between neither deletes it as unknown nor drops the branch.
                settings.update { o -> val c=Review.parse(o.optString(Review.KEY))
                    val live=c.optJSONArray("live") ?: JSONArray().also { a -> c.put("live",a) }
                    live.put(JSONObject().put("id",id).put("atMs",at).put("kind",it0.kind.code).put("h",h));o.put(Review.KEY,c.toString()) }
                try {
                    hub.ensureBranch()
                    hub.putBytes("clips/$id.bin",ReviewCrypto.seal(key,ReviewCrypto.pack(meta.toString(),wav)))
                } catch(x:Exception) {
                    settings.update { o -> val c=Review.parse(o.optString(Review.KEY))
                        c.put("live",JSONArray(Review.live(c).filter { l -> l.optString("id")!=id }));o.put(Review.KEY,c.toString()) }
                    throw x
                }
                runCatching { ReviewFiles.edit(dir) { s -> ReviewLedger.sent(s,h,at) } }
                settings.update { o -> val c=Review.parse(o.optString(Review.KEY))
                    if(c.optString("day")!=today) { c.put("day",today).put("dayCount",0).put("dayRandom",0) }
                    c.put("dayCount",c.optInt("dayCount",0)+1);if(it0.random) c.put("dayRandom",c.optInt("dayRandom",0)+1)
                    c.put("sent_total",c.optLong("sent_total",0)+1);if(it0.random) c.put("random_total",c.optLong("random_total",0)+1)
                    c.remove("lastCode")
                    o.put(Review.KEY,c.toString()) }
            } catch(x:Exception) {
                // The upload failed (network, server): the item stays queued for the next run; this run stops.
                settings.update { o -> val c=Review.parse(o.optString(Review.KEY));c.put("failed",c.optLong("failed",0)+1).put("lastCode",Review.code(x));o.put(Review.KEY,c.toString()) }
                break
            }
        }
        return Result.success()
    }

    /** The clip's WAV and its place in the recording. A line: the speech piece (silence removed, exactly what the recognizer
     * heard, so the line's times fit) from [Review.CLIP_PAD_MS] before to after the line, at most [Review.CLIP_MAX_MS]. A whole
     * call: the full recording, silence kept. */
    private fun clip(app:Context,bench:BenchCall,item:ReviewPick.Item):Triple<ByteArray,Long,Long> {
        val rate=PipelineAudioMath.TARGET_RATE
        if(item.line<0) {
            val f=java.io.File(app.noBackupFilesDir,"review-whole.wav")
            try { val ms=BenchAudio.read(app,bench).use { kr.callbrief.pipeline.bench.Samples.writeWav(it,f) };return Triple(f.readBytes(),0L,ms) }
            finally { f.delete() }
        }
        val times=item.call.times ?: error("REVIEW_NO_TIMES")
        val start=times.startsMs[item.line];val end=maxOf(times.endsMs[item.line],start+1000)
        var best:Triple<ByteArray,Long,Long>?=null
        BenchAudio.read(app,bench).use { input -> PipelineAudioDecoder().decode(input,bench.mime) { _,offset,pcm ->
            val pieceEnd=offset+pcm.size*1000L/rate
            if(best==null && start>=offset && start<pieceEnd) {
                val fromMs=(start-offset-Review.CLIP_PAD_MS).coerceAtLeast(0)
                val toMs=minOf(end-offset+Review.CLIP_PAD_MS,fromMs+Review.CLIP_MAX_MS)
                val a=(fromMs*rate/1000).toInt().coerceIn(0,pcm.size);val z=(toMs*rate/1000).toInt().coerceIn(a,pcm.size)
                best=Triple(Review.wav(pcm,a,z),offset+fromMs,offset+toMs)
            }
        } }
        return best ?: error("REVIEW_NO_PIECE")
    }

    companion object {
        const val UNIQUE="ieum.review.clips"
        fun enqueue(app:Context)=runCatching { WorkManager.getInstance(app).enqueueUniqueWork(UNIQUE,ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ReviewWork>().setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiredNetworkType(NetworkType.UNMETERED).build()).build()) }
    }
}
