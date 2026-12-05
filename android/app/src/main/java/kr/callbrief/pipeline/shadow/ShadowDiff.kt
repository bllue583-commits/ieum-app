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
    private val PUNCT=Regex("[\\p{P}\\p{S}&&[^%\u2024]]")
    /** A point or comma between digits is part of the number ("3.5" is not "35"): kept through the punctuation removal. */
    private val IN_NUMBER=Regex("(?<=\\d)[.,](?=\\d)")

    /** One line's words, normalised (the shown text is these words too, so both sides look alike — the reviewer is blind). */
    fun norm(text:String):List<String> = NumberGuard.normalize(text).replace(IN_NUMBER,"\u2024").replace(PUNCT," ").replace('\u2024','.').split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() && it !in FILLERS }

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
        // Walk: runs of unmatched letters on either side between two matches are one raw region [a0,a1) x [b0,b1).
        val rs=ArrayList<IntArray>()
        var i=0;var j=0;var a0=-1;var b0=-1
        fun close(ai:Int,bj:Int) { if(a0>=0 && (ai>a0 || bj>b0)) rs+=intArrayOf(a0,ai,b0,bj);a0=-1;b0=-1 }
        while(i<n || j<m) {
            if(i<n && j<m && x.chars[i]==y.chars[j]) { close(i,j);i++;j++;continue }
            if(a0<0) { a0=i;b0=j }
            if(j>=m || (i<n && dp[i+1][j]>=dp[i][j+1])) i++ else j++
        }
        close(i,j)
        // Both sides are treated alike (the reviewer is blind): a region grows letter pair by letter pair (outside a region the
        // letters match one to one) until it starts and ends on a word boundary on both sides; regions that touch, or come within
        // MERGE_MS of each other, become one. Repeated until nothing changes.
        fun bound(l:Letters,p:Int)=p<=0 || p>=l.size || l.word[p-1]!=l.word[p]
        fun t0(r:IntArray):Long = listOfNotNull(if(r[1]>r[0]) x.time[r[0]] else null,if(r[3]>r[2]) y.time[r[2]] else null).minOrNull() ?: 0L
        fun t1(r:IntArray):Long = listOfNotNull(if(r[1]>r[0]) x.time[r[1]-1] else null,if(r[3]>r[2]) y.time[r[3]-1] else null).maxOrNull() ?: 0L
        var regs:List<IntArray> =rs
        while(true) {
            for(r in regs) {
                while(!(bound(x,r[0]) && bound(y,r[2])) && r[0]>0 && r[2]>0) { r[0]--;r[2]-- }
                while(!(bound(x,r[1]) && bound(y,r[3])) && r[1]<n && r[3]<m) { r[1]++;r[3]++ }
            }
            val merged=ArrayList<IntArray>()
            for(r in regs) {
                val last=merged.lastOrNull()
                if(last!=null && (r[0]<=last[1] || r[2]<=last[3] || t0(r)-t1(last)<MERGE_MS)) {
                    last[1]=maxOf(last[1],r[1]);last[3]=maxOf(last[3],r[3])
                } else merged+=r.copyOf()
            }
            val same=merged.size==regs.size && merged.indices.all { merged[it].contentEquals(regs[it]) }
            regs=merged
            if(same) break
        }
        fun words(l:Letters,from:Int,to:Int)=if(to<=from) emptyList() else (l.word[from]..l.word[to-1]).map { l.words[it] }
        // The context: the common words just outside the region (the same letters on both sides), shown alike on both.
        fun ctx(from:Int,to:Int)=if(to<=from) "" else (x.word[from]..x.word[to-1]).map { x.words[it] }.joinToString(" ")
        val out=regs.map { r ->
            val aw=words(x,r[0],r[1]);val bw=words(y,r[2],r[3])
            var bs=r[0];var c=0;while(bs>0 && c<CONTEXT_WORDS) { bs--;if(bound(x,bs)) c++ }
            var ae=r[1];c=0;while(ae<n && c<CONTEXT_WORDS) { ae++;if(bound(x,ae)) c++ }
            val kind=when { aw.isEmpty() -> Kind.B_ONLY;bw.isEmpty() -> Kind.A_ONLY;else -> Kind.DIFFER }
            val number=(aw+bw).any { w -> w.any { it.isDigit() } }
            Region(kind,number,t0(r),t1(r),aw.joinToString(" "),bw.joinToString(" "),ctx(bs,r[0]),ctx(r[1],ae))
        }.filter { it.a!=it.b }
        return Result(out)
    }
}
