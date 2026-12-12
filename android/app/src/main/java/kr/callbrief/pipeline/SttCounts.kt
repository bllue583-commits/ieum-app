package kr.callbrief.pipeline

import org.json.JSONArray
import org.json.JSONObject

/** v5.4 (design v5.4 3, 9): numbers about one recognised piece, counted beside the transcript and never changing it. Never
 * text: kinds of numbers, token counts, probabilities in tenths, window counts. Pure, no Android.
 *
 * - B3 `numP`: lines that hold a number ([NumberGuard.numberSpans], all four kinds), by the lowest probability of the tokens
 *   under their numbers, in tenths (0..9). Memory and heartbeat only; nothing goes into segments_json (v5.8 stores it).
 * - B4 `numbers`: numbers by how they were written ([NumberGuard.ARABIC], [NumberGuard.UNIT] = digits with a 자릿수 word
 *   "30만", [NumberGuard.HANJA], [NumberGuard.NATIVE_COUNT]); `tokens` and `broken` (tokens whose text holds U+FFFD, that is
 *   a token that ends inside a Korean letter): brokenPct = broken / tokens.
 * - B6-미리 `flagsWould`: lines the v5.8 rule would mark (any number of the four kinds whose tokens' lowest probability is
 *   under [WOULD_P], tokens found by their UTF-8 bytes), by kind of the numbers so marked; `linesNow` the lines marked today
 *   (arabic numbers only), `numLines` the lines with a number, `unmapped` lines whose tokens could not be laid on the text.
 * - B5 `win`, `noSpeechWin`: windows that gave text and those of them with no_speech_prob over [NO_SPEECH_P]. A window is a
 *   run of segments with the same no_speech_prob (whisper gives one value per 30-second window): an estimate. */
internal class SttCounts {
    var win=0;private set
    var noSpeechWin=0;private set
    var tokens=0;private set
    var broken=0;private set
    val kinds=IntArray(NumberGuard.KINDS.size)
    var numLines=0;private set
    var linesNow=0;private set
    var wouldLines=0;private set
    val wouldKinds=IntArray(NumberGuard.KINDS.size)
    var unmapped=0;private set
    val numP=IntArray(10)
    private var lastNsp=Double.NaN

    /** One kept segment: its [text], its [tokens] ([[text,p,t0,t1,bytes],...], null in old output), its no-speech value
     * (-1 when absent) and whether today's rule marked it ([flaggedNow]: it has uncertain numbers). */
    fun segment(text:String,tokens:JSONArray?,nsp:Double,flaggedNow:Boolean) {
        window(nsp)
        if(flaggedNow) linesNow++
        val toks=tokens?.let { tokenList(it) }
        toks?.let { l -> this.tokens+=l.size;broken+=l.count { it.broken } }
        val spans=NumberGuard.numberSpans(text)
        if(spans.isEmpty()) return
        numLines++
        for(s in spans) kinds[NumberGuard.KINDS.indexOf(s.kind)]++
        val placed=toks?.let { place(text,it) }
        if(placed==null || toks==null) { unmapped++;return }
        var lineMin=Double.POSITIVE_INFINITY;var would=false
        for(s in spans) {
            val p=spanMin(text,s,placed,toks) ?: continue
            lineMin=minOf(lineMin,p)
            if(p<WOULD_P) { would=true;wouldKinds[NumberGuard.KINDS.indexOf(s.kind)]++ }
        }
        if(lineMin.isFinite()) numP[(lineMin*10).toInt().coerceIn(0,9)]++
        if(would) wouldLines++
    }
    private fun window(nsp:Double) {
        if(!nsp.isFinite() || nsp<0.0 || nsp>1.0) { lastNsp=Double.NaN;return }
        if(nsp!=lastNsp) { win++;if(nsp>NO_SPEECH_P) noSpeechWin++ }
        lastNsp=nsp
    }

    class Tok(val bytes:Int,val p:Double,val broken:Boolean)
    /** The tokens with their byte length: the 5th element (v5.4), else the text's own length when it is whole (no U+FFFD:
     * a broken token's real length is unknown), else -1. */
    private fun tokenList(a:JSONArray):List<Tok> = (0 until a.length()).mapNotNull { j -> a.optJSONArray(j) }.map { t ->
        val text=t.optString(0);val bad=text.contains('�')
        val n=t.optInt(4,-1).takeIf { it>=0 } ?: if(bad) -1 else text.toByteArray(Charsets.UTF_8).size
        Tok(n,t.optDouble(1,1.0).takeIf { it.isFinite() } ?: 1.0,bad)
    }
    /** Byte start of each token in [text], or null when the tokens do not add up to its bytes. */
    private fun place(text:String,toks:List<Tok>):LongArray? {
        if(toks.isEmpty() || toks.any { it.bytes<0 }) return null
        val starts=LongArray(toks.size+1)
        for(i in toks.indices) starts[i+1]=starts[i]+toks[i].bytes
        return if(starts[toks.size]==text.toByteArray(Charsets.UTF_8).size.toLong()) starts else null
    }
    private fun utf8(s:String,from:Int,to:Int)=s.substring(from,to).toByteArray(Charsets.UTF_8).size.toLong()
    /** The lowest probability of the tokens under span [s] (bytes of [text]); null if none lies under it. */
    private fun spanMin(text:String,s:NumberGuard.NumberSpan,starts:LongArray,toks:List<Tok>):Double? {
        val a=utf8(text,0,s.from);val b=a+utf8(text,s.from,s.to)
        var low:Double?=null
        for(i in 0 until starts.size-1) if(starts[i]<b && starts[i+1]>a) low=minOf(low ?: 1.0,toks[i].p)
        return low
    }

    fun toJson():JSONObject = JSONObject().put("win",win).put("noSpeechWin",noSpeechWin).put("tokens",tokens).put("broken",broken)
        .put("kinds",JSONArray(kinds.toList())).put("numLines",numLines).put("linesNow",linesNow).put("wouldLines",wouldLines)
        .put("wouldKinds",JSONArray(wouldKinds.toList())).put("unmapped",unmapped).put("numP",JSONArray(numP.toList()))

    companion object {
        /** v5.8's mark (design v5.8 6-4): the same 0.5 as today's ([kr.callbrief.AndroidWhisperEngine.UNCERTAIN_P]). */
        const val WOULD_P=0.5
        const val NO_SPEECH_P=0.6
        /** [into] (a running total, in place) plus one piece's [piece] ([toJson]); numbers only. */
        fun add(into:JSONObject,piece:JSONObject) {
            for(k in listOf("win","noSpeechWin","tokens","broken","numLines","linesNow","wouldLines","unmapped")) into.put(k,into.optLong(k,0)+piece.optLong(k,0))
            for(k in listOf("kinds","wouldKinds","numP")) {
                val a=piece.optJSONArray(k) ?: continue
                val o=into.optJSONArray(k)?.takeIf { it.length()==a.length() } ?: JSONArray().also { b -> repeat(a.length()) { b.put(0L) } }
                for(i in 0 until a.length()) o.put(i,o.optLong(i,0)+a.optLong(i,0))
                into.put(k,o)
            }
        }
        /** The heartbeat's shape of a running total: numbers{arabic,unit,hanja,native,tokens,broken,brokenPct},
         * flagsWould{lines,numLines,linesNow,unmapped,arabic,unit,hanja,native}, numP[10], clean{win,noSpeechWin}. */
        fun heartbeat(t:JSONObject):JSONObject {
            fun byKind(o:JSONObject,a:JSONArray?)=o.apply { NumberGuard.KINDS.forEachIndexed { i,k -> put(k,a?.optLong(i,0) ?: 0L) } }
            val tokens=t.optLong("tokens",0);val broken=t.optLong("broken",0)
            return JSONObject()
                .put("numbers",byKind(JSONObject(),t.optJSONArray("kinds")).put("tokens",tokens).put("broken",broken)
                    .put("brokenPct",if(tokens>0) Math.round(broken*10000.0/tokens)/100.0 else JSONObject.NULL))
                .put("flagsWould",byKind(JSONObject(),t.optJSONArray("wouldKinds")).put("lines",t.optLong("wouldLines",0))
                    .put("numLines",t.optLong("numLines",0)).put("linesNow",t.optLong("linesNow",0)).put("unmapped",t.optLong("unmapped",0)))
                .put("numP",t.optJSONArray("numP") ?: JSONArray(List(10) { 0 }))
                .put("clean",JSONObject().put("win",t.optLong("win",0)).put("noSpeechWin",t.optLong("noSpeechWin",0)))
        }
    }
}
