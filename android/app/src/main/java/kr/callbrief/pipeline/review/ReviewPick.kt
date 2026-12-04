package kr.callbrief.pipeline.review

import kr.callbrief.pipeline.NumberGuard
import org.json.JSONArray

/** 확인 요청 (user 12/4): which parts of recent work calls go to the reviewer. Pure, so the host tests pin the rules.
 *
 * Two kinds, decided before anything is sent and never shown apart on the review page (so the answer is not pulled by it):
 *  - **flagged** lines, the ones the analysis or the recognizer was unsure of: a check item with no clear owner, a check item
 *    with a number marked tentative or caught by the number guard, a quote that did not match the text exactly, a name the
 *    analysis rewrote from the name list, a line with a number the recognizer was unsure of. They fix the ledger and tell how
 *    good the flags are, but they cannot tell the overall accuracy (what nobody flagged stays unseen).
 *  - **random** whole short calls (≤ [WHOLE_MAX_MS]), chosen uniformly among the eligible calls whatever their flags: the only
 *    unbiased sample, and the only one that can count a promise the analysis missed (recall). Scorecard items 4 and 5 are
 *    computed from these alone. Short calls only, to keep the clip small: long calls (most of the minutes) are not covered,
 *    and the page says so next to the numbers. */
internal object ReviewPick {
    const val WHOLE_MAX_MS=180_000L
    const val WHOLE_MIN_MS=20_000L
    const val MAX_PER_CALL=3

    enum class Kind(val code:String,val rank:Int) { OWNER("owner",0),NUMBER("number",1),NAME("name",2),QUOTE("quote",3),HEARD("heard",4),WHOLE("whole",9) }

    data class Task(val itemId:String?,val title:String,val owner:String,val quote:String,val tentative:Boolean,val guard:List<String>,val quoteFuzzy:Boolean)
    data class Call(val key:String,val atMs:Long,val durationMs:Long,val lines:List<String>,val times:NumberGuard.Times?,
                    val tasks:List<Task>,val heardNames:List<String>)
    data class Item(val kind:Kind,val call:Call,val line:Int,val task:Task?) {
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

    /** The flagged items of one call, at most [MAX_PER_CALL], strongest reason first, one per line. */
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
        return out.sortedBy { it.kind.rank }.distinctBy { it.line }.take(MAX_PER_CALL)
    }

    /** The day's items: [randomCount] whole short calls drawn uniformly from [calls] (not yet sent), then flagged lines up to
     * [total], newest calls first. [sent]: keys of items sent before ([Item.key]). */
    fun day(calls:List<Call>,sent:Set<String>,total:Int,randomCount:Int,random:java.util.Random):List<Item> {
        val out=ArrayList<Item>()
        val wholePool=calls.filter { it.durationMs in WHOLE_MIN_MS..WHOLE_MAX_MS && it.lines.any { l -> l.isNotBlank() } }
            .map { Item(Kind.WHOLE,it,-1,null) }.filter { it.key !in sent }.toMutableList()
        repeat(randomCount.coerceAtMost(total)) { if(wholePool.isNotEmpty()) out+=wholePool.removeAt(random.nextInt(wholePool.size)) }
        val taken=out.map { it.call.key }.toSet()
        for(c in calls.sortedByDescending { it.atMs }) {
            if(out.size>=total) break
            if(c.key in taken) continue // a call drawn whole is reviewed whole; its flags would ask the same lines again
            for(i in flagged(c)) { if(out.size>=total) break;if(i.key !in sent) out+=i }
        }
        return out
    }

    /** "heard" names of the analysis' corrected mark (JSON text: [{"heard","written"}]). */
    fun heard(corrected:String?):List<String> = runCatching { val a=JSONArray(corrected ?: return emptyList())
        (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("heard")?.trim()?.takeIf { s -> s.length>=2 } } }.getOrDefault(emptyList())
}
