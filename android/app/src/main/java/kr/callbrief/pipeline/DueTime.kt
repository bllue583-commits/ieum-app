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

    /** The value that takes an item's time away ("시각은 다시 정하자", hourly.md rule 12); only an update may carry it. */
    const val NONE="none"
    fun isNone(t:String?)=t?.trim()?.lowercase()==NONE

    // ---- reading a time ---------------------------------------------------------------------------------------------
    /** A day word stuck to the hour ("오후두시") hides the number from [NumberGuard.normalize]; a space lets it be read. */
    private val STUCK=Regex("(오전|오후|아침|점심|저녁|새벽|낮|밤|오늘|내일|모레|요일)(?=[가-힣0-9])")
    private const val PART="(새벽|아침|오전|점심|낮|오후|저녁|밤)"
    /** The part of the day said right before the hour: "밤 9시", "오후에 네 시", "저녁때 7시". */
    private val PART_BEFORE=Regex(PART+"\\s*(?:에는|에|엔|때)?\\s*$")
    /** The same words elsewhere in the text ("낮추죠" and "밤새" are none). */
    private val PART_WORD=Regex("(?<![가-힣])$PART(?!\\s?(?:추|춰|은\\s|아|습|새))")
    /** An hour: "14:00", or "4시" with what may follow the word (a space, a number, a particle), so "시공사", "시안" and "시간" are no hour. */
    private val HOUR=Regex("(?<![\\d:.])(\\d{1,2})(?::([0-5]\\d)(?![\\d:])|\\s*시(?![가-힣])|\\s*시(?=에|까지|부터|로|으로|쯤|정도|정각|경|반|이|요|는|은|가|를|면|만|엔|전|넘|인|였|죠|예|랑|나|하|즈음|지나|입|고))")
    private val HALF=Regex("^\\s*반(?!\\s*(?:장|입|출|납|품|대|드|복|나절|영))")
    private val MINUTE=Regex("^\\s*(\\d{1,2}|오|이)\\s*분")
    /** "네 시 십분 전", "4시 되기 10분 전", "세 시 30분 뒤": not the hour that was said. */
    private val OFFSET=Regex("^[^0-9]{0,8}(\\d{1,2}|오|이)\\s*분\\s*(?:전|뒤|후|있다|이따)")
    /** Two hours in a row are a guess at one ("두 세시쯤", "1~2시", "2시나 3시", "9시 10시쯤", "2시에서 3시 사이"). */
    private val JOINED=Regex("(?:\\d{1,2}(?:\\s*시(?:\\s*반|\\s*\\d{1,2}\\s*분)?)?\\s*(?:[~\\-–\\u00B7,/]|이나|나|아니면|또는|혹은)|\\d{1,2}\\s*시(?:\\s*반|\\s*\\d{1,2}\\s*분)?|\\d{1,2}\\s*에서)\\s*(?:$PART\\s*)?$")
    private val JOINS=Regex("^(?:\\s*반|\\s*\\d{1,2}\\s*분)?\\s*(?:[~\\-–\\u00B7,/]|이나|나|아니면|또는|혹은)?\\s*(?:$PART\\s*)?\\d{1,2}(?:\\s*시(?!간)|:\\d)")
    /** Not at that hour but around it: "세 시 이후", "두 시 전까지", "네 시 전후", "세 시 넘어서"; "세 시 전화" is the hour. */
    private val AROUND=Regex("^(?:\\s*반|\\s*\\d{1,2}\\s*분)?\\s*(?:이후|이전|전\\s*(?:까지|에|엔|후|쯤|으로|$)|후|넘|지나)")
    /** "세시엔 안돼요", "두 시는 어려워요": the hour that will not do. */
    private val REFUSED=Regex("^[^0-9.?!]{0,8}?(?:안\\s*(?:돼|되|될|됩|된|가|와|하|할|해)|못\\s*(?:가|갈|갑|와|해|하|할|오|올|봐|맞)|힘들|어려|어렵|곤란|불가)")
    /** "아까 2시에", "어제 두 시에": told, not agreed. */
    private val TOLD=Regex("(?:아까|어제|어저께|그제|그저께|방금|지난번?)[^0-9]{0,8}$")
    /** "2시 30에": minutes without their word, so the hour alone is not what was said. */
    private val LOOSE_MINUTE=Regex("^\\s*\\d{1,2}(?=\\s|에|까지|쯤|으로|로|이|요|$)(?!\\s*(?:분|시))")
    private val BETWEEN=Regex("^\\s*[^0-9]{0,3}(?:에서|부터|하고|랑|와|과)?\\s*(?:$PART\\s*)?(?:\\d{1,2}\\s*시(?:\\s*반)?)?\\s*사이")
    private val NATIVES=listOf("한","두","세","네","다섯","여섯","일곱","여덟","아홉","열","열한")
    /** "열 한시", written apart: eleven, not one. */
    private val SPLIT=Regex("(?<![가-힣])(?:열|스물|십|이십)\\s*$")
    /** The hour said is the one given up: "두 시 말고", "두 시가 아니라". */
    private val GIVEN_UP=Regex("^(?:\\s*반|\\s*\\d{1,2}\\s*분)?(?:에|가|는|이)?\\s*(?:말고|아니고|아니라)")
    /** The hour [h] (1 to 12) in the part of the day [part], 0 to 23; null when the two do not go together or the day would be unsure ("밤 12시"). */
    private fun inPart(part:String,h:Int):Int? = when(part) {
        "새벽" -> h.takeIf { it in 1..6 };"아침" -> h.takeIf { it in 5..11 };"오전" -> h.takeIf { it in 1..11 }
        "점심" -> when(h) { 11,12 -> h;in 1..3 -> h+12;else -> null }
        "낮" -> when(h) { in 10..12 -> h;in 1..5 -> h+12;else -> null }
        "오후" -> if(h==12) 12 else h+12
        "저녁" -> if(h in 4..11) h+12 else null
        else -> if(h in 6..11) h+12 else null // 밤
    }
    /** Every time [text] says, "HH:MM"; a time that can be read two ways is left out (모르면 비운다). Without a part of the day an
     * hour is one of 07:00 to 16:59 (five and six may be either half), unless a part named elsewhere in the text would make it the other half. */
    fun read(text:String):List<String> {
        val t=NumberGuard.normalize(STUCK.replace(text,"$1 "));val out=ArrayList<String>()
        val parts=PART_WORD.findAll(t).toList();val own=HashSet<Int>() // parts said right before an hour, by where they start
        val hours=HOUR.findAll(t).map { m -> m to PART_BEFORE.find(t.substring(0,m.range.first)) }.toList()
        hours.forEach { (_,p) -> if(p!=null) own+=p.range.first }
        for((m,part) in hours) {
            val said=m.groupValues[1].toInt();val before=t.substring(0,m.range.first);val after=t.substring(m.range.last+1);val colon=m.groupValues[2]
            if(said !in 1..23 || JOINED.containsMatchIn(before) || JOINS.containsMatchIn(after) || BETWEEN.containsMatchIn(after) || GIVEN_UP.containsMatchIn(after)) continue
            if(said in 2..12 && Regex("(?<![가-힣])"+NATIVES[said-2]+"\\s*$").containsMatchIn(before)) continue
            if(SPLIT.containsMatchIn(before) || TOLD.containsMatchIn(before) || listOf(OFFSET,AROUND,REFUSED,LOOSE_MINUTE).any { it.containsMatchIn(after) }) continue
            val minute=when { colon.isNotEmpty() -> colon.toInt();HALF.containsMatchIn(after) -> 30
                else -> MINUTE.find(after)?.groupValues?.get(1)?.let { when(it) { "오" -> 5;"이" -> 2;else -> it.toInt() } } ?: 0 }
            if(minute>59) continue
            val p=part?.groupValues?.get(1)
            val hour=when {
                // Written in 24 hours: "16시", "09:00". A part that says otherwise makes it unsure.
                said>12 || (colon.isNotEmpty() && m.groupValues[1].startsWith("0")) -> said.takeIf { p==null || inPart(p,if(said>12) said-12 else said)==said }
                p!=null -> inPart(p,said)
                said==5 || said==6 -> null // ready-mixed concrete comes at six in the morning, a meeting at six in the evening
                else -> { val day=if(said<7) said+12 else said
                    // "저녁 먹고 7시에", "밤 9시에서 10시로": the part may hold for this hour too.
                    day.takeIf { parts.none { o -> (o.range.first !in own || o.range.first<m.range.first) && inPart(o.groupValues[1],said).let { it!=null && it!=day } } } }
            } ?: continue
            out+="%02d:%02d".format(Locale.ROOT,hour,minute)
        }
        if(NOON.containsMatchIn(t)) out+="12:00"
        return out
    }
    private val NOON=Regex("(?<![가-힣])정오(?!\\s*(?:표|답))")
    /** [text] says [time] and it can be read no other way. */
    fun said(time:String,text:String):Boolean=time in read(text)
    /** [time] on [due] is before the call itself ("이따 7시" said at 17:00 is not 07:00). Unknown days are not judged. */
    fun past(time:String,due:String?,callAt:java.time.LocalDateTime?):Boolean =
        callAt!=null && due?.trim()==callAt.toLocalDate().toString() && time<"%02d:%02d".format(Locale.ROOT,callAt.hour,callAt.minute)
    /** One of [numbers] (the ones the recogniser was unsure of, as written) is the hour or the minute of [time]. */
    fun unsure(time:String,numbers:List<String>):Boolean {
        val h=time.take(2).toInt();val m=time.takeLast(2).toInt()
        val mine=setOf(h,if(h>12) h-12 else h)+(if(m>0) setOf(m) else emptySet())
        return numbers.any { n -> Regex("\\d+").findAll(n).any { it.value.toIntOrNull() in mine } }
    }

    /** "오늘 14:00", "내일 14:00", "12월 24일 14:00" for an item agreed for today or later; null without a date or a time, or once
     * the day is past. The screens and the card show a day only with a time: a bare date stays unshown (v3.5 r15-0). */
    fun words(due:String?,time:String?,today:LocalDate):String? {
        val t=clean(time) ?: return null
        val day=runCatching { LocalDate.parse(due.orEmpty().trim()) }.getOrNull() ?: return null
        return when { day.isBefore(today) -> null;day==today -> "오늘 $t";day==today.plusDays(1) -> "내일 $t"
            else -> DateTimeFormatter.ofPattern("M월 d일",Locale.KOREAN).format(day)+" $t" }
    }

    /** v6.7: of the times given, by the day the result came: agreed for the day of the call itself ([SAME]), and of those the ones
     * already over when the result came ([PAST]). Kept as "<count>@<day>" beside the running counts, for a week. */
    const val SAME="same";const val PAST="pastOnArrival"
    private const val WEEK=7L
    /** The day counts [t] ([due], [time], from a call at [callMs]) adds when its result comes at [now]. A call of more than a week
     * ago (a late first pass) says nothing about how quickly results come. */
    fun arrival(due:String?,time:String,callMs:Long,now:Long):List<String> {
        val day=CallRecordStore.kstDay(callMs);val today=CallRecordStore.kstDay(now)
        if(due?.trim()!=day.toString() || day.isBefore(today.minusDays(WEEK))) return emptyList()
        val at=day.atTime(java.time.LocalTime.parse(time)).atZone(CallRecordStore.KST).toInstant().toEpochMilli()
        return listOfNotNull("$SAME@$today","$PAST@$today".takeIf { at<now })
    }
    /** Takes the day counts older than a week out of the counts [o]. */
    fun prune(o:JSONObject,today:LocalDate) { val first=today.minusDays(WEEK-1).toString()
        o.keys().asSequence().filter { '@' in it && it.substringAfter('@')<first }.toList().forEach(o::remove) }
    private fun counts(stored:Any?)=stored as? JSONObject ?: (stored as? String)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
    /** The last week's sum of [SAME] or [PAST]. */
    fun week(stored:Any?,what:String,today:LocalDate):Long { val s=counts(stored);return (0 until WEEK).sumOf { s.optLong("$what@${today.minusDays(it)}",0) } }

    /** Heartbeat `dueTime{given, unquoted, open, sameDay}`: times the analysis gave, those [said] took away, open items with a time
     * now, and the last week's times agreed for the day of the call. */
    fun heartbeat(stored:Any?,open:Int,today:LocalDate=CallRecordStore.kstDay(System.currentTimeMillis())):JSONObject {
        val s=counts(stored)
        return JSONObject().put("given",s.optLong("given",0)).put("unquoted",s.optLong("unquoted",0)).put("open",open).put("sameDay",week(s,SAME,today))
    }
}
