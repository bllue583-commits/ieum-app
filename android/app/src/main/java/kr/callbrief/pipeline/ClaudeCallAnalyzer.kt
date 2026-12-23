package kr.callbrief.pipeline

import org.json.JSONArray
import org.json.JSONObject

internal class ClaudeCallException(val code:String):Exception(code)

/** How a quote was found ([ClaudeCallAnalyzer.filter]). */
private const val PROOF_EXACT=0;private const val PROOF_CLOSE=1;private const val PROOF_LOW=2

/** Context the model gets besides the transcript. The model has no memory between calls, so everything it
 * should know about the site, the counterpart's company and the open work travels with every call. */
internal data class ClaudeCallRequest(
    val transcript:String,
    val callTimeKst:String,
    val counterpart:String?,
    val durationMs:Long,
    /** Open tasks of the counterpart's company (or of earlier calls with the same counterpart). */
    val openTasks:List<OpenTask>,
    val previousSummaries:List<String>,
    val siteMemo:String?=null,
    val person:PersonCard?=null,
    val company:CompanyCard?=null,
    /** Latest calls with this company across all its people, newest first. */
    val companyCalls:List<PastCall> =emptyList(),
    /** Only when the counterpart is unknown: the other calls of the same day. */
    val todayCalls:List<PastCall> =emptyList(),
    val companyNames:List<String> =emptyList(),
    val personNames:List<String> =emptyList(),
    /** "통화" or "문자": what the text between the transcript tags is ("메일" only on records stored before v3.7). */
    val kind:String="통화",
    /** "받은 전화" or "건 전화", from the call log. */
    val direction:String?=null,
    /** An old record of the first pass (처음 정리). */
    val firstPass:Boolean=false,
    /** The person's id in the repository ledger: fixed by phone number, which itself never leaves the phone. */
    val counterpartId:String?=null,
    /** Cross-check material (design: 통화 분석, 대조 자료): the call log's view of this call. */
    val callLog:CallLogView?=null,
    /** Recent work texts with the same person, raw, newest first, already cut to size. Quotes may come from here. */
    val recentTexts:String="",
    /** Same day, same company, other people. */
    val sameDayCompany:List<PastCall> =emptyList(),
    /** Check items finished or merged in the last [CallRecordStore.DONE_BLOCK_DAYS] days (v4.2 r23-7, was 30): not to be made
     * again; the same job finished earlier and promised again is a new one (rule 12). */
    val recentlyDone:List<DoneItem> =emptyList(),
    /** Name of a person (as in [personNames]) to what is known of them: "△△철강 과장, 오인식 김민서 김민숙". */
    val personDetails:Map<String,String> =emptyMap(),
    /** Other people who answered the same phone number before (an office number), by name. */
    val sameNumberPeople:List<String> =emptyList(),
    /** The user as entered under "내 정보" (name, company and site, title); null or blank: roles only. */
    val user:UserInfo?=null,
    /** v3.3 (DESIGN_V4 3.1-1): when each transcript line was said (and its unsure numbers), for the number guard; null for
     * texts and records stored before v3.3 (the guard then reads lines around the quote instead). Never sent. */
    val segmentTimes:NumberGuard.Times?=null,
) {
    data class UserInfo(val name:String?,val company:String?,val role:String?) {
        val empty get()=listOf(name,company,role).all { it.isNullOrBlank() }
    }
    data class CallLogView(val phoneBookName:String?,val direction:String?,val startTime:String,val durationMs:Long)
    /** r23 review 2: a finished check item of [recentlyDone] and its company (null: unknown). */
    data class DoneItem(val title:String,val company:String?=null)
    /** [asked]: the day it was asked for (YYYY-MM-DD), [company] the company it belongs to. From the call that made it (design C5),
     * each only when stored: [owner] "me", "them" or "unknown", [person] that call's counterpart by the name the screens show
     * (not the ledger id), [quote] the evidence text (masked and cut to [QUOTE_HEAD] when sent). */
    data class OpenTask(val id:String,val title:String,val due:String,val status:String,val company:String?=null,val asked:String?=null,
        val owner:String?=null,val person:String?=null,val quote:String?=null,/** v6.3: "HH:MM". */ val dueTime:String?=null)
    data class PersonCard(val name:String,val role:String?,val staff:Boolean,val company:String?)
    data class CompanyCard(val name:String,val trade:String?,val memo:String)
    data class PastCall(val date:String,val who:String?,val summary:String)
    /** Every task id the model may refer to. */
    val knownTaskIds:Set<String> get()=openTasks.map { it.id }.toSet()
    /** v6.3: the day and the minute of the call, when both are known. */
    val callAt:java.time.LocalDateTime? get()=listOfNotNull(callLog?.startTime,callTimeKst).firstNotNullOfOrNull { runCatching { java.time.LocalDateTime.parse(it.trim().take(16).replace(' ','T')) }.getOrNull() }
    /** The day the calendar starts from: the call log's real start, else the stored time ("2026-11-04 10:00 (수)"). */
    val callDay:java.time.LocalDate? get()=listOfNotNull(callLog?.startTime,callTimeKst).firstNotNullOfOrNull { runCatching { java.time.LocalDate.parse(it.trim().take(10)) }.getOrNull() }
}

internal data class ClaudeCallAnalysis(
    val summary:String,
    val keyPoints:List<String>,
    val counterpartName:String?,
    val counterpartCompany:String?,
    val promises:List<Promise>,
    val tasks:List<Task>,
    val counterpart:Counterpart?=null,
    /** Complete new site memo, or null = unchanged. */
    val siteMemo:String?=null,
    val companyMemo:String?=null,
    val companyTrade:String?=null,
    /** False when a text turns out personal: it is then dropped, not stored or summarised. */
    val business:Boolean=true,
    /** v3.3 (DESIGN_V4 3.1-6, rules v7): the answer's own "corrected" mark (a mishearing it fixed), kept as JSON text, not shown yet. */
    val corrected:String?=null,
) {
    /** Kept to read results stored before the section was merged into [tasks]; new answers have none. */
    data class Promise(val text:String,val due:String?,val owner:String,val quote:String,val quoteFuzzy:Boolean=false)
    /** [owner]: who does it, "me" (the user), "them" or "unknown". [quoteFuzzy]: the quote was not found letter for letter. */
    /** [tentative]: certainty "tentative" ("알아볼게요"), not a firm promise. */
    /** [guard]: why the number guard marked it tentative ([NumberGuard.REASONS]), empty when it did not. [corrected]: the
     * answer's "corrected" mark of this item as JSON text (rules v7), kept only. */
    data class Task(val op:String,val taskId:String?,val title:String,val due:String?,val quote:String,val company:String?=null,val owner:String="unknown",val quoteFuzzy:Boolean=false,val tentative:Boolean=false,
                    val guard:List<String> =emptyList(),val corrected:String?=null,
                    /** v6.3: the agreed time "HH:MM" ([DueTime]). [timeDropped]: the answer gave one the quote does not say. */
                    val dueTime:String?=null,val timeDropped:Boolean=false,val timeNone:Boolean=false,
                    /** v6.5: ends the same day by itself ([NowJobs]). */ val now:Boolean=false)
    data class Counterpart(val personName:String?,val companyName:String?,val role:String?,val isStaff:Boolean)
    fun toJson():JSONObject=JSONObject().put("summary",summary).put("keyPoints",JSONArray(keyPoints))
        .put("counterpartName",counterpartName ?: JSONObject.NULL).put("counterpartCompany",counterpartCompany ?: JSONObject.NULL)
        .put("counterpart",counterpart?.let { JSONObject().put("personName",it.personName ?: JSONObject.NULL).put("companyName",it.companyName ?: JSONObject.NULL).put("role",it.role ?: JSONObject.NULL).put("isStaff",it.isStaff) } ?: JSONObject.NULL)
        .put("siteMemo",siteMemo ?: JSONObject.NULL).put("companyMemo",companyMemo ?: JSONObject.NULL).put("companyTrade",companyTrade ?: JSONObject.NULL)
        .put("business",business).apply { corrected?.let { put("corrected",rawJson(it)) } }
        .put("promises",JSONArray().apply { promises.forEach { put(JSONObject().put("text",it.text).put("due",it.due ?: JSONObject.NULL).put("owner",it.owner).put("quote",it.quote).put("quoteFuzzy",it.quoteFuzzy)) } })
        .put("tasks",JSONArray().apply { tasks.forEach { put(JSONObject().put("op",it.op).put("taskId",it.taskId ?: JSONObject.NULL).put("title",it.title).put("due",it.due ?: JSONObject.NULL).put("dueTime",it.dueTime ?: if(it.timeNone) DueTime.NONE else JSONObject.NULL).put("quote",it.quote).put("company",it.company ?: JSONObject.NULL).put("owner",it.owner).put("certainty",if(it.tentative) "tentative" else "sure").put("quoteFuzzy",it.quoteFuzzy)
            .apply { if(it.timeDropped) put("timeDropped",true);if(it.now) put("nature","now");if(it.guard.isNotEmpty()) put("guard",JSONArray(it.guard));it.corrected?.let { c -> put("corrected",rawJson(c)) } }) } })
    companion object {
        /** A value of any JSON type as JSON text ("corrected" is kept whatever shape rules v7 gives it); null when absent. */
        internal fun rawText(o:JSONObject,k:String):String? { if(!o.has(k) || o.isNull(k)) return null
            return when(val v=o.opt(k)) { is String -> JSONObject.quote(v);else -> v.toString() }.takeIf { it.length<=2000 } }
        internal fun rawJson(t:String):Any = runCatching { org.json.JSONTokener(t).nextValue() }.getOrDefault(t)
        /** Parses the model's JSON (or a stored copy of [toJson]). Fields added later are optional. */
        fun parse(o:JSONObject):ClaudeCallAnalysis {
            fun JSONObject.str(k:String)=if(isNull(k)) null else optString(k).trim().takeIf { it.isNotEmpty() }
            fun JSONArray?.objects()=if(this==null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
            val cp=o.optJSONObject("counterpart")
            val name=o.str("counterpartName") ?: cp?.str("personName")
            val company=o.str("counterpartCompany") ?: cp?.str("companyName")
            val counterpart=Counterpart(cp?.str("personName") ?: name,cp?.str("companyName") ?: company,cp?.str("role"),cp?.optBoolean("isStaff",false) ?: false)
                .takeIf { it.personName!=null || it.companyName!=null }
            return ClaudeCallAnalysis(
                o.getString("summary").trim(),
                o.optJSONArray("keyPoints")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() } }.orEmpty().take(6),
                name,company,
                o.optJSONArray("promises").objects().map { Promise(it.optString("text").trim(),it.str("due"),it.optString("owner","unknown").lowercase(),it.optString("quote").trim(),it.optBoolean("quoteFuzzy",false)) },
                o.optJSONArray("tasks").objects().map { Task(it.optString("op").lowercase(),it.str("taskId"),it.optString("title").trim(),it.str("due"),it.optString("quote").trim(),it.str("company"),it.optString("owner","unknown").lowercase(),it.optBoolean("quoteFuzzy",false),
                    it.optString("certainty").trim().lowercase()=="tentative",
                    it.optJSONArray("guard")?.let { g -> (0 until g.length()).map { i -> g.optString(i) }.filter { r -> r in NumberGuard.REASONS } }.orEmpty(),rawText(it,"corrected"),
                    DueTime.clean(it.str("dueTime")),it.optBoolean("timeDropped",false),DueTime.isNone(it.str("dueTime")),it.optString("nature").trim().lowercase()=="now") },
                counterpart,o.str("siteMemo"),o.str("companyMemo"),o.str("companyTrade"),o.optBoolean("business",true),rawText(o,"corrected"))
        }
    }
}

/** Builds the request text for a record and checks the scheduled task's answer: only quote-backed tasks survive. */
internal class ClaudeCallAnalyzer {
    companion object {
        /** A quote shorter than this many letters and digits proves nothing ("네네"). */
        const val MIN_QUOTE=8
        /** v6.3: letters before a quote that are read with it for a time ("밤 9시" quoted from "9시"). */
        const val BEFORE_QUOTE=8
        /** At most this many check items from one record. */
        const val MAX_TASKS=5
        /** A copied quote that is not letter for letter in the text still counts when this share of its 3-letter pieces is. */
        const val FUZZY_COVERAGE=0.9
        private fun nullable(type:String)=JSONObject().put("type",JSONArray().put(type).put("null"))
        private fun str(description:String?=null)=JSONObject().put("type","string").apply { if(description!=null)put("description",description) }
        private fun enum(vararg values:String)=JSONObject().put("type","string").put("enum",JSONArray(values.toList()))
        private fun obj(vararg props:Pair<String,JSONObject>)=JSONObject().put("type","object")
            .put("properties",JSONObject().apply { props.forEach { (k,v)->put(k,v) } })
            .put("required",JSONArray(props.map { it.first })).put("additionalProperties",false)
        private fun array(items:JSONObject,description:String?=null)=JSONObject().put("type","array").put("items",items).apply { if(description!=null)put("description",description) }
        private fun date()=nullable("string").put("description","YYYY-MM-DD 또는 null")
        val SCHEMA:JSONObject get()=obj(
            "summary" to str("한국어 2~3문장 요약"),
            "keyPoints" to array(str(),"핵심 내용, 최대 6개"),
            "counterpartName" to nullable("string"),
            "counterpartCompany" to nullable("string"),
            "counterpart" to obj("personName" to nullable("string"),"companyName" to nullable("string"),"role" to nullable("string"),"isStaff" to JSONObject().put("type","boolean")),
            "business" to JSONObject().put("type","boolean").put("description","업무와 관련 있으면 true, 개인적인 통화나 문자면 false"),
            "speakerNotes" to nullable("string").put("description","누가 말했는지 판단한 근거 한두 문장, 화면에 쓰지 않음"),
            "tasks" to array(obj("op" to enum("create","update","done_suggested"),"taskId" to nullable("string"),"title" to str(),"due" to date(),"dueTime" to nullable("string").put("description","HH:MM(24시간) 또는 null, 정했던 시각을 없애거나 새 시각을 쓸 수 없을 때 none"),
                "quote" to str("자막이나 texts 원문 그대로, 8글자 이상"),"company" to nullable("string"),
                "owner" to enum("me","them","unknown").put("description","일을 하는 쪽: 사용자 me, 상대 them, 애매하면 unknown"),
                "certainty" to enum("sure","tentative").put("description","하기로 정해졌으면 sure, 알아보겠다 정도면 tentative"),
                "nature" to enum("now","later").put("description","통화 뒤 그날 안에 전달, 이동, 전화로 끝나는 일이면 now, 그 밖이나 애매하면 later")),
                "체크할 일, 한 기록에 최대 5개"),
            "corrected" to array(obj("heard" to str("자막에 들린 표기"),"written" to str("[이름 목록]의 표기로 고쳐 쓴 것")),
                "자막 오인을 고친 이름, 호칭, 업체명(숫자, 날짜, 규격은 고치지 않음), 없으면 빈 배열"))
        /** Version of the analysis rules and result format (docs/routines/hourly.md). Requests carry it; the request file format is [FORMAT].
         * 5: the result no longer has siteMemo, companyMemo, companyTrade (the phone never used them; the task keeps the ledger).
         * 6: rules 7, 8, 11 to 16 and 19 say more (how people address each other, more date words, a surname with a title only);
         * the result format is the same as 5, so a 4 or 5 request is answered by the same rules.
         * 7 (v3.3): no person name in titles, number certainty, `corrected` (misheard names fixed from [이름 목록]).
         * 8 (v3.4, DESIGN_V4 4.3): the rules and the result format are 7's; the routine's way of running changed (a failed pull or
         * push says "확인 필요: 저장소 접근", 20 items a run, its own self-report file, the watchdog as its last step).
         * 9 (v3.7, DESIGN_V7 3.3): mail is gone (rules 15, 17 to 19 and the business description speak of calls and texts only);
         * the result keys are 8's, so an 8 request is answered by the same rules.
         * 10 (v4.2 r23-7): rule 12, [최근 끝낸 체크할 일] lists what was finished in the last 3 days only; the same job finished
         * longer ago and promised again (weekly, monthly) is a new item. The result keys are 9's.
         * 11 (v6.2): the rules and the result format are 10's; the ledger's memos moved to the morning tidy (memoMs, memoSrc).
         * 14 (v6.6): the rules and the result format are 13's; the routine takes a lock first, so two runs never answer the same requests. */
        const val PROMPT_VERSION=14
        const val FORMAT=3
        /** Site words the speech recogniser tends to mishear (design C5 [용어]). */
        val TERMS=listOf("타설","양생","레미콘","슬럼프","거푸집","동바리","배근","D10","D13","D16","D19","D22","D25","샵드로잉","기성","내역서","견적서","도면",
            "시방서","위험성평가","작업허가서","안전교육","감리","발주처","준공","검측","펌프카","크레인","비계","방수","미장","조적","설비","소방")
        /** The trades a company can have (design C5 [공종 목록]); the message lists them for the task's ledger. */
        val TRADES=listOf("철근","형틀","타설","전기","설비","소방","도장","방수","미장","조적","금속","유리","석재","토공","가설","장비","자재","안전","감리","발주처","기타")
        /** Korean public holidays (substitute and election days included), fixed per year: renew every year (design C5). */
        val HOLIDAYS:Set<java.time.LocalDate> =listOf(
            "2026-01-01","2026-02-16","2026-02-17","2026-02-18","2026-03-01","2026-03-02","2026-05-01","2026-05-05","2026-05-24","2026-05-25",
            "2026-06-03","2026-06-06","2026-07-17","2026-08-15","2026-08-17","2026-09-24","2026-09-25","2026-09-26","2026-10-03","2026-10-05",
            "2026-10-09","2026-12-25",
            "2027-01-01","2027-02-06","2027-02-07","2027-02-08","2027-02-09","2027-03-01","2027-05-01","2027-05-03","2027-05-05","2027-05-13",
            "2027-06-06","2027-07-17","2027-07-19","2027-08-15","2027-08-16","2027-09-14","2027-09-15","2027-09-16","2027-10-03","2027-10-04",
            "2027-10-09","2027-10-11","2027-12-25","2027-12-27").map(java.time.LocalDate::parse).toSet()
        const val CALENDAR_DAYS=14
        private val DAY_NAMES=listOf("월","화","수","목","금","토","일")
        /** "11/4(수, 통화일) 11/5(목) … 11/17(화)": the call day and the 13 after it, holidays marked. */
        fun calendar(from:java.time.LocalDate):String=(0 until CALENDAR_DAYS).joinToString(" ") { n ->
            val d=from.plusDays(n.toLong())
            val marks=listOfNotNull(DAY_NAMES[d.dayOfWeek.value-1],if(n==0) "통화일" else null,if(d in HOLIDAYS) "공휴일" else null)
            "${d.monthValue}/${d.dayOfMonth}(${marks.joinToString(", ")})" }
        /** What a long number becomes before it leaves the phone (design J2). */
        const val NUMBER_MASK="[번호]"
        // 11 or more digits in a row, single hyphens or spaces between them allowed (a phone number); an account number shape.
        private val LONG_NUMBER=Regex("(?<!\\d)\\d(?:[- ]?\\d){10,}(?!\\d)")
        // A 9 or 10 digit landline: area code 02 or 0xx, then 3 or 4 digits and 4, spaces or hyphens allowed (review 19).
        private val LANDLINE=Regex("(?<!\\d)0(?:2|[3-6]\\d|70)[- ]?\\d{3,4}[- ]?\\d{4}(?!\\d)")
        private val ACCOUNT=Regex("(?<!\\d)\\d{2,6}-\\d{2,6}-\\d{2,8}(?!\\d)")
        private val ISO_DAY=Regex("^(19|20)\\d{2}-\\d{1,2}-\\d{1,2}$")
        /** v3.4 (DESIGN_V4 4.3-8, D8): a mail address anywhere in a transcript or text ("kim.ms@steel.co.kr", also without a dot
         * after '@'). The domain starts with a letter, so a unit price "단가 @15,000" or "개당@1,500" stays as content. */
        private val MAIL_ADDRESS=Regex("[A-Za-z0-9._%+-]+@[A-Za-z][A-Za-z0-9-]*(?:\\.[A-Za-z0-9-]+)*")
        /** Phone and account numbers in a transcript or text replaced by [NUMBER_MASK] (a date like 2026-11-04 stays), and since
         * v3.4 mail addresses by [MessageIntake.ADDRESS_MASK] ("[메일 주소]", the mask rule 17 names; a text can carry one), first, so the digits of an
         * address are not half masked. */
        fun maskNumbers(text:String):String {
            val noMail=MAIL_ADDRESS.replace(text,MessageIntake.ADDRESS_MASK)
            // Phone numbers of every shape first (a 10-digit landline "031 123 4567" too, review 19), then long digit runs and accounts.
            // The landline shape also when a particle sticks to it ("031 123 4567로"), which the phone rule's word edge misses.
            val phones=LANDLINE.replace(kr.callbrief.core.PrivacyRules.replacePhoneTokens(noMail,NUMBER_MASK),NUMBER_MASK)
            return ACCOUNT.replace(LONG_NUMBER.replace(phones,NUMBER_MASK)) { m -> if(ISO_DAY.matches(m.value)) m.value else NUMBER_MASK }
        }
        /** A name as it may leave the phone: number-shaped parts gone, any other long number masked; null when nothing is left. */
        fun safeName(name:String?):String? = CallRecordStore.noNumber(name)?.let { maskNumbers(it).trim() }?.takeIf { it.isNotEmpty() && it!=NUMBER_MASK }
        /** Who the user is, in roles only (no name, company or site): the first block of every request when "내 정보" is empty. */
        const val USER_PROFILE="건설사 직원(부장), 건설 현장 한 곳을 맡고 있습니다. 협력업체와 같은 회사 직원에게 일을 시키고 받는 통화가 많습니다. 상대가 \"부장님\"이라고 부르면 듣는 쪽이 사용자입니다."
        private fun durationText(ms:Long)=if(ms<=0) "미상" else "${ms/60000}분 ${(ms/1000)%60}초"
        private fun clip(t:String,n:Int)=t.replace(Regex("\\s+")," ").trim().let { if(it.length>n) it.take(n-1)+"…" else it }
        /** Letters of an open task's evidence quote sent with it (design C5). */
        const val QUOTE_HEAD=40
        /** Open tasks as sent: owner, person and quote only when known (a missing key = not known); the quote's numbers masked before it is cut. */
        private fun tasksJson(list:List<ClaudeCallRequest.OpenTask>,max:Int)=JSONArray().apply { list.take(max).forEach { t ->
            put(JSONObject().put("taskId",t.id).put("title",clip(t.title,80)).put("due",t.due).put("dueTime",t.dueTime ?: JSONObject.NULL).put("status",t.status).put("company",t.company ?: JSONObject.NULL).apply {
                t.asked?.let { put("askedOn",it) }
                t.owner?.trim()?.lowercase()?.takeIf { it in setOf("me","them","unknown") }?.let { put("owner",it) }
                CallRecordStore.noNumber(t.person)?.let { put("person",clip(it,20)) }
                t.quote?.let { maskNumbers(it).replace(Regex("\\s+")," ").trim() }?.takeIf { it.isNotEmpty() }?.let { put("quote",it.take(QUOTE_HEAD)) } }) } }
        private fun pastCalls(list:List<ClaudeCallRequest.PastCall>,max:Int)=list.take(max).joinToString("") { c ->
            val head=listOfNotNull(c.date.takeIf { it.isNotBlank() },c.who?.takeIf { it.isNotBlank() }).joinToString(" ")
            "\n- "+(if(head.isEmpty()) "" else "$head: ")+clip(c.summary,240) }
        fun userMessage(r:ClaudeCallRequest):String=buildString {
            val u=r.user?.takeIf { !it.empty }
            append("[사용자] ")
            if(u==null) append(USER_PROFILE) else append(listOfNotNull(u.name?.takeIf { it.isNotBlank() }?.let { "이름 ${clip(it,20)}" },
                u.company?.takeIf { it.isNotBlank() }?.let { clip(it,40) },u.role?.takeIf { it.isNotBlank() }?.let { clip(it,20) }).joinToString(", ")).append(". ").append(USER_PROFILE)
            append('\n')
            if(r.firstPass) append("[처음 정리] 지난 기록이에요.\n")
            append("종류: ").append(r.kind).append('\n')
            append(r.kind).append(" 시각: ").append(r.callTimeKst).append('\n')
            // A bare phone number (or an address on a record from before v3.7) is not sent: the person is known by id (design:
            // 장부의 원본); a name with a number in it loses the number.
            val shown=r.counterpart?.takeIf { it.isNotBlank() }?.let { c -> if(CallRecordStore.isContact(CallRecordStore.counterpartKey(c))) "전화부에 없는 번호" else safeName(c) ?: "전화부에 없는 번호" }
            append("전화부 이름: ").append(shown ?: "미상").append('\n')
            r.counterpartId?.let { append("상대 id: ").append(it).append('\n') }
            r.callLog?.let { l -> append("[통화기록] ").append(listOfNotNull(safeName(l.phoneBookName)?.let { "전화부 이름 $it" },l.direction,"실제 시각 ${l.startTime}",
                "길이 ${durationText(l.durationMs)}").joinToString(", ")).append('\n') }
            if(r.kind=="통화") append("통화 길이: ").append(durationText(r.durationMs)).append('\n')
            (r.direction ?: r.callLog?.direction)?.let { append("[통화 방향] ").append(it).append('\n') }
            r.callDay?.let { append("[달력] ").append(calendar(it)).append('\n') }
            append("[용어] ").append(TERMS.joinToString(", ")).append('\n')
            append("[공종 목록] ").append(TRADES.joinToString(", ")).append('\n')
            append("\n[현장 상황 메모] ").append(r.siteMemo?.takeIf { it.isNotBlank() }?.let { clip(it,600) } ?: "아직 없음").append('\n')
            val p=r.person;val c=r.company
            // ", " not the middle dot: rule 5 bans it in answers, and the request must not show it to be copied (v2.4).
            if(p==null && c==null) append("[상대] 아직 모르는 상대예요. 자막에서 이름과 업체를 찾아 주세요.\n")
            if(p!=null) append("[상대] ").append(p.name).append(p.role?.let { ", $it" } ?: "").append(", ").append(if(p.staff) "우리 회사 직원" else p.company ?: "업체 미상").append('\n')
            if(r.sameNumberPeople.isNotEmpty()) append("[이 번호를 쓰는 사람들] ").append(r.sameNumberPeople.joinToString(", ")).append(" (자막에서 본인 이름을 말한 쪽이 이번 상대입니다)\n")
            if(c!=null) {
                append("[업체] ").append(c.name).append(c.trade?.let { ", 공종 $it" } ?: "").append('\n')
                append("[업체 메모] ").append(c.memo.takeIf { it.isNotBlank() }?.let { clip(it,400) } ?: "아직 없음").append('\n')
                append("[이 업체와의 최근 통화(새것부터)]")
                if(r.companyCalls.isEmpty()) append(" 없음") else append(pastCalls(r.companyCalls,5))
                append('\n')
            } else if(p!=null) {
                append("[이 상대와의 최근 통화 요약]")
                if(r.previousSummaries.isEmpty()) append(" 없음")
                r.previousSummaries.take(3).forEach { append("\n- ").append(clip(it,240)) }
                append('\n')
            } else {
                val today=r.todayCalls.ifEmpty { r.previousSummaries.map { ClaudeCallRequest.PastCall("",null,it) } }
                append("[오늘 다른 통화 요약]")
                if(today.isEmpty()) append(" 없음") else append(pastCalls(today,5))
                append('\n')
            }
            append(if(c!=null) "[이 업체의 열린 체크할 일(JSON)] " else "[이 상대의 열린 체크할 일(JSON)] ").append(tasksJson(r.openTasks,30)).append('\n')
            val companies=r.companyNames.take(60);val people=r.personNames.take(300)
            fun person(n:String)=r.personDetails[n]?.let { "$n($it)" } ?: n
            append("[이름 목록] 업체: ").append(companies.joinToString(", ").ifEmpty { "없음" }).append(" / 사람: ").append(people.joinToString(", ") { person(it) }.ifEmpty { "없음" })
            if(r.sameDayCompany.isNotEmpty()) append("\n[같은 날 같은 업체의 다른 기록]").append(pastCalls(r.sameDayCompany,5))
            // r23 review 2: with the item's company as [이름 목록] writes it, when known: "제목(업체)".
            if(r.recentlyDone.isNotEmpty()) append("\n[최근 끝낸 체크할 일] ").append(r.recentlyDone.take(15).joinToString(", ") { d -> clip(d.title,60)+(d.company?.let { "(${clip(it,30)})" } ?: "") })
            if(r.recentTexts.isNotBlank()) append("\n\n[이 상대와 최근 7일 업무 문자]\n<texts>\n").append(maskNumbers(r.recentTexts)).append("\n</texts>")
            append("\n\n<transcript>\n").append(maskNumbers(r.transcript)).append("\n</transcript>")
        }
    }

    /** Keeps only items whose quote really is in the transcript and whose taskId was offered. Names the model
     * could not have read anywhere (transcript, phone-book name, name list) are dropped; memos are length-limited.
     * A quote must be at least [MIN_QUOTE] letters, appear once in the transcript (or, failing that, once in the texts),
     * or else cover [FUZZY_COVERAGE] of its 3-letter pieces (kept with quoteFuzzy); a quote said more than once is kept with quoteFuzzy too. At most [MAX_TASKS] items stay.
     * [stillOpen]: task ids open now, besides those the request offered (a result may arrive after the list changed). */
    internal fun filter(a:ClaudeCallAnalysis,r:ClaudeCallRequest,stillOpen:Set<String> =emptySet()):ClaudeCallAnalysis {
        val known=r.knownTaskIds+stillOpen
        // Spaces and punctuation are ignored: segments are joined without spaces and the model tidies them when copying.
        // Compared with the text as it was sent: long numbers masked (J2).
        val callText=maskNumbers(r.transcript);val textsText=maskNumbers(r.recentTexts)
        val inCall=NameKey.bare(callText);val inTexts=NameKey.bare(textsText)
        fun count(text:String,q:String):Int { var n=0;var i=text.indexOf(q);while(i>=0) { n++;i=text.indexOf(q,i+1) };return n }
        /** The sentences of a text (split at line ends and . ? ! 。), each bare; joined they are the bare text. */
        fun sentences(t:String)=t.split(Regex("[\\n.?!。]+")).map { NameKey.bare(it) }.filter { it.isNotEmpty() }
        /** A quote said more than once proves an item only when a key word of its title is said next to one of its times:
         * in the sentences it spans, the one before or the one after (design E7, 3.4). */
        fun nearTitleWord(b:String,title:String):Boolean {
            val words=title.split(Regex("\\s+")).map { NameKey.bare(it) }.filter { it.length>=2 && it !in NameKey.ACTIONS && it !in NameKey.TITLES }
            if(words.isEmpty()) return false
            for(raw in listOf(callText,textsText)) {
                val list=sentences(raw);val ends=IntArray(list.size);var at=0
                list.forEachIndexed { i,s -> at+=s.length;ends[i]=at } // sentence i covers [ends[i]-len, ends[i])
                val bare=list.joinToString("")
                fun sentenceAt(pos:Int)=ends.indexOfFirst { pos<it }
                var p=bare.indexOf(b)
                while(p>=0) {
                    val first=sentenceAt(p);val last=sentenceAt(p+b.length-1)
                    val from=if(first>0) ends[first-1]-list[first-1].length else 0
                    val to=ends[minOf(list.size-1,last+1)]
                    if(words.any { bare.substring(from,to).contains(it) }) return true
                    p=bare.indexOf(b,p+1)
                }
            }
            return false
        }
        /** null: no proof; [PROOF_EXACT]: found letter for letter; [PROOF_CLOSE]: found closely; [PROOF_LOW]: only 70 to 90% of it (v3.3: kept, tentative). */
        fun proofOf(q:String,title:String):Int? {
            val b=NameKey.bare(q);if(b.length<MIN_QUOTE) return null
            val c=count(inCall,b);val t=count(inTexts,b)
            if(c==1 || (c==0 && t==1)) return PROOF_EXACT
            // Said several times (a repeated phrase, a looping transcript): only next to what the title is about, and only as a close match.
            if(c+t>1) return if(nearTitleWord(b,title)) PROOF_CLOSE else null
            // Close: one stretch of the call (or of the texts) the quote's length plus 20% holds 90% of its 3-letter pieces.
            val cover=maxOf(NameKey.windowCoverage3(b,inCall),NameKey.windowCoverage3(b,inTexts))
            return when { cover>=FUZZY_COVERAGE -> PROOF_CLOSE;cover>=NumberGuard.QUOTE_LOW -> PROOF_LOW;else -> null }
        }
        fun proof(q:String,title:String):Boolean? = proofOf(q,title)?.takeIf { it!=PROOF_LOW }?.let { it!=PROOF_EXACT }
        // The number guard (DESIGN_V4 3.1-1) reads the lines of the call (and of the texts) as they were sent.
        val callLines=r.transcript.split("\n").map(::maskNumbers);val textLines=r.recentTexts.split("\n").map(::maskNumbers)
        val callDay=r.callDay
        fun iso(d:String?)=d?.trim()?.takeIf { Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(it) && runCatching { java.time.LocalDate.parse(it) }.isSuccess }
        val heard=NameKey.squash(r.transcript+r.recentTexts+(r.callLog?.phoneBookName ?: ""))
        val names=r.companyNames+r.personNames+listOfNotNull(r.counterpart,r.person?.name,r.person?.company,r.company?.name)+r.openTasks.mapNotNull { it.company }
        val listed=(names.map(NameKey::canon)+names.map(NameKey::canonCompany)).toSet() // a name may be a person's or a company's
        fun seen(n:String?)=n?.trim()?.takeIf { it.isNotEmpty() }?.takeIf { x -> listOf(NameKey.canon(x),NameKey.canonCompany(x)).any { k -> k.isNotEmpty() && (k in listed || heard.contains(k)) } }
        fun memo(t:String?,max:Int)=t?.trim()?.takeIf { it.isNotEmpty() }?.take(max)
        fun owner(o:String)=if(o in setOf("me","them")) o else "unknown"
        val callAt=r.callAt
        /** v6.3: the call says [time] where [quote] was said. A quote copied letter for letter must say it itself, and still with the few
         * letters before it ("밤 " left out of the quote); one that was not may carry an invented hour, so a line near it must say it
         * (not any line of the call). An hour the recogniser was unsure of is no time. */
        fun timeOf(time:String,quote:String,exact:Boolean):Boolean {
            val inLines=NumberGuard.locate(quote,callLines)
            val (lines,at,times)=if(inLines!=null) Triple(callLines,inLines,r.segmentTimes) else Triple(textLines,NumberGuard.locate(quote,textLines) ?: return false,null)
            val spoken=times?.takeIf { it.size==lines.size }
            if(!DueTime.said(time,quote)) return false
            val said=if(exact) {
                val all=listOf(r.transcript,r.recentTexts).firstOrNull { quote.trim() in it }
                if(all!=null) { val p=all.indexOf(quote.trim());if(!DueTime.said(time,all.substring(maxOf(0,p-BEFORE_QUOTE),p).substringAfterLast('\n')+quote.trim())) return false }
                at.toList()
            } else NumberGuard.window(at,lines.size,spoken).filter { DueTime.said(time,lines[it]) }
            return said.isNotEmpty() && said.none { DueTime.unsure(time,spoken?.uncertain?.get(it).orEmpty()) }
        }
        val cp=a.counterpart?.let { ClaudeCallAnalysis.Counterpart(seen(it.personName),seen(it.companyName),it.role?.trim()?.takeIf { x -> x.isNotEmpty() }?.take(20),it.isStaff) }
            ?.let { if(it.personName==null) it.copy(role=null) else it }?.let { if(it.isStaff) it.copy(companyName=null) else it }?.takeIf { it.personName!=null || it.companyName!=null }
        return a.copy(
            counterpart=cp,siteMemo=memo(a.siteMemo,600),companyMemo=memo(a.companyMemo,400),companyTrade=memo(a.companyTrade,20),
            promises=a.promises.mapNotNull { p -> proof(p.quote,p.text)?.takeIf { p.text.isNotEmpty() }?.let { p.copy(owner=owner(p.owner),due=iso(p.due),quoteFuzzy=it) } },
            tasks=a.tasks.mapNotNull { t -> val found=proofOf(t.quote,t.title)
                if(found==null || t.title.isEmpty() || !when(t.op) { "create" -> true;"update","done_suggested" -> t.taskId in known;else -> false }) null
                else {
                    val due=iso(t.due)
                    // done_suggested changes neither title nor date: nothing to guard.
                    val v=if(t.op=="done_suggested") NumberGuard.Verdict(emptyList(),due)
                        else NumberGuard.check(t.title,due,t.quote,callLines,textLines,r.segmentTimes,callDay,lowQuote=found==PROOF_LOW)
                    // v6.3: a time is kept only when the call says it ([timeOf]); one that was given and is not kept is counted, and
                    // in an update it takes the old one away too: the time was changed, to what is not sure.
                    val given=t.dueTime?.takeIf { t.op!="done_suggested" }
                    val time=given?.takeIf { (due==null || v.due!=null) && (t.due==null || due!=null) }
                        ?.takeIf { timeOf(it,t.quote,found==PROOF_EXACT) }
                        ?.takeUnless { DueTime.past(it,v.due ?: if(t.op=="update") r.openTasks.firstOrNull { o -> o.id==t.taskId }?.due else null,callAt) }
                    // A new date that cannot be (before the call) moved the item all the same: its old time is as wrong as its old date.
                    t.copy(taskId=if(t.op=="create") null else t.taskId,company=seen(t.company),due=v.due,dueTime=time,timeDropped=given!=null && time==null,timeNone=t.op=="update" && given==null && (t.timeNone || (t.due!=null && v.due==null)),now=NowJobs.sure(t.copy(due=due,tentative=t.tentative || v.reasons.isNotEmpty()),t.dueTime!=null || t.timeNone,callDay),owner=owner(t.owner),quoteFuzzy=found!=PROOF_EXACT,
                        tentative=t.tentative || v.reasons.isNotEmpty(),guard=v.reasons)
                } }.take(MAX_TASKS))
    }

}
