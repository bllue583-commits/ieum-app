package kr.callbrief.pipeline.shadow

import kr.callbrief.SecureSettings
import kr.callbrief.pipeline.PipelineAudioMath
import org.json.JSONObject

/** v6.1 (DESIGN v6.5 2-1, plan ieum-impl-v6.1-v6.4 7절): the mailbox's app/config.json `shadow` and `quick` blocks.
 * Off unless `shadow.on` is the JSON value true. The candidate is a name from [ShadowCandidates], never a number: nobody holding
 * the mailbox token can make the phone run an arbitrary setting, and the app's own transcription never changes with it. */
internal data class ShadowConfig(
    val on:Boolean=false,
    /** "aa" (both sides the current setting) or a candidate of [ShadowCandidates]. */
    val cand:String=ShadowCandidates.AA,
    /** Computing minutes a night ([Shadow.nightKey]); [minFull] when the phone is at 80% or more. */
    val min:Int=DEFAULT_MIN,val minFull:Int=DEFAULT_MIN_FULL,
    /** Quick checks a day, all kinds together, and the number check's draw constant (pi = max(0.05, numC*(1-p))). */
    val perDay:Int=DEFAULT_PER_DAY,val numbers:Boolean=true,val numC:Double=DEFAULT_NUM_C,
    /** v6.2: send the extraction shadow's disagreements (the routine's `shadow` branch) too. Off until the routine runs. */
    val tasks:Boolean=false,
) {
    val candidate get()=ShadowCandidates.of(cand)
    fun toJson():JSONObject=JSONObject().put("on",on).put("cand",cand).put("min",min).put("minFull",minFull).put("perDay",perDay).put("numbers",numbers).put("numC",numC).put("tasks",tasks)
    companion object {
        const val KEY="shadowConfig"
        const val DEFAULT_MIN=20
        const val DEFAULT_MIN_FULL=40
        const val DEFAULT_PER_DAY=8
        const val DEFAULT_NUM_C=0.3
        /** From the config file's two blocks; anything out of range is the default, an unknown candidate turns it off. */
        fun parse(shadow:JSONObject?,quick:JSONObject?):ShadowConfig {
            val s=shadow ?: JSONObject();val q=quick ?: JSONObject()
            val cand=s.optString("cand",ShadowCandidates.AA)
            fun int(o:JSONObject,k:String,d:Int,r:IntRange)=o.opt(k).let { v -> if(v is Int && v in r) v else d }
            return ShadowConfig(s.opt("on")==true && ShadowCandidates.of(cand)!=null,if(ShadowCandidates.of(cand)!=null) cand else ShadowCandidates.AA,
                int(s,"min",DEFAULT_MIN,0..60),int(s,"minFull",DEFAULT_MIN_FULL,0..90),int(q,"perDay",DEFAULT_PER_DAY,0..20),
                q.opt("numbers")!=false,q.optDouble("numC",DEFAULT_NUM_C).takeIf { it.isFinite() && it in 0.0..1.0 } ?: DEFAULT_NUM_C,q.opt("tasks")==true)
        }
        fun parseFile(text:String?):ShadowConfig { val o=runCatching { JSONObject(text ?: "") }.getOrNull();return parse(o?.optJSONObject("shadow"),o?.optJSONObject("quick")) }
        fun stored(s:JSONObject):ShadowConfig = runCatching { JSONObject(s.optString(KEY)) }.getOrNull()?.let { o ->
            ShadowConfig(o.optBoolean("on",false),o.optString("cand",ShadowCandidates.AA),o.optInt("min",DEFAULT_MIN),o.optInt("minFull",DEFAULT_MIN_FULL),
                o.optInt("perDay",DEFAULT_PER_DAY),o.optBoolean("numbers",true),o.optDouble("numC",DEFAULT_NUM_C),o.optBoolean("tasks",false)) } ?: ShadowConfig()
        /** At each heartbeat, from the config file's text: writes only on a change. */
        fun apply(settings:SecureSettings,text:String?) {
            val cfg=parseFile(text)
            if(stored(settings.snapshot())!=cfg) settings.update { it.put(KEY,cfg.toJson().toString()) }
        }
    }
}

/** The silence settings the shadow may compare, written down before any pair is judged (DESIGN v6.5 3-1). Beam 5 is left out:
 * a two-minute piece already takes 330-470 s greedy on the S26 and the native limit is 540 s (plan 7절). */
internal object ShadowCandidates {
    data class Setting(val floor:Float=PipelineAudioMath.SPEECH_FLOOR,val loudShare:Float=PipelineAudioMath.LOUD_SHARE,val noiseMul:Float=PipelineAudioMath.NOISE_MUL)
    const val AA="aa"
    /** The setting every transcript up to v6.3 was made with. */
    val ORIGINAL=Setting()
    private val NAMED=mapOf("base" to ORIGINAL,"loud015" to ORIGINAL.copy(loudShare=PipelineAudioMath.LOUD_SHARE_LOW),"noise2" to ORIGINAL.copy(noiseMul=2f))
    /** v6.4 (plan 5절): the app's own transcription runs [PipelineAudioMath.ASR_PROFILE]; adopting a candidate is a build that changes
     * that name, never a remote value. After it, "base" is the reverse shadow (the old setting as the candidate). */
    val CURRENT:Setting=NAMED[PipelineAudioMath.ASR_PROFILE] ?: ORIGINAL
    /** The shadow's current side. */
    val BASE get()=CURRENT
    private val TABLE=NAMED+(AA to CURRENT)
    /** The setting a stored transcript was made with ([kr.callbrief.pipeline.NumberGuard.Times.profile]); null when unknown. */
    fun profile(name:String):Setting? = NAMED[name]
    fun of(name:String):Setting? = TABLE[name]
    val names get()=TABLE.keys
}
