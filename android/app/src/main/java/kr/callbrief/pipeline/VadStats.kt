package kr.callbrief.pipeline

import org.json.JSONArray
import org.json.JSONObject

/** v5.4 B1 (design v5.4 3, taken from PR #6 without its shadow parts): what set the silence threshold of each transcribed
 * recording and how much of it was kept. Numbers only, under [KEY] in the settings; the heartbeat's `vad`
 * {n, by{floor,noise,loud}, kept[10 bins of kept %], skipped}. Counted once per recording, when its transcription ends
 * (DONE or no speech), never on a resumed decode. `near`/`byNear` come in v5.8. */
internal object VadStats {
    const val KEY="vadStats"
    /** One decode's plan, as numbers. [applies]: silence was taken out (else the recording went whole: `skipped`). */
    class Counts(val byFloor:Int,val byNoise:Int,val byLoud:Int,val kept:Long,val total:Long,val applies:Boolean) {
        companion object { fun of(p:PipelineSpeechPlan)=Counts(p.byFloor,p.byNoise,p.byLoud,p.kept,p.total,p.applies()) }
    }
    /** The bound that set the threshold of most chunks: "floor", "noise" or "loud" (ties: loud, then noise, as PR #6). */
    fun setter(c:Counts):String = when(maxOf(c.byFloor,c.byNoise,c.byLoud)) { c.byLoud -> "loud";c.byNoise -> "noise";else -> "floor" }
    /** One finished recording's [c] into the settings snapshot [s] (in place). */
    fun accumulate(s:JSONObject,c:Counts):JSONObject {
        if(c.total<=0L) return s
        val o=runCatching { JSONObject(s.optString(KEY)) }.getOrNull() ?: JSONObject()
        o.put("n",o.optLong("n",0)+1)
        val by=o.optJSONObject("by") ?: JSONObject().put("floor",0).put("noise",0).put("loud",0).also { o.put("by",it) }
        val k=setter(c);by.put(k,by.optLong(k,0)+1)
        if(!c.applies) o.put("skipped",o.optLong("skipped",0)+1)
        else {
            val bins=o.optJSONArray("kept") ?: JSONArray().also { a -> repeat(10) { a.put(0) };o.put("kept",a) }
            val pct=(c.kept*100/c.total).toInt().coerceIn(0,99)
            bins.put(pct/10,bins.optLong(pct/10,0)+1)
        }
        s.put(KEY,o.toString())
        return s
    }
    /** The heartbeat's `vad` (null before the first recording). */
    fun heartbeat(s:JSONObject):JSONObject? = runCatching { JSONObject(s.optString(KEY)) }.getOrNull()
}
