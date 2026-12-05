package kr.callbrief.pipeline.shadow

import kr.callbrief.pipeline.NumberGuard

/** v6.1 (DESIGN v6.5 2-1 "갈라진 곳 찾기"): where two transcripts of the same call differ. Pure, no Android.
 * Both sides are normalised the same way ([norm]: numbers as digits, fillers out, punctuation out), compared letter by letter
 * with spaces ignored (so "할게요" and "할 게요" are the same), and every run of differing letters becomes a [Region] with
 * its place in the original recording, taken from the lines' times (a letter's time is interpolated inside its line). */
internal object ShadowDiff {
    /** A transcript line on the original timeline. */
    data class Line(val startMs:Long,val endMs:Long,val text:String)
    enum class Kind(val code:String) { A_ONLY("aOnly"),B_ONLY("bOnly"),DIFFER("differ") }
    /** [a]/[b]: the differing words of each side (empty: nothing said there on that side), with the same context words on both
     * sides ([before], [after], from side a, which matches b there letter for letter). */
    data class Region(val kind:Kind,val number:Boolean,val fromMs:Long,val toMs:Long,val a:String,val b:String,val before:String,val after:String)

    /** Letters longer than this on either side: no comparison (the letter table would be too big); counted as tooLong. */
    const val MAX_LETTERS=1500
    /** Regions closer than this in time are one. */
    const val MERGE_MS=1_000L
    const val CONTEXT_WORDS=3
    /** Fillers that carry nothing (a difference in them is no difference). Kept short on purpose: "네", "예" are answers. */
    val FILLERS=setOf("음","으음","음음","어","어어","으","아","에","흠","엄","그니까")
    private val PUNCT=Regex("[\\p{P}\\p{S}&&[^%]]")

    /** One line's words, normalised (the shown text is these words too, so both sides look alike — the reviewer is blind). */
    fun norm(text:String):List<String> = NumberGuard.normalize(text).replace(PUNCT," ").split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() && it !in FILLERS }

    private class Letters(lines:List<Line>) {
        val chars=StringBuilder();val time=ArrayList<Long>();val word=ArrayList<Int>()
        val words=ArrayList<String>()
        init {
            for(l in lines) {
                val ws=norm(l.text);val total=ws.sumOf { it.length }.coerceAtLeast(1)
                var at=0
                for(w in ws) { val wi=words.size;words+=w
                    for(c in w) { chars.append(c);time+=l.startMs+(l.endMs-l.startMs).coerceAtLeast(0)*at/total;word+=wi;at++ } }
            }
        }
        val size get()=chars.length
    }

    data class Result(val regions:List<Region>,val tooLong:Boolean=false)

    fun diff(a:List<Line>,b:List<Line>):Result {
        val x=Letters(a);val y=Letters(b)
        if(x.size>MAX_LETTERS || y.size>MAX_LETTERS) return Result(emptyList(),true)
        // Longest common subsequence, letters; ties prefer keeping a's order (deterministic).
        val n=x.size;val m=y.size
        val dp=Array(n+1) { IntArray(m+1) }
        for(i in n-1 downTo 0) for(j in m-1 downTo 0) dp[i][j]=if(x.chars[i]==y.chars[j]) dp[i+1][j+1]+1 else maxOf(dp[i+1][j],dp[i][j+1])
        // Walk: runs of unmatched letters on either side between two matches are one raw region.
        data class Raw(val a0:Int,val a1:Int,val b0:Int,val b1:Int)
        val raws=ArrayList<Raw>()
        var i=0;var j=0;var a0=-1;var b0=-1
        fun close(ai:Int,bj:Int) { if(a0>=0 && (ai>a0 || bj>b0)) raws+=Raw(a0,ai,b0,bj);a0=-1;b0=-1 }
        while(i<n || j<m) {
            if(i<n && j<m && x.chars[i]==y.chars[j]) { close(i,j);i++;j++;continue }
            if(a0<0) { a0=i;b0=j }
            if(j>=m || (i<n && dp[i+1][j]>=dp[i][j+1])) i++ else j++
        }
        close(i,j)
        // Widen to whole words (a word changed in one letter is shown whole), then merge by time.
        // An empty run inside a word (letters added or dropped mid-word, "3000" vs "30000") still changed that word.
        fun span(l:Letters,from:Int,to:Int):IntRange? = if(to>from) l.word[from]..l.word[to-1]
            else if(from in 1 until l.size && l.word[from-1]==l.word[from]) l.word[from]..l.word[from] else null
        fun timeOf(l:Letters,from:Int,to:Int):LongRange? = if(to<=from) null else l.time[from]..l.time[(to-1)]
        data class W(var a:IntRange?,var b:IntRange?,var from:Long,var to:Long,var aAt:Int,var bAt:Int)
        val ws=ArrayList<W>()
        for(r in raws) {
            val ta=timeOf(x,r.a0,r.a1);val tb=timeOf(y,r.b0,r.b1)
            // An empty side takes its time from the letters around the gap on the other side.
            val from=listOfNotNull(ta?.first,tb?.first).minOrNull() ?: continue
            val to=listOfNotNull(ta?.last,tb?.last).maxOrNull() ?: continue
            val w=W(span(x,r.a0,r.a1),span(y,r.b0,r.b1),from,to,r.a0,r.b0)
            val last=ws.lastOrNull()
            if(last!=null && w.from-last.to<MERGE_MS) {
                last.a=listOfNotNull(last.a,w.a).let { s -> if(s.isEmpty()) null else s.minOf { it.first }..s.maxOf { it.last } }
                last.b=listOfNotNull(last.b,w.b).let { s -> if(s.isEmpty()) null else s.minOf { it.first }..s.maxOf { it.last } }
                last.to=maxOf(last.to,w.to)
            } else ws+=w
        }
        val out=ws.map { w ->
            // Whole words: a word touched on one side is shown whole; the common words around it are the context.
            val aw=w.a?.let { r -> r.map { x.words[it] } } ?: emptyList()
            val bw=w.b?.let { r -> r.map { y.words[it] } } ?: emptyList()
            val firstA=w.a?.first ?: (if(w.aAt<x.size) x.word[w.aAt] else x.words.size)
            val lastA=w.a?.last ?: (firstA-1)
            val before=x.words.subList((firstA-CONTEXT_WORDS).coerceAtLeast(0),firstA.coerceIn(0,x.words.size)).joinToString(" ")
            val after=x.words.subList((lastA+1).coerceIn(0,x.words.size),(lastA+1+CONTEXT_WORDS).coerceAtMost(x.words.size)).joinToString(" ")
            val kind=when { aw.isEmpty() -> Kind.B_ONLY;bw.isEmpty() -> Kind.A_ONLY;else -> Kind.DIFFER }
            val number=(aw+bw).any { s -> s.any { it.isDigit() } }
            Region(kind,number,w.from,w.to,aw.joinToString(" "),bw.joinToString(" "),before,after)
        }.filter { it.a!=it.b } // widened to words, a spacing-only run disappears
        return Result(out)
    }
}
