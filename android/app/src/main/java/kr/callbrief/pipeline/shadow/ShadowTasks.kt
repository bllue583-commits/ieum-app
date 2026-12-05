package kr.callbrief.pipeline.shadow

import org.json.JSONArray
import org.json.JSONObject

/** v6.2 (DESIGN v6.5 2-3, plan 7절): where two extractions of the same call disagree on the things to check. The routine
 * (docs/routines/shadow.md) ran the hourly analysis twice on the same request in fresh contexts; this finds the tasks only one
 * side made, and the tasks both made but with a different owner, date or step. Title wording is not a difference (the
 * routine words titles freely; the user sees the date and who, and the review asks about those). Pure, no Android. */
object ShadowTasks {
    data class Task(val op:String,val taskId:String?,val title:String,val due:String?,val owner:String,val quote:String)
    enum class Kind(val code:String) { A_ONLY("aOnly"),B_ONLY("bOnly"),DIFFER("differ") }
    /** [quote] is where the clip goes (side a's when both have the task). */
    data class Region(val kind:Kind,val a:Task?,val b:Task?) { val quote get()=(a ?: b)!!.quote }

    fun tasks(analysis:JSONObject?):List<Task> {
        val arr=analysis?.optJSONArray("tasks") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { t ->
            Task(t.optString("op","create"),t.optString("taskId").takeIf { s -> s.isNotEmpty() && s!="null" },t.optString("title"),
                t.optString("due").takeIf { s -> s.isNotEmpty() && s!="null" },t.optString("owner"),t.optString("quote")) }
            .filter { it.quote.isNotBlank() }
    }

    private fun norm(s:String)=s.filterNot { it.isWhitespace() || it in ".,?!~'\"“”‘’…·-" }
    private fun pairs(s:String)=s.windowed(2).toSet()
    /** Same evidence: one quote holds the other, or they share at least half their letter pairs. */
    fun sameQuote(x:String,y:String):Boolean {
        val a=norm(x);val b=norm(y);if(a.isEmpty() || b.isEmpty()) return false
        if(a.contains(b) || b.contains(a)) return true
        val pa=pairs(a);val pb=pairs(b);if(pa.isEmpty() || pb.isEmpty()) return false
        return (pa intersect pb).size*2>=minOf(pa.size,pb.size)
    }
    private fun same(x:Task,y:Task)=if(x.taskId!=null && y.taskId!=null) x.taskId==y.taskId && x.op==y.op else sameQuote(x.quote,y.quote)

    fun regions(a:JSONObject?,b:JSONObject?):List<Region> {
        val ta=tasks(a);val tb=tasks(b).toMutableList()
        val out=ArrayList<Region>()
        for(x in ta) {
            val i=tb.indexOfFirst { same(x,it) }
            if(i<0) { out+=Region(Kind.A_ONLY,x,null);continue }
            val y=tb.removeAt(i)
            if(x.op!=y.op || x.owner!=y.owner || x.due!=y.due) out+=Region(Kind.DIFFER,x,y)
        }
        for(y in tb) out+=Region(Kind.B_ONLY,null,y)
        return out
    }

    /** What the reviewer reads for one side: the task as the user would see it, without the routine's ids. */
    fun describe(t:Task?):String = t?.let {
        val who=if(it.owner=="me") "내가 할 일" else "상대가 할 일"
        val step=when(it.op) { "done_suggested" -> "끝났다고 표시";"update" -> "기존 일 바꿈";else -> "새 일" }
        "${it.title} ($who, ${it.due ?: "날짜 없음"}, $step)"
    } ?: ""

    fun chasedDiffers(a:JSONObject?,b:JSONObject?)=(a?.optBoolean("chased") ?: false)!=(b?.optBoolean("chased") ?: false)
}
