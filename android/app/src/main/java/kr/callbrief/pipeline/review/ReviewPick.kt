package kr.callbrief.pipeline.review

import kr.callbrief.pipeline.NumberGuard
import org.json.JSONArray

/** 확인 요청 (user 12/4; v5.3 design 3 A7 and 10): which parts of recent work calls go to the reviewer. Pure, so the host tests
 * pin the rules.
 *
 * v5.3: a **Poisson sample** (Särndal, Swensson & Wretman 1992, ch. 3). Each eligible call gets its coins once, when its result
 * has been applied: a short call (20 s to 3 min) is drawn whole with probability w; every flagged line of a call not drawn
 * whole gets its own coin q (all of them: the old cut to three a call is gone). So a flagged line's inclusion probability is
 * q on a call that could not be drawn whole and q·(1−w) on one that could. The probability is written down at the moment of
 * the draw ([Item.pi]), so any later answer can be weighted (Horvitz & Thompson 1952). When more is waiting than the day's
 * share left, [thin] keeps a random subset (whole calls first) and multiplies the kept items' pi by the kept share.
 *
 * Two kinds, never shown apart on the review page (so the answer is not pulled by it):
 *  - **flagged** lines, the ones the analysis or the recognizer was unsure of: a check item with no clear owner, a check item
 *    with a number marked tentative or caught by the number guard, a quote that did not match the text exactly, a name the
 *    analysis rewrote from the name list, a line with a number the recognizer was unsure of.
 *  - **whole** short calls (≤ [WHOLE_MAX_MS]) whatever their flags: the only sample that can count a promise the analysis
 *    missed (recall). Scorecard items 4 and 5 are computed from these alone. */
internal object ReviewPick {
    const val WHOLE_MAX_MS=180_000L
    const val WHOLE_MIN_MS=20_000L
    /** Allowed values of `review.flagQ` and `review.wholeW` (roadmap 9 rule 4: only values in the set; anything else keeps the
     * current one). First values: q 0.2, w 0.05 (about one whole call a day, as before). */
    val FLAG_Q=listOf(0.05,0.1,0.2,0.3,0.5)
    val WHOLE_W=listOf(0.02,0.05,0.1,0.2)
    const val DEFAULT_Q=0.2
    const val DEFAULT_W=0.05

    enum class Kind(val code:String,val rank:Int) { OWNER("owner",0),NUMBER("number",1),NAME("name",2),QUOTE("quote",3),HEARD("heard",4),WHOLE("whole",9) }

    /** [due]: the date the analysis gave (as the app shows it), null when none; [applied]: the phone put it in the ledger. */
    data class Task(val itemId:String?,val title:String,val owner:String,val quote:String,val tentative:Boolean,val guard:List<String>,val quoteFuzzy:Boolean,
                    val due:String?=null,val applied:Boolean=false)
    data class Call(val key:String,val atMs:Long,val durationMs:Long,val lines:List<String>,val times:NumberGuard.Times?,
                    val tasks:List<Task>,val heardNames:List<String>)
    /** [pi]: the probability this item had of being drawn, written at the draw (and multiplied by [thin]'s share later). */
    data class Item(val kind:Kind,val call:Call,val line:Int,val task:Task?,val pi:Double=1.0) {
        val random get()=kind==Kind.WHOLE
        /** Local identity, so the same line is never asked twice. */
        val key get()="${call.key}#${if(kind==Kind.WHOLE) "whole" else line}"
    }

    private val DIGIT=Regex("[0-9]|[일이삼사오육칠팔구십백천만](?:층|톤|개|장|대|원|시|분|일|호|동|미터|m|루베)")
    fun hasNumber(s:String)=DIGIT.containsMatchIn(s)
    private fun norm(s:String)=s.filterNot { it.isWhitespace() || it in ".,?!~'\"“”‘’…·-" }

    /** The line a quote came from: the first whose text holds the quote's first 12 letters (spaces and marks ignored), else the
     * line sharing the most letter pairs with it; -1 when there are no lines or nothing in common. */
    fun lineOf(lines:List<String>,quote:String):Int {
        val q=norm(quote);if(q.isEmpty() || lines.isEmpty()) return -1
        val head=q.take(12)
        lines.indexOfFirst { norm(it).contains(head) }.takeIf { it>=0 }?.let { return it }
        fun pairs(s:String)=s.windowed(2).toSet()
        val qp=pairs(q)
        val best=lines.indices.maxByOrNull { (pairs(norm(lines[it])) intersect qp).size } ?: return -1
        return if((pairs(norm(lines[best])) intersect qp).size>=3) best else -1
    }

    /** The flagged items of one call, strongest reason first, one per line (every flagged line: v5.3 drops the cut to three,
     * which made the inclusion probability undefined). */
    fun flagged(c:Call):List<Item> {
        val out=ArrayList<Item>()
        for(t in c.tasks) {
            val line=lineOf(c.lines,t.quote);if(line<0) continue
            val kind=when {
                t.owner!="me" && t.owner!="them" -> Kind.OWNER
                t.guard.isNotEmpty() || (t.tentative && hasNumber(t.title+" "+t.quote)) -> Kind.NUMBER
                t.quoteFuzzy -> Kind.QUOTE
                else -> null
            } ?: continue
            out+=Item(kind,c,line,t)
        }
        for(name in c.heardNames) { val i=c.lines.indexOfFirst { norm(it).contains(norm(name)) && norm(name).isNotEmpty() };if(i>=0) out+=Item(Kind.NAME,c,i,null) }
        c.times?.uncertain?.keys?.filter { it in c.lines.indices }?.forEach { out+=Item(Kind.HEARD,c,it,null) }
        return out.sortedBy { it.kind.rank }.distinctBy { it.line }
    }

    /** A call that may be drawn whole: 20 s to 3 min, with words. */
    fun wholeEligible(c:Call)=c.durationMs in WHOLE_MIN_MS..WHOLE_MAX_MS && c.lines.any { it.isNotBlank() }

    /** The coins of one call, thrown once (the caller keeps the "thrown" mark): whole with probability [w] when
     * [wholeEligible]; otherwise every flagged line with its own coin [q]. A call drawn whole is reviewed whole, so its flagged
     * lines get no coin of their own (they would ask the same lines again); that is why a flagged line of a call that could
     * have been drawn whole has pi = q·(1−w). Returns the drawn items with their pi. */
    fun coins(c:Call,w:Double,q:Double,random:java.util.Random):List<Item> {
        require(w in 0.0..1.0 && q in 0.0..1.0)
        val canWhole=wholeEligible(c)
        if(canWhole && random.nextDouble()<w) return listOf(Item(Kind.WHOLE,c,-1,null,w))
        val p=if(canWhole) q*(1-w) else q
        return flagged(c).filter { random.nextDouble()<q }.map { it.copy(pi=p) }
    }

    /** What [thin] did to a waiting queue: the kept items with the share each one's pi is multiplied by, and the dropped ones. */
    data class Thinned<T>(val keep:List<Pair<T,Double>>,val dropped:List<T>)

    /** Before a run sends: when more than [left] (the day's share still unsent) are waiting, keep [left] of them **at random**,
     * whole calls first, and drop the rest (the ledger says `thinned`). Whole calls: if they alone fill [left], [left] of them
     * at random, each kept one's pi × left/W, and every flagged line goes; else all of them (× 1) and the room left over,
     * r = left − W, goes to r flagged lines at random (× r/F). The old rule ("newest first, the rest tomorrow") made what was
     * left out depend on when a call was made. The kept items stay in the queue; a later run of the same day thins again only
     * if new items came in, so the product of the shares stays the item's real probability. [left] ≤ 0: nothing is thinned. */
    fun <T> thin(items:List<T>,whole:(T)->Boolean,left:Int,random:java.util.Random):Thinned<T> {
        if(left<=0 || items.size<=left) return Thinned(items.map { it to 1.0 },emptyList())
        val (w,f)=items.partition(whole)
        fun pick(from:List<T>,n:Int):Pair<List<T>,List<T>> {
            val idx=from.indices.toMutableList()
            // Fisher-Yates on the first n places: every subset of size n is equally likely.
            for(i in 0 until n) { val j=i+random.nextInt(idx.size-i);val t=idx[i];idx[i]=idx[j];idx[j]=t }
            val chosen=idx.take(n).sorted().toSet()
            return from.filterIndexed { i,_ -> i in chosen } to from.filterIndexed { i,_ -> i !in chosen }
        }
        if(w.size>=left) {
            val (k,d)=pick(w,left)
            return Thinned(k.map { it to left.toDouble()/w.size },d+f)
        }
        val room=left-w.size
        if(f.size<=room) return Thinned(items.map { it to 1.0 },emptyList())
        val (k,d)=pick(f,room)
        return Thinned(w.map { it to 1.0 }+k.map { it to room.toDouble()/f.size },d)
    }

    /** Why a waiting item can no longer be sent, or null: older than [keepMs] since the call (`age`), or its call is no longer
     * among those that may be sent, which in practice means its words were cleared (`textGone`: 3 days after the result
     * when the store is 60 % full, 7 days otherwise). Written to the ledger as `expired`, never dropped without a word. */
    fun expiry(callAtMs:Long,now:Long,available:Boolean,keepMs:Long):String? = when {
        now-callAtMs>=keepMs -> "age"
        !available -> "textGone"
        else -> null
    }

    /** v5.2's day rule, kept until the queue of v5.3 bundle 4 replaces it (same behaviour: at most three flagged lines a call). */
    fun day(calls:List<Call>,sent:Set<String>,total:Int,randomCount:Int,random:java.util.Random):List<Item> {
        val out=ArrayList<Item>()
        val wholePool=calls.filter { wholeEligible(it) }.map { Item(Kind.WHOLE,it,-1,null) }.filter { it.key !in sent }.toMutableList()
        repeat(randomCount.coerceAtMost(total)) { if(wholePool.isNotEmpty()) out+=wholePool.removeAt(random.nextInt(wholePool.size)) }
        val taken=out.map { it.call.key }.toSet()
        for(c in calls.sortedByDescending { it.atMs }) {
            if(out.size>=total) break
            if(c.key in taken) continue
            for(i in flagged(c).take(3)) { if(out.size>=total) break;if(i.key !in sent) out+=i }
        }
        return out
    }

    /** "heard" names of the analysis' corrected mark (JSON text: [{"heard","written"}]). */
    fun heard(corrected:String?):List<String> = runCatching { val a=JSONArray(corrected ?: return emptyList())
        (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("heard")?.trim()?.takeIf { s -> s.length>=2 } } }.getOrDefault(emptyList())
}
