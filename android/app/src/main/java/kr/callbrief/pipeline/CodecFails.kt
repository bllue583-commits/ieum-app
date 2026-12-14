package kr.callbrief.pipeline

import org.json.JSONArray
import org.json.JSONObject

/** v5.4 C1 (design v5.4 10): where the recording decoder fails (MediaCodec.CodecException), as counts only, and the one-time
 * revival of the recordings that such a failure had marked failed for good. Settings [KEY] and [REVIVE]; the heartbeat's
 * `transcription.codecFail`. Pure, no Android. */
internal object CodecFails {
    const val KEY="codecFail"
    const val REVIVE="codecRevive"
    /** The recordings revived are those failed for good by a codec error in this window before the revival. */
    const val REVIVE_MS=14*86_400_000L
    val STAGES=listOf("cfg","start","dqIn","qIn","dqOut","fmt","other")

    /** One failure. [stage] one of [STAGES]; [pass] 1 (finding speech) or 2 (handing pieces out); [posTenth] where in the file
     * (0..9 by the extractor's time, -1 unknown); [gapMs] since the codec was last called; [chunks] two-minute chunks handed
     * out before it in this pass; [code] CodecException.errorCode; [software] a software-only decoder. */
    data class Fail(val stage:String,val pass:Int,val posTenth:Int,val gapMs:Long,val chunks:Int,val code:Int,val transient:Boolean,
                    val recoverable:Boolean,val software:Boolean)

    fun gapBucket(ms:Long)=when { ms<1_000 -> "lt1s";ms<10_000 -> "lt10s";ms<60_000 -> "lt1m";ms<300_000 -> "lt5m";else -> "ge5m" }
    fun chunkBucket(n:Int)=when { n<=0 -> "c0";n==1 -> "c1";n<=4 -> "c2to4";else -> "c5plus" }
    /** errorCode as a key: e1100, or m1 for -1. */
    fun codeKey(code:Int)=if(code<0) "m${-code.toLong()}" else "e$code"

    /** [f] into the settings snapshot [s] (in place), with the call and charger state when it happened. */
    fun add(s:JSONObject,f:Fail,inCall:Boolean?,plugged:Boolean?):JSONObject {
        val o=runCatching { JSONObject(s.optString(KEY)) }.getOrNull() ?: JSONObject()
        fun inc(group:String?,k:String) { val g=if(group==null) o else o.optJSONObject(group) ?: JSONObject().also { o.put(group,it) };g.put(k,g.optLong(k,0)+1) }
        inc(null,"n")
        inc("stage",if(f.stage in STAGES) f.stage else "other")
        inc("pass","p${f.pass.coerceIn(0,2)}")
        val pos=o.optJSONArray("pos") ?: JSONArray().also { a -> repeat(11) { a.put(0) };o.put("pos",a) }
        val i=if(f.posTenth in 0..9) f.posTenth else 10 // the 11th: unknown
        pos.put(i,pos.optLong(i,0)+1)
        inc("gap",gapBucket(f.gapMs));inc("chunks",chunkBucket(f.chunks));inc("code",codeKey(f.code))
        if(f.transient) inc(null,"transient");if(f.recoverable) inc(null,"recoverable");if(f.software) inc(null,"software")
        if(inCall==true) inc(null,"inCall");if(plugged==true) inc(null,"plugged")
        s.put(KEY,o.toString())
        return s
    }
    /** Review 12/11 (b): [n] more rows whose saved pieces were cleared for a software decoder ("partsCleared"; 0 changes nothing). */
    fun cleared(s:JSONObject,n:Int):JSONObject {
        if(n<=0) return s
        val o=runCatching { JSONObject(s.optString(KEY)) }.getOrNull() ?: JSONObject()
        s.put(KEY,o.put("partsCleared",o.optLong("partsCleared",0)+n).toString())
        return s
    }
    /** The revival record: {atMs, ids} (recording ids; settings only, never the heartbeat). */
    fun revived(s:JSONObject):List<String>? = runCatching { JSONObject(s.optString(REVIVE)) }.getOrNull()?.optJSONArray("ids")?.let { a -> (0 until a.length()).map { a.getString(it) } }
    fun noteRevival(s:JSONObject,ids:List<String>,now:Long):JSONObject = s.put(REVIVE,JSONObject().put("atMs",now).put("ids",JSONArray(ids)).toString())
    /** `transcription.codecFail`: the counts plus `revived` and `revivedDone` ([finished]: how many of the ids went through). */
    fun heartbeat(s:JSONObject,finished:(List<String>)->Int):JSONObject? {
        val o=runCatching { JSONObject(s.optString(KEY)) }.getOrNull()
        val ids=revived(s)
        if(o==null && ids==null) return null
        return (o ?: JSONObject()).apply { if(ids!=null) { put("revived",ids.size);put("revivedDone",runCatching { finished(ids) }.getOrDefault(-1)) } }
    }
}
