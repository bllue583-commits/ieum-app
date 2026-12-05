package kr.callbrief.pipeline

import org.json.JSONArray
import org.json.JSONObject

/** v6.1 (DESIGN v6.0 B1, the part v6.5 3-1 needs): what set the silence threshold of each transcribed recording, and how much
 * of it was kept. Numbers only, under [KEY] in the settings; the heartbeat's `vad`. The shadow candidates "loud015" and
 * "noise2" are tried only if the loud share or the noise bound set the threshold of at least 5% of recordings. */
internal object VadStats {
    const val KEY="vadStats"
    /** The bound that set the threshold of most of [plan]'s chunks: "floor", "noise" or "loud". */
    fun setter(plan:PipelineSpeechPlan):String = when(maxOf(plan.byFloor,plan.byNoise,plan.byLoud)) {
        plan.byLoud -> "loud";plan.byNoise -> "noise";else -> "floor" }
    /** One decoded recording's plan into the snapshot [s] (in place): {"n","by":{floor,noise,loud},"skipped","kept":[10 bins of kept %]}. */
    fun accumulate(s:JSONObject,plan:PipelineSpeechPlan):JSONObject {
        if(plan.total<=0L) return s
        val o=runCatching { JSONObject(s.optString(KEY)) }.getOrNull() ?: JSONObject()
        o.put("n",o.optLong("n",0)+1)
        val by=o.optJSONObject("by") ?: JSONObject().also { o.put("by",it) }
        val k=setter(plan);by.put(k,by.optLong(k,0)+1)
        if(!plan.applies()) o.put("skipped",o.optLong("skipped",0)+1)
        else {
            val bins=o.optJSONArray("kept") ?: JSONArray().also { a -> repeat(10) { a.put(0) };o.put("kept",a) }
            val pct=(plan.kept*100/plan.total).toInt().coerceIn(0,99)
            bins.put(pct/10,bins.optLong(pct/10,0)+1)
        }
        s.put(KEY,o.toString())
        return s
    }
    /** The heartbeat's `vad` (null before the first recording). */
    fun heartbeat(s:JSONObject):JSONObject? = runCatching { JSONObject(s.optString(KEY)) }.getOrNull()
}
