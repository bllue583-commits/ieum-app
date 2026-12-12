package kr.callbrief.pipeline

import org.json.JSONArray
import org.json.JSONObject

/** v5.4 D1 (design v5.4 2, 3): the first upload time of the calls that were sent again. `call_inbox_sent.sent_ms` keeps
 * its meaning (the last upload: resend decisions, the first pass and the home screen read it), so the first time is kept
 * here, in the settings, only when a call is sent again: {recording id: [first ms, times sent]}. Entries older than
 * [KEEP_MS] go and at most [MAX] stay (the settings are encrypted whole at every change). Only the latency numbers read it. */
internal object FirstUpload {
    const val KEY="firstUpload"
    const val KEEP_MS=14*86_400_000L
    const val MAX=300
    const val STUCK_MS=86_400_000L

    /** [resent] (recording id → its sent_ms before this upload) into the map [s] (in place); old entries pruned at [now]. */
    fun note(s:JSONObject,resent:Map<String,Long>,now:Long):JSONObject {
        val m=runCatching { JSONObject(s.optString(KEY,"{}")) }.getOrNull() ?: JSONObject()
        for((id,before) in resent) {
            val e=m.optJSONArray(id)
            if(e==null) m.put(id,JSONArray().put(before).put(2)) else e.put(1,e.optLong(1,1)+1)
        }
        val keep=m.keys().asSequence().toList().mapNotNull { k -> m.optJSONArray(k)?.let { k to it } }
            .filter { now-it.second.optLong(0,0)<KEEP_MS }.sortedByDescending { it.second.optLong(0,0) }.take(MAX)
        s.put(KEY,JSONObject().apply { for((k,v) in keep) put(k,v) }.toString())
        return s
    }
    /** The first upload of each call in the map (record id → ms). */
    fun firsts(s:JSONObject):Map<String,Long> {
        val m=runCatching { JSONObject(s.optString(KEY,"{}")) }.getOrNull() ?: return emptyMap()
        return m.keys().asSequence().mapNotNull { k -> m.optJSONArray(k)?.optLong(0,0)?.takeIf { it>0 }?.let { k to it } }.toMap()
    }

    /** `latency.firstUpload` {p50Min,p90Min,n,over7d}: text stored to the FIRST upload over the same calls as
     * `latency.segments.textToUpload` (applied, not the first pass); `resent` and `uploads`: of the calls with an upload in
     * [rows], those sent more than once; `stuck24h`: not applied, first upload a day or more before [now]. */
    fun latency(rows:List<Pair<String,Telemetry.Stage>>,firsts:Map<String,Long>,now:Long):JSONObject {
        val live=rows.filter { !it.second.firstPass }
        // A first time before this version's text was stored belongs to an older version of the recording: not this one's.
        fun first(id:String,r:Telemetry.Stage)=firsts[id]?.takeIf { f -> r.textEndMs==null || f>=r.textEndMs }?.let { f -> r.uploadMs?.let { minOf(f,it) } ?: f } ?: r.uploadMs
        var over=0;val m=ArrayList<Long>()
        for((id,r) in live) { if(!r.applied) continue
            val a=r.textEndMs ?: continue;val b=first(id,r) ?: continue
            val d=b-a;if(d>Telemetry.OVER_MS || d< -Telemetry.OVER_MS) { over++;continue };m+=maxOf(0L,d)/60_000L }
        val up=live.filter { it.second.uploadMs!=null }
        return JSONObject().put("firstUpload",Telemetry.percentiles(m).put("over7d",over))
            .put("resent",up.count { it.first in firsts }).put("uploads",up.size)
            .put("stuck24h",up.count { (id,r) -> !r.applied && first(id,r)?.let { now-it>=STUCK_MS }==true })
    }
}
