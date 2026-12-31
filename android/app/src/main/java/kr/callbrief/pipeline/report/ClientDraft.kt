package kr.callbrief.pipeline.report

import kr.callbrief.pipeline.ClaudeCallAnalyzer
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * v7.1 (user 12/28): the draft of what to tell the client, on a morning with the client's meeting (tidy.md v20, the report's
 * `client {at, lines[{text, src[]}]}`). It goes out after the morning report as a guide text and the draft to copy
 * ([KakaoReport.send]), and stands on home for that day ([kr.callbrief.pipeline.HomeClient]).
 * Nobody reads it before the wife does, so the phone looks once more at what needs no source line (tools/report_check.py
 * check_client did the rest): one line that breaks a rule and the whole draft of that day is left out.
 */
internal object ClientDraft {
    /** Settings: app/config.json `kakao.client`. [ON]: guide, draft and home; [GUIDE]: guide and home; [OFF]: nothing, and the tidy writes none. */
    const val SWITCH="kakaoClient"
    const val ON="on";const val GUIDE="guide";const val OFF="off"
    const val DEFAULT=ON
    /** Settings: the last draft for the heartbeat (`kakao.client`), {day, texts, error, drop}; numbers and codes only. */
    const val LAST="kakaoClientLast"
    /** The error of a draft whose sending never came to its end (the app died in between); it is not sent again. */
    const val CUT_OFF="CUT_OFF"
    /** v7.1.1: the tidy ended too late for KakaoTalk (09:00, or the meeting had begun): the draft is on home only. */
    const val LATE="LATE"
    /** The meeting of [d] has begun (never for a draft without a time). */
    fun begun(d:Draft?,nowMs:Long):Boolean = d!=null && d.at.isNotEmpty() &&
        !java.time.Instant.ofEpochMilli(nowMs).atZone(kr.callbrief.pipeline.CallRecordStore.KST).toLocalTime().isBefore(java.time.LocalTime.parse(d.at))
    /** The day of [LAST]; empty without one. */
    fun lastDay(s:JSONObject?):String = runCatching { JSONObject(s?.optString(LAST).orEmpty()).optString("day") }.getOrDefault("")
    /** Settings (v7.1.2): the day whose morning notice has told of the draft ([kr.callbrief.pipeline.CallDigestKakao]), so it tells once. */
    const val NOTICE_DAY="clientNoticeDay"
    private fun last(s:JSONObject?,day:LocalDate):JSONObject? =
        runCatching { JSONObject(s?.optString(LAST).orEmpty()) }.getOrNull()?.takeIf { it.optString("day")==day.toString() }
    /** v7.1.2: [day]'s draft itself went over KakaoTalk: the guide and a text of it at least, and nothing that did not go. */
    fun inKakao(s:JSONObject?,day:LocalDate):Boolean = last(s,day)?.let { it.optInt("texts")>=2 && it.optString("error").isEmpty() } ?: false
    /** v7.1.2: [day]'s draft is on its way, or its sending was cut off ([CUT_OFF] is written before the first text goes). */
    fun onItsWay(s:JSONObject?,day:LocalDate):Boolean = last(s,day)?.optString("error")==CUT_OFF
    const val LINES=6;const val LINE_MAX=70;const val TEXTS=2

    fun valid(v:Any?):String? = (v as? String)?.takeIf { it==ON || it==GUIDE || it==OFF }
    fun mode(s:JSONObject?):String = valid(s?.opt(SWITCH)) ?: DEFAULT

    data class Draft(val at:String,val lines:List<String>) {
        /** The lines with their numbers, as they are sent and copied. */
        val numbered:List<String> get()=lines.mapIndexed { i,s -> "${i+1}. $s" }
    }
    /** [draft], or why there is none ([drop], a code); both null: the report has no draft. */
    data class Read(val draft:Draft?,val drop:String?=null)

    /** The same as report_check.py's CLIENT_MONEY_RE and CLIENT_REASON_RE. */
    private val MONEY=Regex("\\d\\s*(?:원|만|천|백|억|%|퍼센트|프로(?!젝|그))|[십백천만억]\\s*원(?![가-힣]*형)|[십백천]\\s*만(?![가-힣])|" +
        "[일이삼사오육칠팔구십백천]\\s*(?:억|퍼센트|프로(?!젝|그))|(?:비용|금액)[가-힣 ]*[일이삼사오육칠팔구십백천]{2}|" +
        "(?:두|세|네|몇|\\d)\\s*배(?![가-힣]*[관선수전])|대금|기성|입금|선지급|단가")
    private val REASON=Regex("때문|탓|실수(?!량|전)|달라(?![지진졌집질고는])|바람에|(?<!확)인해|관계로|사정")
    /** Dates and numbers with their unit; a digit left over after these is a number nobody can check. */
    private val DATED=Regex("(?<!\\d)\\d{1,2}(?:/\\d{1,2}\\s*[~∼-]\\s*\\d{1,2}(?![\\d/])|:\\d{2}(?!\\d))|(?:\\d{1,2}월\\s*)?\\d{1,2}\\s*일?\\s*[~∼-]\\s*\\d{1,2}\\s*일|(?:\\d{1,2}월\\s*)?\\d{1,2}\\s*일|\\d{1,2}월\\s*(?:초|중순|말|중)|(?<!\\d)\\d{1,2}/\\d{1,2}(?!\\d)|" +
        "\\d+(?:[.,]\\d+)?\\s*(?:시|분|층|동|호|차|대|개|곳|명|주|번|회|장|단계|공구|구간|세대|월|mm|cm|m|톤)")
    private val END=Regex("니다\\.?$")
    private val AT=Regex("([01]\\d|2[0-3]):[0-5]\\d")

    fun read(report:JSONObject?):Read {
        if(report==null || !report.has("client") || report.isNull("client")) return Read(null)
        val o=report.opt("client") as? JSONObject ?: return Read(null,"SHAPE")
        val a=o.opt("lines") as? JSONArray ?: return Read(null,"SHAPE")
        val lines=(0 until a.length()).map { (a.opt(it) as? JSONObject)?.opt("text") as? String ?: return Read(null,"SHAPE") }.map { it.trim() }
        if(lines.size !in 1..LINES || lines.any { KakaoReport.length(it)>LINE_MAX || '\n' in it || !END.containsMatchIn(it) }) return Read(null,"SHAPE")
        if(lines.any { MONEY.containsMatchIn(it) }) return Read(null,"MONEY")
        if(lines.any { REASON.containsMatchIn(it) }) return Read(null,"REASON")
        if(lines.any { ClaudeCallAnalyzer.maskNumbers(it)!=it }) return Read(null,"MASK")
        if(lines.any { l -> DATED.replace(l," ").any { it.isDigit() } }) return Read(null,"NUMBER")
        val d=Draft((o.opt("at") as? String)?.takeIf { AT.matches(it) }.orEmpty(),lines)
        return if(texts(d).size>TEXTS) Read(null,"SHAPE") else Read(d)
    }
    /** The numbered lines in as few texts of [KakaoReport.LIMIT] as they take, whole lines only (report_check.py client_pack). */
    fun texts(d:Draft):List<String> {
        val out=mutableListOf<String>()
        for(l in d.numbered) {
            val more=out.lastOrNull()?.let { "$it\n$l" }
            if(more!=null && KakaoReport.length(more)<=KakaoReport.LIMIT) out[out.size-1]=more else out+=l
        }
        return out
    }
    /** What the tidy leaves out on purpose (tidy.md 9-1 `client`): said, so the draft is not taken for all there is to say. */
    const val LEFT_OUT="금액, 안전, 도면과 다르게 된 것은 넣지 않았어요"
    /** The text before the draft: what it is, that it may be wrong, what is not in it, and what to do with it. */
    fun guide(day:LocalDate,d:Draft,mode:String):String = listOf(
        "[발주처 회의 ${KakaoReport.dayLabel(day)}${if(d.at.isEmpty()) "" else " ${d.at}"}] 말씀드릴 것 초안",
        "통화에서 모은 글이라 틀릴 수 있어요.",
        LEFT_OUT+".",
        "이미 말씀하신 것은 빼고, 날짜를 확인한 뒤 보내세요.",
        if(mode==GUIDE) "이음 홈에서 [복사]를 눌러 쓰세요." else "아래 글을 복사해 쓰거나 이음 홈에서 [복사]를 누르세요.").joinToString("\n")
    /** Today's draft for home, from the report the phone keeps ([ReportFetch.REPORT_BODY]); null when it is off or there is none. */
    fun today(s:JSONObject,today:LocalDate):Draft? = runCatching {
        if(mode(s)==OFF) null else s.optString(ReportFetch.REPORT_BODY).takeIf { it.isNotBlank() }?.let { JSONObject(it) }
            ?.takeIf { it.optString("day")==today.toString() }?.let { read(it).draft } }.getOrNull()
    /** The settings' [LAST] for a report that carries a draft (or one that was left out), before anything is sent. */
    fun note(day:String,r:Read,texts:Int=0,error:String?=null):String =
        JSONObject().put("day",day).put("texts",texts).put("error",error ?: "").put("drop",r.drop ?: "").toString()
}
