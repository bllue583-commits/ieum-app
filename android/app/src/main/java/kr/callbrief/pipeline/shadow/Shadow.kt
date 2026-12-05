package kr.callbrief.pipeline.shadow

import android.content.Context
import kr.callbrief.SecureSettings
import kr.callbrief.pipeline.CallInboxStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/** v6.1 (DESIGN v6.5 2, plan ieum-impl-v6.1-v6.4 7절): the shadow's choices, its state and its counts. Pure parts first.
 *
 * Each shadowed call is one of two arms, drawn per call: A/A (both sides the current setting, run twice) or the candidate
 * (side "cand" the candidate). A/A also runs during a candidate's weeks (a quarter of the calls): a decoy for the blind
 * reviewer and a same-time control whose win rate must be 0.5. From each call at most one "main" pair (a region without
 * numbers, every such region equally likely) and one "num" pair (the number layer, used only by the number rule) go out;
 * a tenth of the main pairs go out twice with left and right swapped (the reviewer's own agreement). Nothing of the text is
 * kept on the phone: the state holds numbers and random ids only. */
internal object Shadow {
    const val KEY="shadowState"
    const val STATUS_PATH="status/shadow.json"
    const val AA_SHARE=0.25
    const val REPEAT_SHARE=0.1
    const val NUM_MIN_PI=0.05
    /** Calls the shadow looks at: 20 s to 3 min (DESIGN v6.5 2-1), finished within [WINDOW_MS]. */
    const val MIN_MS=20_000L
    const val MAX_MS=180_000L
    const val WINDOW_MS=36*3_600_000L
    const val CLIP_PAD_MS=1_500L
    const val CLIP_MAX_MS=15_000L
    const val KEEP_CALLS=200
    const val KEEP_DONE=600
    const val KEEP_NUMBERS=500
    const val PENDING_MS=8*86_400_000L
    private val KST:ZoneId=ZoneId.of("Asia/Seoul")

    enum class Arm(val code:String) { AA("aa"),CAND("cand") }
    data class Pick(val type:String,val region:ShadowDiff.Region,val candLeft:Boolean,val pi:Double,val repeat:Boolean=false)

    fun arm(cand:String,r:java.util.Random):Arm = if(cand==ShadowCandidates.AA || r.nextDouble()<AA_SHARE) Arm.AA else Arm.CAND

    /** One call's pairs: one main (uniform over the regions without numbers), one of the number layer, and maybe the main again
     * swapped. [pi] is the region's chance within its layer of this call (1/count). */
    fun pick(regions:List<ShadowDiff.Region>,r:java.util.Random):List<Pick> {
        val out=ArrayList<Pick>()
        val plain=regions.filter { !it.number };val nums=regions.filter { it.number }
        if(plain.isNotEmpty()) { val p=Pick("main",plain[r.nextInt(plain.size)],r.nextBoolean(),1.0/plain.size);out+=p
            if(r.nextDouble()<REPEAT_SHARE) out+=p.copy(candLeft=!p.candLeft,repeat=true) }
        if(nums.isNotEmpty()) out+=Pick("num",nums[r.nextInt(nums.size)],r.nextBoolean(),1.0/nums.size)
        return out
    }

    /** The number quick check's draw (DESIGN v6.5 2-2, plan 7절): every line with numbers that was not marked uncertain, each on
     * its own (Poisson sampling) with pi = max(0.05, c*(1-p)), p the line's lowest number-token probability (tenths, mid-bin). */
    fun numberPi(p:Int,c:Double)=maxOf(NUM_MIN_PI,minOf(1.0,c*(1.0-(p.coerceIn(0,9)+0.5)/10.0)))
    fun numberDraw(numberP:Map<Int,Int>,uncertain:Set<Int>,c:Double,r:java.util.Random):List<Pair<Int,Double>> =
        numberP.keys.sorted().filter { it !in uncertain }.mapNotNull { line -> val pi=numberPi(numberP.getValue(line),c);if(r.nextDouble()<pi) line to pi else null }

    /** The shadow's night: a day from noon to noon (KST), so one night's work is one budget. */
    fun nightKey(now:Long):String = Instant.ofEpochMilli(now-12*3_600_000L).atZone(KST).toLocalDate().toString()
    fun day(now:Long):String = Instant.ofEpochMilli(now).atZone(KST).toLocalDate().toString()

    fun parse(text:String?):JSONObject = runCatching { JSONObject(text ?: "") }.getOrNull() ?: JSONObject()
    fun state(settings:SecureSettings)=parse(settings.snapshot().optString(KEY))
    fun update(settings:SecureSettings,change:(JSONObject)->Unit) = settings.update { o -> val s=parse(o.optString(KEY));change(s);o.put(KEY,s.toString()) }
    fun add(o:JSONObject,k:String,n:Long=1) { if(n!=0L) o.put(k,o.optLong(k,0)+n) }
    fun sub(o:JSONObject,k:String)=o.optJSONObject(k) ?: JSONObject().also { o.put(k,it) }
    fun strings(a:JSONArray?)=a?.let { (0 until it.length()).map { i -> it.optString(i) } } ?: emptyList()
    fun pushCapped(o:JSONObject,k:String,v:Any,keep:Int) { val a=o.optJSONArray(k) ?: JSONArray();a.put(v)
        o.put(k,if(a.length()<=keep) a else JSONArray().apply { for(i in a.length()-keep until a.length()) put(a.get(i)) }) }

    /** What a pending pair is (the phone's own record, never the answer file's word). */
    fun pending(s:JSONObject,id:String):JSONObject? = s.optJSONObject("pending")?.optJSONObject(id)

    /** The reviewer's answer to a pair or a number check into the counts (DESIGN v6.5 2-4). Returns true when it was counted.
     * Pairs: "left"/"right" (decisive), "both", "same", "cant". The tally key is "aa" for the A/A arm, else the candidate's
     * name; the number layer and the swapped repeats are counted apart from the main pairs. */
    fun count(s:JSONObject,id:String,answer:JSONObject):Boolean {
        val p=pending(s,id) ?: return false
        val choice=answer.optString("choice")
        val type=p.optString("type")
        val valid=if(type=="nc") choice in setOf("ok","wrong","cant") else choice in setOf("left","right","both","same","cant")
        if(!valid) { add(sub(s,"counts"),"badAnswer");return false } // kept pending: a broken answer does not lose the pair
        s.optJSONObject("pending")?.remove(id)
        if(type=="nc") {
            val r=when(choice) { "ok" -> 1;"wrong" -> 0;else -> -1 }
            pushCapped(s,"numbers",JSONArray().put(Math.round(p.optDouble("pi",1.0)*1000)/1000.0).put(r).put(p.optString("c")),KEEP_NUMBERS)
            val n=sub(s,"nc");add(n,"answered");add(n,when(r) { 1 -> "ok";0 -> "wrong";else -> "cant" })
            return true
        }
        val tally=sub(sub(s,"tally"),p.optString("key"))
        val layer=sub(tally,if(p.optBoolean("repeat")) "repeat" else type)
        val candLeft=p.optBoolean("candLeft")
        val result=when(choice) { "left" -> if(candLeft) "win" else "loss";"right" -> if(candLeft) "loss" else "win";"both","same","cant" -> choice;else -> return false }
        add(layer,result)
        // One-sided regions: the reviewer took the empty side = the other side's words were not in the sound (DESIGN v6.5 2-4).
        val oneSided=p.optString("oneSided")
        if(oneSided.isNotEmpty() && (result=="win" || result=="loss" || result=="cant")) {
            val o=sub(layer,"oneSided")
            // oneSided names the side that has words: "cand" or "cur".
            when(result) { "cant" -> add(o,"cant_$oneSided");"win" -> add(o,if(oneSided=="cand") "candKept" else "curInvented");"loss" -> add(o,if(oneSided=="cand") "candInvented" else "curKept") }
        }
        // Per pair, for the cluster-aware re-analysis (call id is random, never derived from the recording).
        // [key, layer, result, call id, region kind, pi, pair id]; a repeat: [pair id of the first showing, result]
        if(!p.optBoolean("repeat")) pushCapped(s,"pairs",JSONArray().put(p.optString("key")).put(type).put(result).put(p.optString("c")).put(p.optString("kind"))
            .put(p.optDouble("pi",1.0)).put(id),KEEP_CALLS*3)
        else pushCapped(s,"repeats",JSONArray().put(p.optString("of")).put(result),KEEP_CALLS)
        return true
    }

    /** Pending pairs older than [PENDING_MS] go (their clips expired with the review's 7 days). */
    fun prune(s:JSONObject,now:Long) {
        val pend=s.optJSONObject("pending") ?: return
        for(k in pend.keys().asSequence().toList()) { val at=pend.optJSONObject(k)?.optLong("atMs",now) ?: now
            if(now-at>=PENDING_MS) { pend.remove(k);add(sub(s,"counts"),"expired") } }
    }

    /** At each heartbeat (after the review sweep): the switch, the counts for the mailbox, and the night's work queued. Never throws. */
    fun onHeartbeat(app:Context,store:CallInboxStore?,text:String?,now:Long=System.currentTimeMillis(),queue:(Context)->Unit={ ShadowWork.enqueue(it) }) { runCatching {
        val settings=SecureSettings(app)
        ShadowConfig.apply(settings,text)
        val cfg=ShadowConfig.stored(settings.snapshot())
        val s=state(settings)
        if(!cfg.on && s.length()==0) return@runCatching
        update(settings) { prune(it,now) }
        store?.let { runCatching { it.replace(STATUS_PATH,status(state(settings),cfg,now).toString()) } }
        if(cfg.on) queue(app) else ShadowWork.cancel(app)
    } }

    /** status/shadow.json: the per-pair and per-number rows the verdict script reads (numbers, codes, random ids). */
    fun status(s:JSONObject,cfg:ShadowConfig,now:Long):JSONObject = JSONObject().put("schema","ieum.shadow.v1").put("atMs",now).put("cfg",cfg.toJson())
        .put("tally",s.optJSONObject("tally") ?: JSONObject()).put("pairs",s.optJSONArray("pairs") ?: JSONArray()).put("repeats",s.optJSONArray("repeats") ?: JSONArray())
        .put("numbers",s.optJSONArray("numbers") ?: JSONArray()).put("calls",s.optJSONArray("calls") ?: JSONArray()).put("counts",s.optJSONObject("counts") ?: JSONObject())
        .put("xItems",s.optJSONArray("xItems") ?: JSONArray()).put("x",s.optJSONObject("x") ?: JSONObject())

    /** Answered pairs per tally key and layer, without who won: the running score stays out of the heartbeat (the reviewer reads
     * it; the verdict is once, by tools/eval, at the planned count). */
    fun answered(s:JSONObject):JSONObject = JSONObject().apply { s.optJSONObject("tally")?.let { t -> for(k in t.keys()) { val o=t.optJSONObject(k) ?: continue
        put(k,JSONObject().apply { for(l in o.keys()) { val x=o.optJSONObject(l) ?: continue;put(l,listOf("win","loss","both","same","cant").sumOf { x.optLong(it,0) }) } }) } } }

    /** The heartbeat's `shadow` (null while never on): totals only. */
    fun heartbeat(snapshot:JSONObject):JSONObject? = runCatching {
        val s=parse(snapshot.optString(KEY));val cfg=ShadowConfig.stored(snapshot)
        if(!cfg.on && s.length()==0) return@runCatching null
        val night=s.optJSONObject("night")
        JSONObject().put("on",cfg.on).put("cand",cfg.cand).put("nightMin",(night?.optLong("ms",0) ?: 0)/60_000).put("counts",s.optJSONObject("counts") ?: JSONObject())
            .put("answered",answered(s)).put("nc",JSONObject().apply { s.optJSONObject("nc")?.let { n -> for(k in listOf("calls","lines","drawn","sent","notSent","answered")) put(k,n.optLong(k,0)) } })
            .put("x",s.optJSONObject("x")?.optJSONObject("counts") ?: JSONObject()).put("pending",s.optJSONObject("pending")?.length() ?: 0).put("lastCode",s.optString("lastCode").takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
    }.getOrNull()
}
