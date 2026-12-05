package kr.callbrief.pipeline.shadow

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import kr.callbrief.AndroidWhisperEngine
import kr.callbrief.SecureSettings
import kr.callbrief.pipeline.BatterySnapshot
import kr.callbrief.pipeline.CallTranscript
import kr.callbrief.pipeline.PipelineAudioDecoder
import kr.callbrief.pipeline.PipelineAudioMath
import kr.callbrief.pipeline.PipelineModelManager
import kr.callbrief.pipeline.PipelineSpeechAssembler
import kr.callbrief.pipeline.PipelineSpeechPlan
import kr.callbrief.pipeline.PipelineSettingsKeys
import kr.callbrief.pipeline.PowerPolicy
import kr.callbrief.pipeline.PowerStats
import kr.callbrief.pipeline.TranscriptClean
import kr.callbrief.pipeline.TranscriptionThreads
import kr.callbrief.pipeline.WhisperCallTranscriber
import kr.callbrief.pipeline.bench.Bench
import kr.callbrief.pipeline.bench.BenchAudio
import kr.callbrief.pipeline.bench.BenchCall
import kr.callbrief.pipeline.bench.BenchGate
import kr.callbrief.pipeline.bench.BenchWork
import kr.callbrief.pipeline.review.GitHubReviewHub
import kr.callbrief.pipeline.review.Review
import kr.callbrief.pipeline.review.ReviewConfig
import kr.callbrief.pipeline.review.ReviewCrypto
import kr.callbrief.pipeline.review.ReviewHub
import kr.callbrief.pipeline.review.ReviewPick
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/** v6.1 (DESIGN v6.5 2-1, plan 7절): the night's shadow. On the charger, out of a call, while the app's own transcription is idle
 * and nothing waits for it: short work calls of the last 36 hours are transcribed twice from the vault's original, both sides
 * fresh with the same threads (A/A, or current vs candidate), the places where the two differ are found, and at most one main
 * pair and one number pair per call go to the reviewer sealed, sides at random, the candidate's side never in the clip.
 * Then the number quick check of the day. Nothing goes to the phone's database; the state is numbers and random ids. */
class ShadowWork(context:Context,params:WorkerParameters):Worker(context,params) {
    @Volatile private var engine:AndroidWhisperEngine?=null
    @Volatile private var gateCode:String?=null
    override fun onStopped() { runCatching { engine?.cancel() };super.onStopped() }
    private fun stopped()=isStopped || gateCode!=null

    override fun doWork():Result {
        val app=applicationContext
        val settings=SecureSettings(app)
        val snap=settings.snapshot()
        val cfg=ShadowConfig.stored(snap)
        val key=Review.reviewerKey()
        if(!cfg.on || !ReviewConfig.stored(snap).on || key==null) return Result.success()
        val hub=GitHubReviewHub.make() ?: return Result.success()
        if(Bench.config(snap).first.on) return Result.success() // the engine bench has the phone tonight
        BenchWork.now(app)?.let { code -> Shadow.update(settings) { Shadow.add(Shadow.sub(it,"counts"),"skip_$code") };return Result.success() }
        val began=System.currentTimeMillis()
        val r=SecureRandom()
        val watcher=Watcher(app).also { it.start() }
        try {
            // Pairs first (they hold the day's quota); the number check has its own draw and is never cut by that quota.
            calls(app,settings,cfg,hub,key,began,r)
            numbers(app,settings,cfg,hub,key,began,r)
            tasks(app,settings,cfg,hub,key,began,r)
        } catch(e:Exception) {
            Shadow.update(settings) { it.put("lastCode",Review.code(e));Shadow.add(Shadow.sub(it,"counts"),"failed") }
        } finally { watcher.stop() }
        gateCode?.let { c -> Shadow.update(settings) { Shadow.add(Shadow.sub(it,"counts"),"stop_$c") } }
        return Result.success()
    }

    private fun sentToday(s:JSONObject,today:String)=if(s.optString("day")==today) s.optInt("dayQuick",0) else 0
    private fun noteSent(settings:SecureSettings,today:String) = Shadow.update(settings) { s ->
        if(s.optString("day")!=today) { s.put("day",today).put("dayQuick",0) };s.put("dayQuick",s.optInt("dayQuick",0)+1);Shadow.add(Shadow.sub(s,"counts"),"sent") }

    /** Seals and uploads one clip; the pending record (what the answer will mean) is written first, like the review's M2. */
    private fun send(settings:SecureSettings,hub:ReviewHub,key:java.security.PublicKey,kind:String,meta:JSONObject,wav:ByteArray,pending:JSONObject) {
        val id=meta.getString("id");val at=System.currentTimeMillis()
        Shadow.update(settings) { s -> Shadow.sub(s,"pending").put(id,pending.put("atMs",at)) }
        Review.register(settings,id,at,kind)
        try { hub.ensureBranch();hub.putBytes("clips/$id.bin",ReviewCrypto.seal(key,ReviewCrypto.pack(meta.toString(),wav))) }
        catch(e:Exception) { Review.unregister(settings,id);Shadow.update(settings) { s -> s.optJSONObject("pending")?.remove(id) };throw e }
    }

    private fun meta(id:String,kind:String,call:ReviewPick.Call,who:String,fromMs:Long,toMs:Long,silenceRemoved:Boolean)=JSONObject()
        .put("schema","ieum.review.v1").put("app",kr.callbrief.BuildConfig.VERSION_NAME).put("id",id).put("kind",kind)
        .put("call",JSONObject().put("at",WHEN.format(Instant.ofEpochMilli(call.atMs).atZone(KST))).put("durationS",call.durationMs/1000).put("who",who))
        .put("clip",JSONObject().put("rate",PipelineAudioMath.TARGET_RATE).put("fromMs",fromMs).put("toMs",toMs).put("silenceRemoved",silenceRemoved))

    // ---- the number quick check (once per call, every work call of the last 36 hours) -------------------------------------
    private fun numbers(app:Context,settings:SecureSettings,cfg:ShadowConfig,hub:ReviewHub,key:java.security.PublicKey,began:Long,r:java.util.Random) {
        if(!cfg.numbers) return
        val now=System.currentTimeMillis()
        val done=Shadow.strings(Shadow.state(settings).optJSONArray("ncDone")).toSet()
        val store=kr.callbrief.IeumApplication.store(app)
        val calls=Review.calls(app,now).filter { (b,c) -> now-c.atMs<Shadow.WINDOW_MS && Review.hash("nc|"+b.key) !in done }.shuffled(r)
        for((bench,call) in calls) {
            if(stopped() || System.currentTimeMillis()-began>=RUN_MS) return
            val b0=BatterySnapshot.read(app);if(!b0.isPlugged || b0.inCall) return
            val times=call.times
            val draws=times?.let { Shadow.numberDraw(it.numberP,it.uncertain.keys,cfg.numC,r) } ?: emptyList()
            val callId=Review.randomId(r)
            // The draw is fixed now and every drawn line is written down: one that cannot be sent is kept as not sent (-2) with its
            // pi, so the estimate treats it as a non-response instead of losing it (plan 7절: never cut after the draw).
            Shadow.update(settings) { s -> Shadow.pushCapped(s,"ncDone",Review.hash("nc|"+bench.key),Shadow.KEEP_DONE)
                Shadow.add(Shadow.sub(s,"nc"),"calls");Shadow.add(Shadow.sub(s,"nc"),"lines",(times?.numberP?.size ?: 0).toLong());Shadow.add(Shadow.sub(s,"nc"),"drawn",draws.size.toLong()) }
            for((line,pi) in draws) {
                val sent=times!=null && !stopped() && runCatching {
                    val (wav,from,to)=Review.lineClip(app,bench,times,line)
                    val id=Review.randomId(r)
                    val who=runCatching { store.record(call.key)?.displayName }.getOrNull() ?: "상대"
                    val m=meta(id,"quickNumber",call,who,from,to,true).put("lines",JSONArray().put(call.lines[line])).put("focus",0)
                    send(settings,hub,key,"quickNumber",m,wav,JSONObject().put("type","nc").put("pi",pi).put("c",callId))
                }.onFailure { e -> Shadow.update(settings) { it.put("lastCode",Review.code(e)) } }.isSuccess
                if(!sent) Shadow.update(settings) { s -> Shadow.pushCapped(s,"numbers",JSONArray().put(Math.round(pi*1000)/1000.0).put(-2).put(callId),Shadow.KEEP_NUMBERS)
                    Shadow.add(Shadow.sub(s,"nc"),"notSent") }
                else Shadow.update(settings) { s -> Shadow.add(Shadow.sub(s,"nc"),"sent") }
            }
        }
    }

    // ---- v6.2: the extraction shadow's disagreements (DESIGN v6.5 2-3, plan 7절) ----------------------------------------------
    /** Reads the routine's files on the mailbox's `shadow` branch (docs/routines/shadow.md), finds per request the tasks the two
     * runs disagree on, and sends at most one per request, uniformly among its disagreements, sides at random, the sound around
     * the task's quote. Own daily cap ([TASK_PER_DAY]), so it never takes the transcription pairs' quota. */
    private fun tasks(app:Context,settings:SecureSettings,cfg:ShadowConfig,hub:ReviewHub,key:java.security.PublicKey,began:Long,r:java.util.Random) {
        if(!cfg.tasks) return
        val src=shadowHub() ?: return
        val now=System.currentTimeMillis();val today=Shadow.day(now)
        fun capped():Boolean { val st=Shadow.state(settings);return (if(st.optString("xDay")==today) st.optInt("xSent",0) else 0)>=TASK_PER_DAY }
        fun count(k:String) = Shadow.update(settings) { s -> Shadow.add(Shadow.sub(Shadow.sub(s,"x"),"counts"),k) }
        // Done is kept per request (path#index) and written only once that request is settled: a stop, the cap, a failed fetch or
        // a failed send leaves it for the next run instead of losing it (the verdict needs every pair it can get).
        fun settle(k:String) = Shadow.update(settings) { s -> Shadow.pushCapped(s,"xDone",k,Shadow.KEEP_DONE) }
        if(capped()) return
        val done=Shadow.strings(Shadow.state(settings).optJSONArray("xDone")).toSet()
        val days=(1..3).map { Shadow.day(now-it*86_400_000L) }
        val files=days.flatMap { d -> src.list("shadow/$d").map { "shadow/$d/${it.first}" } }.filter { "$it#*" !in done }
        if(files.isEmpty()) return
        val calls by lazy { Review.calls(app,now).associateBy { (b,_) -> kr.callbrief.pipeline.CallInbox.recordKey(b.key) } }
        val store=kr.callbrief.IeumApplication.store(app)
        for(path in files) {
            if(stopped() || System.currentTimeMillis()-began>=RUN_MS || capped()) return
            val text=src.getText(path) // a failed fetch throws: the run ends, nothing is marked
            val doc=runCatching { JSONObject(text) }.getOrNull()
            // Only the candidates the app knows: a name from the branch never becomes a tally key by itself.
            val arm=doc?.optString("arm");val candName=doc?.optString("cand")
            if(doc==null || doc.optString("schema")!="ieum.shadow.extract.v1" || arm !in setOf("aa","cand") || (arm=="cand" && candName !in EXTRACT_CANDIDATES)) {
                count("badFile");settle("$path#*");continue }
            val tallyKey="x:"+if(arm=="cand") candName else ShadowCandidates.AA
            val items=doc.optJSONArray("items") ?: JSONArray()
            for(i in 0 until items.length()) {
                val itemKey="$path#$i"
                if(itemKey in done) continue
                if(stopped() || capped()) return
                val item=items.optJSONObject(i) ?: run { settle(itemKey);null } ?: continue
                val a=item.optJSONObject("a");val b=item.optJSONObject("b")
                val regions=ShadowTasks.regions(a,b)
                val found=calls[item.optString("id")]
                // Only differences whose evidence can be found in the call's lines can be heard; the draw is among those, so a
                // missing quote is never dropped after the draw (an invented quote, the likeliest to be missing, is counted apart).
                val quoteA=r.nextBoolean()
                val heard=found?.second?.let { c -> regions.mapNotNull { g -> ReviewPick.lineOf(c.lines,g.quote(quoteA)).takeIf { it>=0 }?.let { g to it } } } ?: emptyList()
                val callId=Review.randomId(r)
                Shadow.update(settings) { s -> val x=Shadow.sub(s,"x");val c=Shadow.sub(x,"counts");Shadow.add(c,"items")
                    if(regions.isNotEmpty()) Shadow.add(c,"diverged")
                    if(found==null && regions.isNotEmpty()) Shadow.add(c,"noCall")
                    for(g in regions) if(found!=null && heard.none { it.first==g }) Shadow.add(Shadow.sub(x,"noLine"),g.kind.code)
                    // [key, regions, aOnly, bOnly, differ, chased differs, call id]
                    Shadow.pushCapped(s,"xItems",JSONArray().put(tallyKey).put(regions.size).put(regions.count { g -> g.kind==ShadowTasks.Kind.A_ONLY })
                        .put(regions.count { g -> g.kind==ShadowTasks.Kind.B_ONLY }).put(regions.count { g -> g.kind==ShadowTasks.Kind.DIFFER })
                        .put(if(ShadowTasks.chasedDiffers(a,b)) 1 else 0).put(callId),Shadow.KEEP_CALLS) }
                val times=found?.second?.times
                if(heard.isEmpty() || times==null) { settle(itemKey);continue }
                val (bench,call)=found ?: continue
                val (g,line)=heard[r.nextInt(heard.size)];val pi=1.0/heard.size
                val bt=BatterySnapshot.read(app);if(!bt.isPlugged || bt.inCall) return
                // A network failure leaves the request for the next run; any other failure is this request's alone (it would fail
                // the same way every run), so it is written down and settled.
                try {
                    val (wav,from,to)=Review.lineClip(app,bench,times,line)
                    // a is the current procedure, b the candidate (in the A/A arm, the other draw standing in for it).
                    val candLeft=r.nextBoolean()
                    val cur=ShadowTasks.describe(g.a);val cand=ShadowTasks.describe(g.b)
                    val (left,right)=if(candLeft) cand to cur else cur to cand
                    val id=Review.randomId(r)
                    val who=runCatching { store.record(call.key)?.displayName }.getOrNull() ?: "상대"
                    val m=meta(id,"quickTask",call,who,from,to,true).put("quick",JSONObject().put("left",left).put("right",right).put("said",call.lines[line]))
                    val oneSided=when(g.kind) { ShadowTasks.Kind.A_ONLY -> "cur";ShadowTasks.Kind.B_ONLY -> "cand";else -> "" }
                    send(settings,hub,key,"quickTask",m,wav,JSONObject().put("type","task").put("key",tallyKey).put("candLeft",candLeft).put("pi",pi)
                        .put("repeat",false).put("of","").put("c",callId).put("kind",g.kind.code).put("oneSided",oneSided))
                    Shadow.update(settings) { s -> if(s.optString("xDay")!=today) s.put("xDay",today).put("xSent",0);s.put("xSent",s.optInt("xSent",0)+1)
                        Shadow.add(Shadow.sub(Shadow.sub(s,"x"),"counts"),"sent") }
                } catch(e:java.io.IOException) { throw e }
                catch(e:Exception) { if(stopped()) return;count("failed");Shadow.update(settings) { it.put("lastCode",Review.code(e)) } }
                settle(itemKey)
            }
            settle("$path#*")
        }
    }
    /** Read-only view of the routine's branch; the phone never writes there. Swappable in tests. */
    internal var shadowHub:()->ReviewHub? = { GitHubReviewHub.make(branch=EXTRACT_BRANCH) }

    // ---- the shadow pairs -------------------------------------------------------------------------------------------------
    private class Side(val setting:ShadowCandidates.Setting) { val pieces=ArrayList<Piece>();var plan:PipelineSpeechPlan?=null }
    /** One piece the recognizer hears and how its samples map back onto the recording ([parts] null: one stretch from [originMs]). */
    private class Piece(val originMs:Long,val pcm:FloatArray,val parts:List<PipelineSpeechPlan.Part>?)

    private fun calls(app:Context,settings:SecureSettings,cfg:ShadowConfig,hub:ReviewHub,key:java.security.PublicKey,began:Long,r:java.util.Random) {
        val cand=cfg.candidate ?: return
        val now=System.currentTimeMillis();val today=Shadow.day(now);val night=Shadow.nightKey(now)
        val done=Shadow.strings(Shadow.state(settings).optJSONArray("done")).toSet()
        val model=PipelineModelManager(app);val file=model.verifiedModelFile() ?: return
        val store=kr.callbrief.IeumApplication.store(app)
        val calls=Review.calls(app,now).filter { (b,c) -> c.durationMs in Shadow.MIN_MS..Shadow.MAX_MS && now-c.atMs<Shadow.WINDOW_MS && Review.hash("sh|"+b.key) !in done }.shuffled(r)
        val full=BatterySnapshot.read(app).pct>=80
        val limitMs=(if(full) cfg.minFull else cfg.min)*60_000L
        val rate=PowerStats.rate(PowerStats.parse(settings.snapshot().optString(PipelineSettingsKeys.TRANSCRIPTION_POWER)),TranscriptionThreads.current(app))
        for((bench,call) in calls) {
            if(stopped()) return
            if(sentToday(Shadow.state(settings),today)>=cfg.perDay) return
            val s=Shadow.state(settings)
            val used=s.optJSONObject("night")?.takeIf { it.optString("key")==night }?.optLong("ms",0) ?: 0L
            // Expected work: both sides, by the app's own measured rate per encoder window (with its margin). A call that cannot fit
            // in one run (WorkManager's ~10 minutes) is left out and counted: the shadow's frame is the calls it can finish.
            val expect=2*PowerPolicy.expectedPieceMs(call.durationMs,rate)
            if(expect>RUN_MS) { markDone(settings,bench,"tooSlow");continue }
            if(used+expect>limitMs) { Shadow.update(settings) { Shadow.add(Shadow.sub(it,"counts"),"budget") };return }
            if(System.currentTimeMillis()-began+expect>RUN_MS) { later(app);return }
            val t0=System.currentTimeMillis()
            try { one(app,settings,cfg,cand,hub,key,bench,call,file,model,store,r,today) }
            catch(e:Exception) {
                // A stop (unplugged, a call, the app's transcription) leaves the call for later; any other failure is that call's
                // alone: written down once and not tried again (it would fail the same way every night for 36 hours).
                if(stopped()) return
                markDone(settings,bench,"failed");Shadow.update(settings) { it.put("lastCode",Review.code(e)) }
            }
            finally { val ms=System.currentTimeMillis()-t0
                Shadow.update(settings) { x -> val n=x.optJSONObject("night")?.takeIf { it.optString("key")==night } ?: JSONObject().put("key",night).put("ms",0L);n.put("ms",n.optLong("ms",0)+ms);x.put("night",n) } }
        }
    }

    private fun markDone(settings:SecureSettings,bench:BenchCall,why:String) = Shadow.update(settings) { s ->
        Shadow.pushCapped(s,"done",Review.hash("sh|"+bench.key),Shadow.KEEP_DONE);Shadow.add(Shadow.sub(s,"counts"),why) }

    private fun one(app:Context,settings:SecureSettings,cfg:ShadowConfig,cand:ShadowCandidates.Setting,hub:ReviewHub,key:java.security.PublicKey,
                    bench:BenchCall,call:ReviewPick.Call,file:java.io.File,model:PipelineModelManager,store:kr.callbrief.pipeline.CallRecordStore,r:java.util.Random,today:String) {
        // The original, whole (3 minutes at most: under 3M samples), as the decoder's raw two-minute chunks.
        val raw=ArrayList<Pair<Long,FloatArray>>()
        BenchAudio.read(app,bench).use { input -> PipelineAudioDecoder().decodeRaw(input) { ms,x,from,to -> raw+=ms to x.copyOfRange(from,to) } }
        if(raw.isEmpty()) { markDone(settings,bench,"empty");return }
        val arm=Shadow.arm(cfg.cand,r)
        val cur=Side(ShadowCandidates.BASE);val other=Side(if(arm==Shadow.Arm.AA) ShadowCandidates.BASE else cand)
        for(side in listOf(cur,other)) side.plan=plan(raw,side)
        // A candidate that keeps exactly the same speech gives the same text: no Whisper. The estimate is over the calls the
        // candidate changes, and the A/A arm is held to the same calls (its own candidate plan is made only to check that).
        val changes=cfg.cand==ShadowCandidates.AA || !cur.plan!!.sameAs(if(arm==Shadow.Arm.CAND) other.plan!! else plan(raw,Side(cand)))
        if(!changes) {
            markDone(settings,bench,"samePlan")
            Shadow.update(settings) { s -> Shadow.pushCapped(s,"calls",JSONArray().put(if(arm==Shadow.Arm.AA) ShadowCandidates.AA else cfg.cand).put(1),Shadow.KEEP_CALLS) }
            return
        }
        // Both sides fresh, same threads, one model load; which side goes first is random (heat, cache).
        val threads=TranscriptionThreads.current(app)
        val e=AndroidWhisperEngine(app).also { engine=it }
        val texts=HashMap<Side,List<ShadowDiff.Line>>();val nsw=HashMap<Side,Int>();val fb=HashMap<Side,Long>()
        val order=if(r.nextBoolean()) listOf(cur,other) else listOf(other,cur)
        try {
            WhisperCallTranscriber(e,model,threadCount=threads,pieceStats={ st -> current?.let { s -> fb[s]=(fb[s] ?: 0L)+(st.timings?.optLong("fallbackP",0) ?: 0L)+(st.timings?.optLong("fallbackH",0) ?: 0L) } })
                .open(file) { stopped() }.use { session ->
                    for(side in order) {
                        current=side;session.nextRecording()
                        val segs=ArrayList<CallTranscript.Segment>()
                        for(p in side.pieces) {
                            if(stopped()) throw IllegalStateException("SHADOW_STOPPED")
                            if(p.pcm.size<1600) continue
                            segs+=session.transcribe(p.pcm) { stopped() }.map { sg -> sg.copy(startMs=map(p,sg.startMs),endMs=map(p,sg.endMs)) }
                        }
                        nsw[side]=AndroidWhisperEngine.noSpeechWindows(segs)
                        texts[side]=TranscriptClean.clean(segs).segments.filter { it.text.isNotBlank() }.map { ShadowDiff.Line(it.startMs,it.endMs,it.text) }
                    }
                }
        } finally { current=null;engine=null }
        val result=ShadowDiff.diff(texts.getValue(cur),texts.getValue(other))
        val kinds=result.regions.groupingBy { if(it.number) "number" else it.kind.code }.eachCount()
        fun kn(k:String)=kinds[k] ?: 0
        val tallyKey=if(arm==Shadow.Arm.AA) ShadowCandidates.AA else cfg.cand
        val callId=Review.randomId(r)
        Shadow.update(settings) { s ->
            Shadow.pushCapped(s,"done",Review.hash("sh|"+bench.key),Shadow.KEEP_DONE)
            val c=Shadow.sub(s,"counts");Shadow.add(c,"calls");if(result.regions.isNotEmpty()) Shadow.add(c,"diverged");if(result.tooLong) Shadow.add(c,"tooManyLetters")
            for((k,n) in kinds) Shadow.add(Shadow.sub(s,"regions"),k,n.toLong())
            // [key, samePlan, number, aOnly(cur only), bOnly(other only), differ, noSpeechWin cur, other, fallbacks cur, other, call id]
            Shadow.pushCapped(s,"calls",JSONArray().put(tallyKey).put(0).put(kn("number")).put(kn("aOnly")).put(kn("bOnly")).put(kn("differ"))
                .put(nsw[cur] ?: 0).put(nsw[other] ?: 0).put(fb[cur] ?: 0).put(fb[other] ?: 0).put(callId),Shadow.KEEP_CALLS)
        }
        if(result.regions.isEmpty()) return
        val whole=FloatArray(raw.sumOf { it.second.size }).also { a -> var at=0;for((_,x) in raw) { System.arraycopy(x,0,a,at,x.size);at+=x.size } }
        val who=runCatching { store.record(call.key)?.displayName }.getOrNull() ?: "상대"
        var mainId=""
        for(p in Shadow.pick(result.regions,r)) {
            if(stopped() || sentToday(Shadow.state(settings),today)>=cfg.perDay) return
            val b=BatterySnapshot.read(app);if(!b.isPlugged || b.inCall) return
            val g=p.region
            val rate=PipelineAudioMath.TARGET_RATE
            val mid=(g.fromMs+g.toMs)/2
            val fromMs=(g.fromMs-Shadow.CLIP_PAD_MS).coerceAtLeast(0).let { f -> if(g.toMs+Shadow.CLIP_PAD_MS-f>Shadow.CLIP_MAX_MS) (mid-Shadow.CLIP_MAX_MS/2).coerceAtLeast(0) else f }
            val toMs=minOf(g.toMs+Shadow.CLIP_PAD_MS,fromMs+Shadow.CLIP_MAX_MS)
            val a=(fromMs*rate/1000).toInt().coerceIn(0,whole.size);val z=(toMs*rate/1000).toInt().coerceIn(a,whole.size)
            if(z-a<rate/2) continue
            val curText=g.a;val candText=g.b
            val (left,right)=if(p.candLeft) candText to curText else curText to candText
            val id=Review.randomId(r)
            if(p.type=="main" && !p.repeat) mainId=id
            val m=meta(id,"quick",call,who,fromMs,toMs,false).put("quick",JSONObject().put("left",left).put("right",right).put("before",g.before).put("after",g.after))
            val oneSided=when(g.kind) { ShadowDiff.Kind.A_ONLY -> "cur";ShadowDiff.Kind.B_ONLY -> "cand";else -> "" }
            send(settings,hub,key,"quick",m,Review.wav(whole,a,z),JSONObject().put("type",p.type).put("key",tallyKey).put("candLeft",p.candLeft).put("pi",p.pi)
                .put("repeat",p.repeat).put("of",if(p.repeat) mainId else "").put("c",callId).put("kind",if(g.number) "number" else g.kind.code).put("oneSided",oneSided))
            noteSent(settings,today)
        }
    }
    @Volatile private var current:Side?=null

    /** The side's speech plan over the raw chunks and its pieces, exactly as the app's decoder would cut them for this setting. */
    private fun plan(raw:List<Pair<Long,FloatArray>>,side:Side):PipelineSpeechPlan {
        val plan=PipelineSpeechPlan(floor=side.setting.floor,loudShare=side.setting.loudShare,noiseMul=side.setting.noiseMul)
        for((ms,x) in raw) plan.add(ms,x,0,x.size)
        if(!plan.applies()) { for((ms,x) in raw) side.pieces+=Piece(ms,x,null);return plan }
        var parts:List<PipelineSpeechPlan.Part>?=null
        val asm=PipelineSpeechAssembler(plan,emit={ ms,x -> side.pieces+=Piece(ms,x,parts?.let { ps -> ps.map { p -> PipelineSpeechPlan.Part(p.chunk,p.from,p.to) } }) },parts={ parts=it })
        raw.forEachIndexed { i,(_,x) -> asm.raw(i,x,0,x.size) }
        asm.finish()
        // Parts are relative to their raw chunk: turn them into original sample positions once, here.
        val starts=raw.map { it.first*PipelineAudioMath.TARGET_RATE/1000 }
        val fixed=side.pieces.map { p -> Piece(p.originMs,p.pcm,p.parts?.map { q -> PipelineSpeechPlan.Part(-1,(starts[q.chunk]+q.from).toInt(),(starts[q.chunk]+q.to).toInt()) }) }
        side.pieces.clear();side.pieces+=fixed
        return plan
    }
    /** A time inside [p] (ms from its start, on the shortened audio) on the original recording. */
    private fun map(p:Piece,ms:Long):Long {
        val parts=p.parts ?: return p.originMs+ms
        var s=ms*PipelineAudioMath.TARGET_RATE/1000
        for(q in parts) { val len=(q.to-q.from).toLong();if(s<len) return (q.from+s)*1000/PipelineAudioMath.TARGET_RATE;s-=len }
        return parts.lastOrNull()?.let { it.to.toLong()*1000/PipelineAudioMath.TARGET_RATE } ?: (p.originMs+ms)
    }

    /** Ends the piece under way within [POLL_MS] when the phone is unplugged, in a call, hot, or the app's transcription wants it. */
    private inner class Watcher(private val app:Context) {
        @Volatile private var on=true
        private val thread=Thread({
            while(on) {
                runCatching { Thread.sleep(POLL_MS) }
                if(!on) break
                val code=runCatching { val b=BatterySnapshot.read(app);BenchGate.stop(b.isPlugged,b.inCall,b.thermal,Bench.transcriptionBusy(app),null) }.getOrNull()
                if(code!=null) { gateCode=code;runCatching { engine?.cancel() } }
            }
        },"ieum-shadow-watch").apply { isDaemon=true }
        fun start()=thread.start()
        fun stop() { on=false;thread.interrupt() }
    }

    companion object {
        const val UNIQUE="ieum.shadow"
        const val POLL_MS=2_000L
        /** No new call is begun past this much of a run (WorkManager stops a worker at about 10 minutes). */
        const val RUN_MS=6*60_000L
        const val EXTRACT_BRANCH="shadow"
        /** Extraction pairs a day, apart from the transcription pairs' quick.perDay. */
        const val TASK_PER_DAY=3
        /** The extraction candidates the routine may name (docs/routines/shadow.md). */
        val EXTRACT_CANDIDATES=setOf("nomemo")
        private val KST:ZoneId=ZoneId.of("Asia/Seoul")
        private val WHEN=DateTimeFormatter.ofPattern("M/d(E) HH:mm",Locale.KOREAN)
        fun constraints():Constraints=Constraints.Builder().setRequiresCharging(true).build()
        fun enqueue(app:Context)=runCatching { WorkManager.getInstance(app).enqueueUniqueWork(UNIQUE,ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ShadowWork>().setConstraints(constraints()).build()) }
        fun later(app:Context)=runCatching { WorkManager.getInstance(app).enqueueUniqueWork(UNIQUE,ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<ShadowWork>().setConstraints(constraints()).setInitialDelay(2,TimeUnit.MINUTES).build()) }
        fun cancel(app:Context)=runCatching { WorkManager.getInstance(app).cancelUniqueWork(UNIQUE) }
    }
}
