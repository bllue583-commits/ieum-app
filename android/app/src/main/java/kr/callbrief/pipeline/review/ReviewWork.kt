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
 * Off unless `on` is the JSON value true. Nothing is sent without a reviewer key built into the app ([Review.reviewerKey]). */
internal data class ReviewConfig(val on:Boolean=false,val perDay:Int=DEFAULT_PER_DAY,val randomShare:Double=DEFAULT_RANDOM_SHARE,val present:Boolean=false) {
    /** Whole random calls a day: the user's choice (12/4) "확인 필요 구간 + 무작위 20%", at least one while on. */
    val randomPerDay get()=if(!on) 0 else Math.round(perDay*randomShare).toInt().coerceIn(1,perDay)
    fun toJson():JSONObject=JSONObject().put("on",on).put("perDay",perDay).put("randomShare",randomShare).put("present",present)
    companion object {
        const val KEY="reviewConfig"
        const val DEFAULT_PER_DAY=6
        const val DEFAULT_RANDOM_SHARE=0.2
        fun parse(o:JSONObject?):ReviewConfig { o ?: return ReviewConfig()
            return ReviewConfig(o.opt("on")==true,o.optInt("perDay",DEFAULT_PER_DAY).coerceIn(1,20),
                o.optDouble("randomShare",DEFAULT_RANDOM_SHARE).takeIf { it.isFinite() }?.coerceIn(0.0,1.0) ?: DEFAULT_RANDOM_SHARE,o.optBoolean("present",true)) }
        fun stored(s:JSONObject)=runCatching { parse(JSONObject(s.optString(KEY))) }.getOrDefault(ReviewConfig())
        /** From the config file's text (the heartbeat's read): writes only on a change. */
        fun apply(settings:SecureSettings,text:String?) {
            val cfg=parse(runCatching { JSONObject(text ?: "") }.getOrNull()?.optJSONObject("review"))
            if(stored(settings.snapshot())!=cfg) settings.update { it.put(KEY,cfg.toJson().toString()) }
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

internal class GitHubReviewHub(private val repo:String,private val token:String,private val client:OkHttpClient=CLIENT,private val branch:String=BRANCH):ReviewHub {
    private fun req(url:String)=Request.Builder().url(url).header("Authorization","Bearer $token").header("X-GitHub-Api-Version","2022-11-28").header("Accept","application/vnd.github+json")
    private fun call(r:Request):Pair<Int,String> = client.newCall(r).execute().use { it.code to (it.body?.string() ?: "") }
    private fun ok(code:Int) { if(code !in 200..299) throw if(code>=500 || code==429) IOException("REVIEW_HTTP_$code") else IllegalStateException("REVIEW_HTTP_$code") }
    private val json="application/json".toMediaType()
    private val contents="$API/repos/$repo/contents"
    override fun branchExists():Boolean { val (c,_)=call(req("$API/repos/$repo/git/ref/heads/$branch").get().build());if(c==404) return false;ok(c);return true }
    override fun ensureBranch() {
        if(branchExists()) return
        val (c,t)=call(req("$API/repos/$repo/git/ref/heads/main").get().build());ok(c)
        val sha=JSONObject(t).getJSONObject("object").getString("sha")
        val (c2,_)=call(req("$API/repos/$repo/git/refs").post(JSONObject().put("ref","refs/heads/$branch").put("sha",sha).toString().toRequestBody(json)).build())
        if(c2!=422) ok(c2) // 422: made in between
    }
    override fun putBytes(path:String,bytes:ByteArray) {
        val body=JSONObject().put("message","review clip").put("branch",branch).put("content",Base64.getEncoder().encodeToString(bytes))
        val (c,_)=call(req("$contents/$path").put(body.toString().toRequestBody(json)).build());ok(c)
    }
    override fun list(dir:String):List<Pair<String,String>> {
        val (c,t)=call(req("$contents/$dir?ref=$branch").get().build());if(c==404) return emptyList();ok(c)
        val a=JSONArray(t);return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("type")=="file" }.map { it.getString("name") to it.getString("sha") }
    }
    override fun getText(path:String):String { val (c,t)=call(req("$contents/$path?ref=$branch").header("Accept","application/vnd.github.raw").get().build());ok(c);return t }
    override fun delete(path:String,sha:String) {
        val body=JSONObject().put("message","review done").put("branch",branch).put("sha",sha)
        val (c,_)=call(req("$contents/$path").delete(body.toString().toRequestBody(json)).build());if(c!=404) ok(c)
    }
    override fun deleteBranch() { val (c,_)=call(req("$API/repos/$repo/git/refs/heads/$branch").delete().build());if(c!=404 && c!=422) ok(c) }
    companion object {
        const val API="https://api.github.com"
        const val BRANCH="review"
        private val CLIENT by lazy { OkHttpClient.Builder().connectTimeout(20,TimeUnit.SECONDS).readTimeout(120,TimeUnit.SECONDS).writeTimeout(300,TimeUnit.SECONDS).build() }
        /** Null without a token and on an emulator ([EmulatorInbox]): CI never sends or deletes a review clip. */
        fun make(emulator:Boolean=EmulatorInbox.here,branch:String=BRANCH):GitHubReviewHub? = if(emulator) null else
            kr.callbrief.BuildConfig.IEUM_INBOX_TOKEN.takeIf { it.isNotBlank() }?.let { GitHubReviewHub(kr.callbrief.BuildConfig.IEUM_INBOX_REPO,it,branch=branch) }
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
    const val SENT_KEEP=500
    const val STATUS_PATH="status/review.json"
    private val KST:ZoneId=ZoneId.of("Asia/Seoul")
    private val CODE=Regex("[A-Za-z0-9_]{1,60}")
    fun code(e:Throwable)=e.message?.takeIf { CODE.matches(it) } ?: e.javaClass.simpleName.take(60)
    fun parse(text:String?):JSONObject = runCatching { JSONObject(text ?: "") }.getOrNull() ?: JSONObject()
    fun live(s:JSONObject):List<JSONObject> = s.optJSONArray("live")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
    fun sent(s:JSONObject):Set<String> = s.optJSONArray("sent")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()
    fun hash(key:String)=java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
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
            }
        }
        one(answer.optJSONObject("task"))
        answer.optJSONArray("tasks")?.let { a -> for(i in 0 until a.length()) one(a.optJSONObject(i)) }
        return out
    }

    /** One sweep. [hub] null: nothing (no token, emulator). Never throws. */
    fun onHeartbeat(app:Context,store:CallInboxStore?,now:Long=System.currentTimeMillis(),hub:()->ReviewHub? ={ GitHubReviewHub.make() },
                    queue:(Context)->Unit={ ReviewWork.enqueue(it) },apply:(Effect)->Boolean={ e -> applyEffect(app,e) },
                    key:()->java.security.PublicKey? ={ reviewerKey() }) { runCatching {
        val settings=SecureSettings(app)
        val snap=settings.snapshot()
        val cfg=ReviewConfig.stored(snap)
        val s=parse(snap.optString(KEY))
        if(!cfg.on && s.length()==0 && !cfg.present) return@runCatching
        val h=hub() ?: return@runCatching
        if(!cfg.on || key()==null) {
            // Off: everything goes, then the branch. Only after it is seen gone does the phone stop asking.
            if(s.optBoolean("cleared",false)) return@runCatching
            for(dir in listOf("clips","answers")) for((n,sha) in h.list(dir)) h.delete("$dir/$n",sha)
            h.deleteBranch()
            val gone=!h.branchExists()
            settings.update { val c=parse(it.optString(KEY));c.put("live",JSONArray());if(gone) c.put("cleared",true);it.put(KEY,c.toString()) }
            store?.let { runCatching { it.replace(STATUS_PATH,JSONObject().put("on",false).put("pending",0).put("atMs",now).toString()) } }
            return@runCatching
        }
        if(s.optBoolean("cleared",false)) settings.update { val c=parse(it.optString(KEY));c.remove("cleared");it.put(KEY,c.toString()) }
        val byId=live(s).associateBy { it.optString("id") }
        var answered=0;var applied=0;var expired=0
        val done=HashSet<String>()
        // Answers first: apply, then take the answer and its clip down.
        val clips=h.list("clips").toMap()
        val seen=(s.optJSONArray("answeredIds") ?: JSONArray()).let { a -> (0 until a.length()).map { a.optString(it) }.toMutableList() }
        for((name,sha) in h.list("answers")) {
            val id=name.removeSuffix(".json")
            // Review M3: only an answer to a clip this phone sent, and only once (a failed delete must not apply it again).
            if(id in byId && id !in seen) {
                // v6.1: a shadow pair or number check (the phone's own record says which, never the answer file) is counted, not applied.
                if(byId[id]?.optString("kind") in QUICK_KINDS)
                    runCatching { val a=JSONObject(h.getText("answers/$name"));kr.callbrief.pipeline.shadow.Shadow.update(settings) { kr.callbrief.pipeline.shadow.Shadow.count(it,id,a) } }
                else runCatching { effects(JSONObject(h.getText("answers/$name"))).forEach { if(apply(it)) applied++ } }
                seen+=id
                settings.update { val c=parse(it.optString(KEY));c.put("answeredIds",JSONArray(seen.takeLast(100)));it.put(KEY,c.toString()) }
            }
            h.delete("answers/$name",sha)
            clips["$id.bin"]?.let { h.delete("clips/$id.bin",it) }
            if(id in byId) { answered++;done+=id }
        }
        // Then the old and the unknown: a clip older than KEEP_MS, or one the phone has no record of (after an hour).
        for((name,sha) in clips) {
            val id=name.removeSuffix(".bin");if(id in done) continue
            val e=byId[id]
            if(e==null || now-e.optLong("atMs",now)>=KEEP_MS) { h.delete("clips/$name",sha);done+=id;if(e!=null) expired++ }
        }
        val onServer=clips.keys.map { it.removeSuffix(".bin") }.toSet()
        val keep=live(s).filter { it.optString("id") !in done && (it.optString("id") in onServer || now-it.optLong("atMs",now)<3_600_000L) }
        // Nothing waiting: the branch goes too (its commits become unreachable).
        if(keep.isEmpty() && h.branchExists() && h.list("clips").isEmpty() && h.list("answers").isEmpty()) h.deleteBranch()
        settings.update { val c=parse(it.optString(KEY))
            val ids=keep.map { e -> e.optString("id") }.toSet()
            c.put("live",JSONArray(live(c).filter { e -> e.optString("id") in ids || now-e.optLong("atMs",now)<3_600_000L }))
            add(c,"answered",answered.toLong());add(c,"applied",applied.toLong());add(c,"expired",expired.toLong());c.remove("lastCode")
            it.put(KEY,c.toString()) }
        val pending=keep.size
        val oldest=keep.minOfOrNull { it.optLong("atMs",now) }
        store?.let { runCatching { it.replace(STATUS_PATH,JSONObject().put("on",true).put("pending",pending)
            .put("oldestH",oldest?.let { o -> (now-o)/3_600_000L } ?: JSONObject.NULL).put("atMs",now).toString()) } }
        queue(app)
    }.onFailure { e -> runCatching { SecureSettings(app).update { val c=parse(it.optString(KEY));c.put("lastCode",code(e));it.put(KEY,c.toString()) } } } }

    /** v6.1: the kinds the shadow sends (quick pairs and number checks). */
    val QUICK_KINDS=setOf("quick","quickNumber","quickTask")
    /** Known before it is on the server (review M2): a sweep in between neither deletes it as unknown nor drops the branch. */
    fun register(settings:SecureSettings,id:String,at:Long,kind:String) = settings.update { o -> val c=parse(o.optString(KEY))
        val live=c.optJSONArray("live") ?: JSONArray().also { a -> c.put("live",a) }
        live.put(JSONObject().put("id",id).put("atMs",at).put("kind",kind));o.put(KEY,c.toString()) }
    fun unregister(settings:SecureSettings,id:String) = settings.update { o -> val c=parse(o.optString(KEY))
        c.put("live",JSONArray(live(c).filter { x -> x.optString("id")!=id }));o.put(KEY,c.toString()) }

    /** A line's clip: the speech piece (silence removed, exactly what the recognizer heard, so the line's times fit) from
     * [CLIP_PAD_MS] before to after the line, at most [maxMs]. (WAV, from ms, to ms on the original recording.) */
    fun lineClip(app:Context,bench:BenchCall,times:NumberGuard.Times,line:Int,maxMs:Long=CLIP_MAX_MS):Triple<ByteArray,Long,Long> {
        val rate=PipelineAudioMath.TARGET_RATE
        val start=times.startsMs[line];val end=maxOf(times.endsMs[line],start+1000)
        var best:Triple<ByteArray,Long,Long>?=null
        // The times are on the audio as the transcript's own setting cut it (v6.4): an unknown setting cannot be clipped.
        val st=kr.callbrief.pipeline.shadow.ShadowCandidates.profile(times.profile) ?: error("REVIEW_PROFILE")
        BenchAudio.read(app,bench).use { input -> PipelineAudioDecoder(speechFloor=st.floor,loudShare=st.loudShare,noiseMul=st.noiseMul).decode(input,bench.mime) { _,offset,pcm ->
            val pieceEnd=offset+pcm.size*1000L/rate
            if(best==null && start>=offset && start<pieceEnd) {
                val fromMs=(start-offset-CLIP_PAD_MS).coerceAtLeast(0)
                val toMs=minOf(end-offset+CLIP_PAD_MS,fromMs+maxMs)
                val a=(fromMs*rate/1000).toInt().coerceIn(0,pcm.size);val z=(toMs*rate/1000).toInt().coerceIn(a,pcm.size)
                best=Triple(wav(pcm,a,z),offset+fromMs,offset+toMs)
            }
        } }
        return best ?: error("REVIEW_NO_PIECE")
    }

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
                val itemId=applied.firstOrNull { a -> a.applied && a.title==t.title }?.itemId ?: t.taskId
                ReviewPick.Task(itemId,t.title,t.owner,t.quote,t.tentative,t.guard,t.quoteFuzzy) }
            b to ReviewPick.Call(b.key,row.startedMs,row.durationMs,lines,times,tasks,ReviewPick.heard(rec.analysis?.corrected))
        }
    }

    /** The clip's plaintext JSON: what the reviewer needs to answer, nothing else. No phone number, no file name. */
    fun meta(id:String,item:ReviewPick.Item,who:String,from:Int,to:Int,clipFromMs:Long,clipToMs:Long):JSONObject {
        val c=item.call
        fun task(t:ReviewPick.Task)=JSONObject().put("itemId",t.itemId ?: JSONObject.NULL).put("title",t.title).put("owner",t.owner).put("quote",t.quote)
        return JSONObject().put("schema","ieum.review.v1").put("app",kr.callbrief.BuildConfig.VERSION_NAME).put("id",id).put("kind",item.kind.code)
            .put("call",JSONObject().put("at",WHEN.format(Instant.ofEpochMilli(c.atMs).atZone(KST))).put("durationS",c.durationMs/1000).put("who",who))
            .put("lines",JSONArray().apply { for(i in from until to) put(c.lines[i]) })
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

    /** The heartbeat's `review{on,keyed,sent,answered,applied,expired,live,lastCode}`; null while never on. Counts only. */
    fun heartbeat(snapshot:JSONObject):JSONObject? = runCatching {
        val s=parse(snapshot.optString(KEY));val cfg=ReviewConfig.stored(snapshot)
        if(!cfg.on && s.length()==0) return@runCatching null
        JSONObject().put("on",cfg.on).put("keyed",kr.callbrief.BuildConfig.IEUM_REVIEW_KEY.isNotBlank()).put("sent",s.optLong("sent_total",0))
            .put("random",s.optLong("random_total",0)).put("answered",s.optLong("answered",0)).put("applied",s.optLong("applied",0))
            .put("expired",s.optLong("expired",0)).put("live",live(s).size).put("failed",s.optLong("failed",0))
            .put("lastCode",s.optString("lastCode").takeIf { s.has("lastCode") && CODE.matches(it) } ?: JSONObject.NULL)
    }.getOrNull()
}

/** Makes today's clips, on the charger and Wi-Fi only (like the samples), never during a call or a transcription run. */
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
        val s0=Review.parse(settings.snapshot().optString(Review.KEY))
        val doneToday=if(s0.optString("day")==today) s0.optInt("dayCount",0) else 0
        val left=cfg.perDay-doneToday
        if(left<=0) return Result.success()
        val randomLeft=(cfg.randomPerDay-(if(s0.optString("day")==today) s0.optInt("dayRandom",0) else 0)).coerceAtLeast(0)
        val pairs=runCatching { Review.calls(app,now) }.getOrElse { return Result.retry() }
        val byKey=pairs.associate { it.second.key to it.first }
        val sentKeys=Review.sent(s0)
        val items=ReviewPick.day(pairs.map { it.second },pairs.flatMap { (_,c) -> listOf("${c.key}#whole")+c.lines.indices.map { "${c.key}#$it" } }
            .filter { Review.hash(it) in sentKeys }.toSet(),left,randomLeft.coerceAtMost(left),SecureRandom())
        val store=kr.callbrief.IeumApplication.store(app)
        for(item in items) {
            if(isStopped) break
            val b=BatterySnapshot.read(app)
            if(!b.isPlugged || b.inCall || Bench.transcriptionBusy(app)) break
            if(!ReviewConfig.stored(settings.snapshot()).on) break
            val bench=byKey[item.call.key] ?: continue
            try {
                val id=Review.randomId()
                val who=runCatching { store.record(item.call.key)?.displayName }.getOrNull() ?: "상대"
                val (wav,from,to)=clip(app,bench,item)
                val window=if(item.line<0) 0 to item.call.lines.size else (item.line-2).coerceAtLeast(0) to (item.line+3).coerceAtMost(item.call.lines.size)
                val meta=Review.meta(id,item,who,window.first,window.second,from,to)
                val at=System.currentTimeMillis()
                // Known before it is on the server (review M2): a sweep in between neither deletes it as unknown nor drops the branch.
                settings.update { o -> val c=Review.parse(o.optString(Review.KEY))
                    val live=c.optJSONArray("live") ?: JSONArray().also { a -> c.put("live",a) }
                    live.put(JSONObject().put("id",id).put("atMs",at).put("kind",item.kind.code));o.put(Review.KEY,c.toString()) }
                try {
                    hub.ensureBranch()
                    hub.putBytes("clips/$id.bin",ReviewCrypto.seal(key,ReviewCrypto.pack(meta.toString(),wav)))
                } catch(e:Exception) {
                    settings.update { o -> val c=Review.parse(o.optString(Review.KEY))
                        c.put("live",JSONArray(Review.live(c).filter { x -> x.optString("id")!=id }));o.put(Review.KEY,c.toString()) }
                    throw e
                }
                settings.update { o -> val c=Review.parse(o.optString(Review.KEY))
                    if(c.optString("day")!=today) { c.put("day",today).put("dayCount",0).put("dayRandom",0) }
                    c.put("dayCount",c.optInt("dayCount",0)+1);if(item.random) c.put("dayRandom",c.optInt("dayRandom",0)+1)
                    c.put("sent_total",c.optLong("sent_total",0)+1);if(item.random) c.put("random_total",c.optLong("random_total",0)+1)
                    val sent=Review.sent(c).toList().filter { it!=Review.hash(item.key) }+Review.hash(item.key)
                    c.put("sent",JSONArray(sent.takeLast(Review.SENT_KEEP)));c.remove("lastCode")
                    o.put(Review.KEY,c.toString()) }
            } catch(e:Exception) {
                settings.update { o -> val c=Review.parse(o.optString(Review.KEY));c.put("failed",c.optLong("failed",0)+1).put("lastCode",Review.code(e))
                    // A clip that cannot be made is not tried again.
                    val sent=Review.sent(c).toList()+Review.hash(item.key);c.put("sent",JSONArray(sent.takeLast(Review.SENT_KEEP)));o.put(Review.KEY,c.toString()) }
            }
        }
        return Result.success()
    }

    /** The clip's WAV and its place in the recording. A line: the speech piece (silence removed, exactly what the recognizer
     * heard, so the line's times fit) from [Review.CLIP_PAD_MS] before to after the line, at most [Review.CLIP_MAX_MS]. A whole
     * call: the full recording, silence kept. */
    private fun clip(app:Context,bench:BenchCall,item:ReviewPick.Item):Triple<ByteArray,Long,Long> {
        if(item.line<0) {
            val f=java.io.File(app.noBackupFilesDir,"review-whole.wav")
            try { val ms=BenchAudio.read(app,bench).use { kr.callbrief.pipeline.bench.Samples.writeWav(it,f) };return Triple(f.readBytes(),0L,ms) }
            finally { f.delete() }
        }
        return Review.lineClip(app,bench,item.call.times ?: error("REVIEW_NO_TIMES"),item.line)
    }

    companion object {
        const val UNIQUE="ieum.review.clips"
        fun enqueue(app:Context)=runCatching { WorkManager.getInstance(app).enqueueUniqueWork(UNIQUE,ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ReviewWork>().setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiredNetworkType(NetworkType.UNMETERED).build()).build()) }
    }
}
