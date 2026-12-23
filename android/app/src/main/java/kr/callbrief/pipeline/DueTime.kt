package kr.callbrief.pipeline

import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** v6.3 (design v6.1-v6.5, 약속 시각): the time of an agreed check item, "HH:MM" (24 hours, KST), beside its date. The analysis
 * gives it only when the call says one; [said] is the gate: a time nobody said must never ring (v6.4). Pure functions. */
internal object DueTime {
    /** Settings key of the running counts {given, unquoted}: numbers only. */
    const val KEY="dueTimeStats"
    private val HHMM=Regex("^(?:[01]\\d|2[0-3]):[0-5]\\d$")
    fun clean(t:String?):String? = t?.trim()?.takeIf { HHMM.matches(it) }

    /** A day word stuck to the hour ("오후두시") hides the number from [NumberGuard.normalize]; a space lets it be read. */
    private val STUCK=Regex("(오전|오후|아침|점심|저녁|새벽|낮|밤|오늘|내일|모레|요일)(?=[가-힣0-9])")
    private val SAID=Regex("(오전|아침|오후|저녁)?(?<!\\d)(\\d{1,2})(?::([0-5]\\d)(?!\\d)|시(?!간)(?:(\\d{1,2})분|(반)(?!장))?)")
    /** [text] says a time that reads as [time]: "4시", "네 시", "16시", "16:00" for 16:00, "두 시 반" for 14:30, "정오" for 12:00.
     * "오전" or "오후" right before the hour must agree; without it either half of the day will do. */
    fun said(time:String,text:String):Boolean {
        val h=time.take(2).toInt();val m=time.takeLast(2).toInt()
        if(time=="12:00" && "정오" in text) return true
        return SAID.findAll(NumberGuard.squash(STUCK.replace(text,"$1 "))).any { r ->
            val (half,hour,colon,minute,and)=r.destructured
            val saidH=hour.toInt();val saidM=(colon.ifEmpty { minute }).toIntOrNull() ?: if(and.isNotEmpty()) 30 else 0
            saidM==m && (saidH==h || (saidH in 1..12 && saidH%12==h%12)) && when(half) { "오전","아침" -> h<12;"오후","저녁" -> h>=12;else -> true }
        }
    }

    /** "오늘 14:00", "내일 14:00", "12월 24일 14:00" for an item agreed for today or later; null without a date or a time, or once
     * the day is past. The screens and the card show a day only with a time: a bare date stays unshown (v3.5 r15-0). */
    fun words(due:String?,time:String?,today:LocalDate):String? {
        val t=clean(time) ?: return null
        val day=runCatching { LocalDate.parse(due.orEmpty().trim()) }.getOrNull() ?: return null
        return when { day.isBefore(today) -> null;day==today -> "오늘 $t";day==today.plusDays(1) -> "내일 $t"
            else -> DateTimeFormatter.ofPattern("M월 d일",Locale.KOREAN).format(day)+" $t" }
    }

    /** Heartbeat `dueTime{given, unquoted, open}`: times the analysis gave, those [said] took away, open items with a time now. */
    fun heartbeat(stored:Any?,open:Int):JSONObject {
        val s=stored as? JSONObject ?: (stored as? String)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        return JSONObject().put("given",s.optLong("given",0)).put("unquoted",s.optLong("unquoted",0)).put("open",open)
    }
}
