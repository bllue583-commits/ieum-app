package kr.callbrief.pipeline.report

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kr.callbrief.SecureSettings
import kr.callbrief.pipeline.CallPipelineStartup
import kr.callbrief.pipeline.CallRecordStore
import kr.callbrief.pipeline.ClaudeCallAnalyzer
import kr.callbrief.pipeline.PipelineSettingsKeys
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate

/**
 * v3.5 (DESIGN_V5): the morning report over KakaoTalk "나에게 보내기". Key commit: shapes only; r15-1 fills the bodies,
 * r15-3 calls [linkState]/[sendNow] from settings and reads [sentToday] in the morning notice. Signatures stay as they are.
 *
 * v3.7 (user 11/12): every morning the whole report as texts read inside KakaoTalk ([chat], [MAX_TEXTS] at most); the
 * picture below only with the [PICTURE] setting. Before (v3.5 to v3.6) two messages (0-1절 결정 B+A): a feed with the whole report drawn as one picture ([render]) and one text
 * of "오늘 챙길 일" (200 characters at most). When the picture cannot go, the text-only fallback (up to 4 texts). All the
 * words pass [ClaudeCallAnalyzer.maskNumbers] once more, so no phone number reaches Kakao. The Kakao SDK is used only by
 * [KakaoSdkSender]; tests and device-test put a fake [Sender] in [senderFactory].
 *
 * r18 (user 11/13): with two or more to-dos the report is list bubbles ([list], [deliverList]): the top to-dos by tag
 * ([TAGS]) with the tag's thumbnail, [웹으로 보기] (a static page with the masked report in the URL fragment, [webUrl]) and
 * [앱으로 보기]. When the list does not go, the texts ([chat]) go in its place; nothing goes twice.
 */
object KakaoReport {
    /** One KakaoTalk message: either a feed (image + two title lines) or a text template (200 chars at most). */
    sealed class Message {
        abstract val link:String
        data class Feed(val png:ByteArray,val title:String,val body:String,override val link:String):Message()
        data class Text(val text:String,override val link:String):Message()
        /** r18 (user 11/13): a list bubble, the head line over 2 to 5 to-dos with their tag's thumbnail, [웹으로 보기] ([webUrl],
         * none when null) and [앱으로 보기] ([link]). [templateId] above 0: sent with the user's own template from the Kakao console
         * (5 items, [customArgs]); 0: Kakao's default list template (2 or 3 items). */
        data class ListCard(val header:String,val items:List<ListItem>,override val link:String,val webUrl:String?,val templateId:Long=0):Message()
    }
    /** One to-do in a [Message.ListCard]: title = what, description = when it was asked (and who), the tag's thumbnail. */
    data class ListItem(val title:String,val desc:String,val tag:String,val imageUrl:String?=null)
    /** What [compose] makes from a report: the image report and the "오늘 챙길 일" text, plus the text-only fallback. */
    data class Composed(val feed:Message.Feed?,val todayText:Message.Text?,val fallback:List<Message.Text>,
        /** v3.7 (user 11/12): the whole report as texts to read inside KakaoTalk ([chat]); what goes out by default. */
        val chat:List<Message.Text> = emptyList(),
        /** r18 (user 11/13): the to-dos as list bubbles (1 or 2; empty when there are fewer than two to-dos). */
        val list:List<Message.ListCard> = emptyList(),
        /** v4.4 r25-2: the web view the bubbles carry (its fragment's length and how many blocks gave up lines), null without one. */
        val web:Web?=null,
        /** v6.6: the phone's own report only: yesterday's calls in one text ([yesterdayText]), sent after the bubbles, and how many
         * of them have their line in it. */
        val yesterday:Message.Text?=null,val yesterdayLines:Int=0,
        /** v7.1.2: the calls summed up late in one text ([lateText]), sent after the bubbles; null below [LATE_TEXT_MIN]. */
        val late:Message.Text?=null)
    /** Sending seam (real Kakao SDK in the app, a fake in tests and device-test). Returns null on success, else an error code.
     * [uploadImage] returns the uploaded image's URL (null, or a thrown [Failure] with its code, when it did not go up). */
    interface Sender {
        suspend fun uploadImage(png:ByteArray):String?
        suspend fun send(message:Message,imageUrl:String?):String?
    }
    /** Link state shown in settings. */
    enum class Link { UNAVAILABLE, NOT_LINKED, LINKED, BROKEN }
    /** A Kakao call that failed with a known code (ASCII, 80 chars at most). */
    class Failure(val code:String):Exception(code)

    @Volatile var senderFactory:((Context)->Sender)?=null

    // ---- limits (DESIGN_V5 0-1절, 1절, 2.1-3) ----
    /** A text template holds 200 characters (a Hangul syllable and a line break count one each). */
    const val LIMIT=200
    /** One line of the report as the routine writes it is 60 characters; longer lines are cut (no ellipsis). */
    const val LINE_MAX=80
    /** "오늘 챙길 일" in the daily text. */
    const val TODAY_TEXT_ITEMS=4
    const val BUTTON="이음에서 보기"
    /** r18 (user 11/13): the list bubble's two buttons. */
    const val WEB_BUTTON="웹으로 보기";const val APP_BUTTON="앱으로 보기"
    /** v3.7 (user 11/12, "카톡 안에서 다 보고 싶다"): the report goes as texts only, each read in the chat as it is; a text with
     * this link has no button and a touch leads nowhere. Only the last text carries [BUTTON]. */
    const val NO_LINK=""
    /** The report in at most this many texts (user 11/13: three bubbles); see [chat] for what gives way. */
    const val MAX_TEXTS=3
    internal val CHAT_LINE_STEPS=intArrayOf(LINE_MAX,60,45)
    const val CHAT_MORE="나머지는 이음에서 볼 수 있어요"
    /** Settings key (no screen): true brings the picture report (v3.5 to v3.6) back. */
    const val PICTURE="kakaoPicture"
    const val WIDTH=1080
    const val MAX_HEIGHT=2400
    const val MAX_PNG=5*1024*1024
    /** Pause between two messages (the feed and the text; the fallback texts). */
    const val GAP_MS=1_000L
    /** Codes of a token Kakao no longer takes (expired, withdrawn consent): the link is down until the user links again. */
    const val TOKEN_PREFIX="TOKEN_"
    /** The sources of [PipelineSettingsKeys.REPORT_SOURCE]. */
    const val SOURCE_ROUTINE="routine"
    const val SOURCE_PHONE="phone"
    /** Results that are not a failure to count. */
    const val ALREADY_SENT="ALREADY_SENT"
    const val NOT_LINKED="NOT_LINKED"
    const val UNAVAILABLE="UNAVAILABLE"
    const val NO_REPORT="NO_REPORT"

    /** r18: the user's own list template (5 items) from the Kakao console (CI variable IEUM_KAKAO_LIST_TEMPLATE_ID, 0 = none)
     * and the web view's address (IEUM_KAKAO_WEB_BASE, "" = no [웹으로 보기]); tests replace them. */
    @Volatile internal var listTemplateId:()->Long={ kr.callbrief.BuildConfig.KAKAO_LIST_TEMPLATE_ID }
    @Volatile internal var webBase:()->String={ kr.callbrief.BuildConfig.KAKAO_WEB_BASE }
    /** The PNG of a tag's thumbnail (res/drawable-nodpi/kakao_tag_<tag>.png); tests replace it. */
    @Volatile internal var tagPng:(Context,String)->ByteArray?={ c,tag -> resourcePng(c,tag) }
    private fun resourcePng(c:Context,tag:String):ByteArray? {
        val id=when(tag) {
            "important" -> kr.callbrief.R.drawable.kakao_tag_important;"confirm" -> kr.callbrief.R.drawable.kakao_tag_confirm
            "request" -> kr.callbrief.R.drawable.kakao_tag_request;"regular" -> kr.callbrief.R.drawable.kakao_tag_regular
            "optional" -> kr.callbrief.R.drawable.kakao_tag_optional;else -> return null }
        return c.resources.openRawResource(id).use { it.readBytes() }
    }
    /** The build's Kakao native app key (CI secret IEUM_KAKAO_APP_KEY); tests replace it. */
    @Volatile internal var appKey:()->String={ kr.callbrief.BuildConfig.KAKAO_APP_KEY }
    /** Waits between messages; tests make it instant. */
    @Volatile internal var pause:suspend (Long)->Unit={ kotlinx.coroutines.delay(it) }
    @Volatile internal var clock:()->Long={ System.currentTimeMillis() }
    /** The Kakao login (the SDK in the app); tests replace it. Returns null on success, else a code. */
    @Volatile internal var linker:(suspend (Context)->String?)?=null
    /** v3.7 r17-2: counts [day]'s calls for the report (by the report's generatedMs when given); tests replace it. */
    @Volatile internal var coverageOf:((Context,LocalDate,Long?)->CallRecordStore.DayCoverage?)?=null
    private fun storeCoverage(app:Context,day:LocalDate,by:Long?)=kr.callbrief.IeumApplication.store(app).dayCoverage(day,by)
    /** The application context, kept by [init], so [compose] draws with the app's own typeface. */
    @Volatile private var appContext:Context?=null
    private val sending=Mutex()
    private const val TAG="ieum.kakao"

    /** False when the build has no Kakao app key: the feature hides itself in settings. */
    fun available():Boolean = appKey().isNotBlank()

    /** Once, from the app's start ([kr.callbrief.IeumApplication]): the Kakao SDK learns the app key. Never throws. */
    fun init(app:Context) {
        appContext=app.applicationContext
        if(!available()) return
        runCatching { KakaoSdkSender.init(app.applicationContext,appKey()) }.onFailure { Log.w(TAG,"sdk not started: ${it.javaClass.simpleName}") }
    }

    fun linkState(app:Context):Link {
        if(!available()) return Link.UNAVAILABLE
        val s=settings(app) ?: return Link.NOT_LINKED
        return when {
            s.optBoolean(PipelineSettingsKeys.KAKAO_LINKED,false) -> Link.LINKED
            s.optString(PipelineSettingsKeys.KAKAO_LAST_ERROR).startsWith(TOKEN_PREFIX) -> Link.BROKEN
            else -> Link.NOT_LINKED
        }
    }

    /** Settings [카카오톡으로 받기] (r15-3): the Kakao login with the KakaoTalk app when it is there, else the account login,
     * asking for `talk_message` only. [activity] must be an Activity. Null on success (linked), else a code ("CANCELLED" …). */
    suspend fun link(activity:Context):String? {
        if(!available()) return UNAVAILABLE
        val code=runCatching { (linker ?: KakaoSdkSender::login)(activity) }.getOrElse { (it as? Failure)?.code ?: "SDK_"+it.javaClass.simpleName }
        // r15-4 (L7): the encrypted settings are written off the main thread (link runs from a button's coroutine).
        if(code==null) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            save(activity) { it.put(PipelineSettingsKeys.KAKAO_LINKED,true).put(PipelineSettingsKeys.KAKAO_LAST_ERROR,"") } }
        // v3.6.1: a failed login keeps its reason for the heartbeat (`kakao.error`), so a Kakao console problem (login off,
        // key hash, consent, member) shows as a code instead of nothing. "LINK_" keeps it from reading as a broken token.
        else if(code!="CANCELLED") kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            save(activity) { it.put(PipelineSettingsKeys.KAKAO_LINKED,false).put(PipelineSettingsKeys.KAKAO_LAST_ERROR,code("LINK_"+code)) } }
        return code?.let(::code)
    }
    /** Turns the link off on this phone (the SDK token is dropped too). */
    suspend fun unlink(app:Context) {
        if(linker==null && available()) runCatching { KakaoSdkSender.logout() }
        save(app) { it.put(PipelineSettingsKeys.KAKAO_LINKED,false).put(PipelineSettingsKeys.KAKAO_LAST_ERROR,"") }
    }

    // ---- compose (DESIGN_V5 1절 and 0-1절) ----------------------------------------------------------------------------
    /** One report read with every word masked once more; lists already cut to the routine's own maxima. */
    internal data class Report(val day:LocalDate,val calls:Int,val newChecks:Int,val todayChecks:Int,
                               val yesterday:List<String>,val today:List<String>,val inProgress:List<String>,val check:List<String>,val phone:Boolean,
                               /** v3.7 r17-2 (M3): yesterday's calls still waiting for their text or analysis (head.pendingCalls, recounted by the phone right before the send). */
                               val pending:Int=0,
                               /** v3.7 r17-2 (M4): calls from before yesterday summed up after the last report ("late", 5 at most), "who: what". */
                               val late:List<String> =emptyList(),
                               /** r18: the to-dos for the list bubbles, sorted by [TAGS] (stable), 10 at most. */
                               val items:List<ListItem> =emptyList(),
                               /** v4.0 r21-1: yesterday's calls whose text could not be made (head.failedCalls, recounted by the phone right before the send). */
                               val failed:Int=0,
                               /** v4.4 r25-2: answers awaited (tidy.md v12 `waiting`, 20 at most), for the first bubble's header. */
                               val waiting:Int=0,
                               /** v4.5 r26-2 (r26-3: today only): "오늘 흐림 2°/9°" from the forecast sent with the report ("" without one). */
                               val weather:String="",
                               /** v6.6: of [pending], the calls that have no text yet (head.untranscribedCalls, counted by the phone right before
                                * the send); the others wait for their analysis. 0 when not known: "아직 정리하지 못했어요" is true of both. */
                               val untranscribed:Int=0,
                               /** v7.1.2: how many calls and messages each line of [late] joins (tidy.md v21 `late[].n`), in its order. */
                               val lateCounts:List<Int> =emptyList())
    private val WEEK=arrayOf("월","화","수","목","금","토","일")
    /** "11/7(금)". */
    internal fun dayLabel(d:LocalDate)="${d.monthValue}/${d.dayOfMonth}(${WEEK[d.dayOfWeek.value-1]})"
    /** Masked, on one line, cut to [LINE_MAX]. */
    internal fun clean(raw:String?):String {
        val one=(raw ?: "").replace(Regex("\\s+")," ").trim()
        return cut(ClaudeCallAnalyzer.maskNumbers(one).trim(),LINE_MAX)
    }
    internal fun length(s:String)=s.codePointCount(0,s.length)
    private fun cut(s:String,max:Int):String = if(length(s)<=max) s else s.substring(0,s.offsetByCodePoints(0,max.coerceAtLeast(0))).trimEnd()
    private fun objects(a:JSONArray?):List<JSONObject> = if(a==null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    internal fun read(o:JSONObject,phoneFallback:Boolean):Report {
        val day=runCatching { LocalDate.parse(o.optString("day")) }.getOrElse { CallRecordStore.kstDay(clock()) }
        val head=o.optJSONObject("head") ?: JSONObject()
        val yesterday=objects(o.optJSONArray("yesterday")).take(8).mapNotNull { y ->
            val who=MorningBoard.text(y,"who");val what=MorningBoard.text(y,"what")
            when { what.isEmpty() -> who.ifEmpty { null };who.isEmpty() -> what;else -> clean("$who: $what") } }
        val todays=objects(o.optJSONArray("today")).take(TODAY_MAX)
        val items=todays.mapNotNull { t ->
            val what=MorningBoard.text(t,"what").ifEmpty { return@mapNotNull null }
            val who=MorningBoard.text(t,"who");val since=MorningBoard.text(t,"since")
            ListItem(what,clean(listOf(since,who).filter { it.isNotEmpty() }.joinToString(LIST_DOT)),tagOf(t))
        }.sortedBy { TAGS.indexOf(it.tag) }
        val today=todays.mapNotNull { t ->
            val what=MorningBoard.text(t,"what").ifEmpty { return@mapNotNull null }
            // The context line: who asked, and the state when there is one, else when it was asked (DESIGN_V5 1절 ③).
            val note=listOf(MorningBoard.text(t,"who"),MorningBoard.text(t,"status").ifEmpty { MorningBoard.text(t,"since") }).filter { it.isNotEmpty() }
            if(note.isEmpty()) what else clean("$what (${note.joinToString(", ")})") }
        // r25 review M: a v12 issue ({what, status}) reads "제목: 현황" as the v11 line did; a doubt says "(확인 필요)".
        val inProgress=objects(o.optJSONArray("inProgress")).take(3).mapNotNull { i ->
            val what=MorningBoard.text(i,"what").ifEmpty { return@mapNotNull null };val status=MorningBoard.text(i,"status")
            clean((if(status.isEmpty()) what else "$what: $status")+(if(i.opt("unsure")==true) " ($UNSURE_WORDS)" else "")) }
        val check=objects(o.optJSONArray("check")).take(3).mapNotNull { c ->
            val what=MorningBoard.text(c,"what").ifEmpty { return@mapNotNull null };val who=MorningBoard.text(c,"who")
            if(who.isEmpty()) what else clean("$what ($who)") }
        val late=objects(o.optJSONArray("late")).take(LATE_ITEMS).mapNotNull { y ->
            val who=MorningBoard.text(y,"who");val what=MorningBoard.text(y,"what")
            when { what.isEmpty() -> who.ifEmpty { null };who.isEmpty() -> what;else -> clean("$who: $what") }?.let { it to lateCount(y) } }
        fun n(key:String,fallback:Int)=head.optInt(key,-1).takeIf { it>=0 } ?: fallback
        val board=MorningBoard.read(o,day)
        return Report(day,n("calls",yesterday.size),n("newChecks",0),n("todayChecks",today.size),yesterday,today,inProgress,check,phoneFallback,
            n("pendingCalls",0),late.map { it.first },items,n("failedCalls",0),board.waiting.size,Weather.todayLine(board.weather,day) ?: "",
            n("untranscribedCalls",0).coerceAtMost(n("pendingCalls",0)),late.map { it.second })
    }
    /** v7.1.2: a late line's `n`, a whole number from 1 on; without one (a report before tidy.md v21), or with anything else, the line counts as 1. */
    internal fun lateCount(line:JSONObject):Int = (line.opt("n") as? Int)?.takeIf { it>=1 } ?: 1
    // ---- r18 (user 11/13): the list report ----
    /** The five tags (tidy.md v9 9-1), in the order they are shown; the thumbnails are res/drawable-nodpi/kakao_tag_<tag>.png. */
    val TAGS=listOf("important","confirm","request","regular","optional")
    const val TAG_DEFAULT="request"
    /** The separator of the list bubble the user designed (11/13: "요청일 · 업체", "챙길 일 이어서 · 외 m개"). A KakaoTalk bubble,
     * not an app screen: the screens' no-middle-dot rule (tools/check_ui_rules.py) is for the app's own text. */
    const val LIST_DOT=" · "
    const val TAG_CHECK="confirm"
    /** `today` lines read (tidy.md v9: 10 at most; before, 8). */
    const val TODAY_MAX=10
    /** A known tag as it is; else confirm for a to-do to check, else request (also for a v8 report without tags). */
    internal fun tagOf(t:JSONObject):String = t.optString("tag").takeIf { it in TAGS } ?: if(t.optBoolean("check",false)) TAG_CHECK else TAG_DEFAULT
    /** How many to-dos go in each bubble for [n] to-dos: Kakao's default list holds 2 or 3, the user's own template ([custom]) 5. */
    internal fun split(n:Int,custom:Boolean):List<Int> = when {
        n<=1 -> emptyList()
        custom -> when(n) { 2 -> listOf(2);3 -> listOf(3);4 -> listOf(2,2);5 -> listOf(5);6 -> listOf(3,3);7 -> listOf(5,2);8,9 -> listOf(5,3);else -> listOf(5,5) }
        else -> when(n) { 2 -> listOf(2);3 -> listOf(3);4 -> listOf(2,2);5 -> listOf(3,2);else -> listOf(3,3) }
    }
    /** The bubbles for [r]: the first "11/13(금) 챙길 일 n개" (n = head.todayChecks), the second "… 챙길 일 이어서" and " · 외 m개"
     * for what is not shown. A bubble of 5 uses [templateId] (when above 0), the others the default list. */
    internal fun list(r:Report,label:String,templateId:Long,webUrl:String?):List<Message.ListCard> {
        val custom=templateId>0
        val sizes=split(r.items.size,custom)
        if(sizes.isEmpty()) return emptyList()
        val total=maxOf(r.todayChecks,r.items.size);val shown=sizes.sum()
        var at=0
        return sizes.mapIndexed { i,n ->
            val items=r.items.subList(at,at+n);at+=n
            val header=if(i==0) firstHeader(label,total,r.failed,r.waiting,r.pending) else "$label 챙길 일 이어서"+(if(total>shown) LIST_DOT+"외 ${total-shown}개" else "")
            Message.ListCard(header,items,TASKS_LINK,webUrl,if(custom && n==5) templateId else 0)
        }
    }
    /** The list bubble's header holds this many characters (the longest so far: "11/30(일) 챙길 일 10개 · 어제 글자로 못 바꾼 통화 100건"). */
    const val HEADER_MAX=39
    /** "11/23(월) 챙길 일 10개", then one tail: v6.6 yesterday's calls the report leaves out when some still wait (those without
     * a text ever are among them), else the calls whose text could not be made (r21-1), else v4.4 r25-2
     * " · 기다리는 답 14건" when answers are awaited; a tail that would pass [HEADER_MAX] is left out. */
    internal fun firstHeader(label:String,total:Int,failed:Int,waiting:Int,pending:Int=0):String {
        val head="$label 챙길 일 ${total}개"
        val tail=leftOutTag(pending,failed).ifEmpty { failedTag(failed) }.ifEmpty { waitingTag(waiting) }
        return if(length(head+tail)<=HEADER_MAX) head+tail else head
    }
    internal fun leftOutTag(pending:Int,failed:Int)=if(pending>0) "${LIST_DOT}어제 $LEFT_OUT_WORDS ${pending+failed}건" else ""
    const val LEFT_OUT_WORDS="못 정리한 통화"
    internal fun waitingTag(n:Int)=if(n>0) "${LIST_DOT}기다리는 답 ${n}건" else ""
    /** The arguments of the user's own template (docs/OPERATIONS.md): H, T1 to T5, D1 to D5, I1 to I5, WEB (the web view's path
     * after the domain, "" without one). */
    internal fun customArgs(c:Message.ListCard):Map<String,String> {
        val out=linkedMapOf("H" to c.header)
        for(i in 0 until 5) { val it=c.items.getOrNull(i)
            out["T${i+1}"]=it?.title ?: "";out["D${i+1}"]=it?.desc ?: "";out["I${i+1}"]=it?.imageUrl ?: "" }
        out["WEB"]=c.webUrl?.let(::webPath) ?: ""
        return out
    }
    /** "https://a.github.io/ieum-app/report/#d=…" to "ieum-app/report/#d=…" (the console's link is "https://a.github.io/${WEB}"). */
    // ---- r18: the web view (docs/report/index.html). The report never goes to a server: the page is static and the report
    // (masked like every bubble) rides in the URL's fragment, which the browser does not send. ----
    /** v4.4 r25-2: the longest fragment (the `#d=` data, the template argument WEB's tail). Longer, blocks give up lines, the
     * less needed first ([WEB_CUTS]), and the page says the rest is in the app (before r25 the cap was 4,000 on the whole address).
     * r25 review: the default stays near what goes well today (about 1,700); the mailbox's app/config.json `kakao.webMax`
     * ([WEB_MAX_LOW]..[WEB_MAX_HIGH], kept in settings [WEB_MAX_KEY] as last read, [webMaxIn]) raises it once Kakao is seen to
     * take more. */
    const val WEB_FRAGMENT_MAX=2000
    const val WEB_MAX_LOW=1000;const val WEB_MAX_HIGH=6000
    const val WEB_MAX_KEY="kakaoWebMax"
    /** [v] as a cap: a whole number in range, else null (the default holds). */
    fun validWebMax(v:Any?):Int? = when(v) {
        is Int -> v;is Long -> v.toInt().takeIf { it.toLong()==v };is Double -> v.toInt().takeIf { it.toDouble()==v };else -> null
    }?.takeIf { it in WEB_MAX_LOW..WEB_MAX_HIGH }
    /** The cap in force with the settings [s]. */
    fun webMaxIn(s:JSONObject?):Int = validWebMax(s?.opt(WEB_MAX_KEY)) ?: WEB_FRAGMENT_MAX
    /** Which block gives up lines, in order, and how many it keeps at that step: first 달라진 것, 뒤늦게 정리된 통화, 어제 정리,
     * 진행 중인 일 after its first 3 and 답을 기다리는 중 after its 5 oldest (the most recent waits go first); then, if it still does
     * not fit, 확인 필요, the rest of 진행 중, 이번 주 일정 from its last day, 기다리는 중, 전화할 곳 and 챙길 일. */
    internal val WEB_CUTS=listOf("changed" to 0,"late" to 0,"yesterday" to 0,"inProgress" to 3,"waiting" to 5,
        "check" to 0,"inProgress" to 0,"week" to 0,"waiting" to 0,"calls" to 0,"today" to 0,WEB_CUT_WEATHER to 0)
    /** v4.5 r26-2: the last step, the forecast numbers of the days still there (small and worth keeping). */
    const val WEB_CUT_WEATHER="wx"
    /** A built web view: the address, its fragment's length and how many blocks gave up lines (heartbeat kakao.webLen, kakao.webCut). */
    data class Web(val url:String,val length:Int,val cut:Int)
    /** The masked report for the page: day, head counts, every block's fields (cleaned), the to-dos sorted by tag. */
    internal fun webData(o:JSONObject,phone:Boolean):JSONObject {
        val head=o.optJSONObject("head") ?: JSONObject()
        fun n(k:String)=head.optInt(k,0).coerceAtLeast(0)
        fun arr(name:String,max:Int,keys:List<String>):JSONArray = JSONArray().apply {
            objects(o.optJSONArray(name)).take(max).forEach { x ->
                val row=JSONObject();keys.forEach { k -> row.put(k,MorningBoard.text(x,k)) }
                if(row.optString("what").isNotEmpty() || row.optString("who").isNotEmpty()) put(row) } }
        val today=JSONArray()
        objects(o.optJSONArray("today")).take(TODAY_MAX).map { t -> t to tagOf(t) }.sortedBy { TAGS.indexOf(it.second) }.forEach { (t,tag) ->
            val what=MorningBoard.text(t,"what");if(what.isEmpty()) return@forEach
            today.put(JSONObject().put("what",what).put("who",MorningBoard.text(t,"who")).put("since",MorningBoard.text(t,"since"))
                .put("status",MorningBoard.text(t,"status")).put("tag",tag)) }
        val day=runCatching { LocalDate.parse(o.optString("day")) }.getOrElse { CallRecordStore.kstDay(clock()) }
        val board=MorningBoard.read(o,day)
        return JSONObject().put("v",1).put("day",day.toString()).put("label",dayLabel(day)).put("phone",phone)
            .put("head",JSONObject().put("calls",n("calls")).put("newChecks",n("newChecks")).put("todayChecks",n("todayChecks"))
                .put("issues",n("issues")).put("pendingCalls",n("pendingCalls")).put("failedCalls",n("failedCalls"))
                .apply { if(head.has("untranscribedCalls")) put("untranscribedCalls",n("untranscribedCalls")) })
            .put("today",today).put("inProgress",MorningBoard.webIssues(board)).put("check",arr("check",3,listOf("what","who")))
            .put("yesterday",arr("yesterday",8,listOf("who","what"))).put("late",arr("late",LATE_ITEMS,listOf("who","what")))
            .also { MorningBoard.putWeb(it,board,day) }
    }
    /** zlib deflate, then base64url without padding (the page undoes it with DecompressionStream("deflate")). */
    internal fun packWeb(json:String):String {
        val d=java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION)
        try {
            d.setInput(json.toByteArray(Charsets.UTF_8));d.finish()
            val out=ByteArrayOutputStream();val buf=ByteArray(4096)
            while(!d.finished()) { val k=d.deflate(buf);out.write(buf,0,k) }
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
        } finally { d.end() }
    }
    /** [packWeb] undone (tests, device-test). */
    internal fun unpackWeb(data:String):String {
        val bytes=java.util.Base64.getUrlDecoder().decode(data)
        val i=java.util.zip.Inflater()
        try {
            i.setInput(bytes);val out=ByteArrayOutputStream();val buf=ByteArray(4096)
            while(!i.finished()) { val k=i.inflate(buf);if(k==0 && (i.needsInput() || i.needsDictionary())) break;out.write(buf,0,k) }
            return out.toString("UTF-8")
        } finally { i.end() }
    }
    /** The web view's URL for [o] under [base] ("https://…/report/"), its fragment [WEB_FRAGMENT_MAX] at most; null without a base. */
    internal fun webUrl(base:String,o:JSONObject,phone:Boolean):String? = web(base,o,phone)?.url
    internal fun web(base:String,o:JSONObject,phone:Boolean,max:Int=WEB_FRAGMENT_MAX):Web? {
        if(base.isBlank()) return null
        val d=webData(o,phone)
        var f=packWeb(d.toString())
        val cut=mutableSetOf<String>()
        for((k,keep) in WEB_CUTS) {
            if(k==WEB_CUT_WEATHER) {
                if(f.length>max && MorningBoard.dropWeather(d)) { cut+=k;d.put("cut",true);f=packWeb(d.toString()) }
                continue
            }
            val a=d.optJSONArray(k) ?: continue
            while(f.length>max && a.length()>keep) { a.remove(a.length()-1);cut+=k;d.put("cut",true);f=packWeb(d.toString()) }
        }
        return if(f.length<=max) Web(base+"#d="+f,f.length,cut.size) else null
    }
    internal fun webPath(url:String):String { val rest=url.substringAfter("://","");val i=rest.indexOf('/');return if(i<0) "" else rest.substring(i+1) }
    /** v3.7 r17-2 (M3): "어제 통화 14건을 정리했어요. 9건은 아직 글자로 바꾸는 중이에요" (no second sentence when nothing waits).
     * v6.6: the calls that have their text but no analysis are told apart, ". 5건은 아직 정리하지 못했어요". */
    internal fun headLine(r:Report)=(if(r.calls>0) "어제 통화 ${r.calls}건을 정리했어요" else "어제 정리한 통화가 없어요")+pendingWords(r).joinToString("") { (n,words) -> ". ${n}건은 $words" }+failedSentence(r.failed)
    const val TRANSCRIBING_WORDS="아직 글자로 바꾸는 중이에요"
    const val UNANALYZED_WORDS="아직 정리하지 못했어요"
    /** How many of yesterday's calls still wait, by what they wait for; nothing for a 0. */
    internal fun pendingWords(r:Report):List<Pair<Int,String>> {
        val text=r.untranscribed.coerceIn(0,r.pending)
        return listOf(text to TRANSCRIBING_WORDS,r.pending-text to UNANALYZED_WORDS).filter { it.first>0 }
    }
    /** True when [m] says that calls of yesterday still wait (heartbeat `report.coverage.toldPending`), read from its words. */
    internal fun tellsPending(m:Message):Boolean {
        val words=when(m) { is Message.Text -> m.text;is Message.Feed -> m.body;is Message.ListCard -> m.header }
        return listOf(TRANSCRIBING_WORDS,UNANALYZED_WORDS,LEFT_OUT_WORDS).any { it in words }
    }
    /** v4.0 r21-1: ". 글자로 못 바꾼 통화가 1건 있어요" after the head line; nothing when there is none. */
    internal fun failedSentence(n:Int)=if(n>0) ". ${FAILED_WORDS}가 ${n}건 있어요" else ""
    /** v4.0 r21-1: the first list bubble's header goes on with " · 어제 글자로 못 바꾼 통화 1건" (review L9: "어제", so it is not
     * read with the header's date, which is today); nothing when there is none. */
    internal fun failedTag(n:Int)=if(n>0) "${LIST_DOT}어제 $FAILED_WORDS ${n}건" else ""
    const val FAILED_WORDS="글자로 못 바꾼 통화"
    /** The doubt's words, as the phone's 06:00 report and the screens say it. */
    const val UNSURE_WORDS="확인 필요"
    /** The counts under [headLine] (v3.6 and before they were on the same line). */
    internal fun countsLine(r:Report)="새 체크 ${r.newChecks}개, 오늘 챙길 일 ${r.todayChecks}개"
    /** v3.7 r17-2 (M4): the last block of the text and of the picture. */
    const val LATE_TITLE="뒤늦게 정리된 통화"
    const val LATE_ITEMS=5
    /** v7.1.2: from this many late calls on (the sum of `n`) they get a text of their own after the bubbles: the morning after a day the
     * analysis or the tidy missed, not one for every call that came a little late. */
    const val LATE_TEXT_MIN=5
    private fun numbered(items:List<String>)=items.mapIndexed { i,s -> "${i+1}. $s" }
    /** Execution parameters of the [이음에서 보기] button (r15-3 reads them in MainActivity). */
    internal fun callsLink(day:LocalDate)="screen=calls&dayMs="+day.minusDays(1).atStartOfDay(CallRecordStore.KST).toInstant().toEpochMilli()
    const val TASKS_LINK="screen=tasks"
    /** v7.1: the button under the guide of the client's draft ([ClientDraft]); the draft stands on home. */
    const val HOME_LINK="screen=home"

    /** [head] lines, then as many of [items] as fit in [limit]; the rest (and [more] left out before) is told as "외 n건".
     * Returns the text and how many items went in. A first item too long for the room left is cut, so a message always
     * carries at least one item. [counts] (v7.1.2): how many each item stands for in "외 n건" (1 without one). */
    internal fun fit(head:List<String>,items:List<String>,limit:Int=LIMIT,more:Int=0,counts:List<Int> =emptyList()):Pair<String,Int> {
        fun left(from:Int):Int = (from until items.size).sumOf { i -> counts.getOrElse(i) { 1 } }+more
        val lines=head.toMutableList();var used=0
        fun text(extra:List<String>,rest:Int)=(lines+extra+(if(rest>0) listOf("외 ${rest}건") else emptyList())).joinToString("\n")
        for((i,item) in items.withIndex()) {
            val rest=left(i+1)
            if(length(text(listOf(item),rest))<=limit) { lines+=item;used++;continue }
            if(used==0) { val room=limit-length(text(listOf(""),rest));if(room>=8) { lines+=cut(item,room);used++;continue } }
            break
        }
        return cut(text(emptyList(),left(used)),limit) to used
    }

    /** Builds the messages for [report] (the report/YYYY-MM-DD.json object, DESIGN_V5 1절); [phoneFallback] marks the 06:00 phone report. */
    fun compose(report:JSONObject,phoneFallback:Boolean=false,picture:Boolean=true,templateId:Long=0,webBase:String="",webMax:Int=WEB_FRAGMENT_MAX):Composed {
        val r=read(report,phoneFallback)
        val label=dayLabel(r.day)
        val web=if(r.items.size>=2) web(webBase,report,phoneFallback,webMax) else null
        val cards=list(r,label,templateId,web?.url)
        if(phoneFallback) {
            // 1절: no report from the night's tidy: from what the phone has, the to-dos and (v6.6) yesterday's calls in a text of its own.
            val head=listOfNotNull("[이음 아침 보고] $label (새벽 정리 없이 폰에서 만든 보고)","오늘 챙길 일 ${r.todayChecks}개",r.weather.ifEmpty { null })
            val items=numbered(r.today.take(TODAY_TEXT_ITEMS)).ifEmpty { listOf("새로 챙길 일 없음") }
            val more=(r.today.size-TODAY_TEXT_ITEMS).coerceAtLeast(0)
            val today=Message.Text(fit(head,items,more=more).first,TASKS_LINK)
            val (yesterday,lines)=yesterdayText(r) ?: return Composed(null,today,emptyList(),list=cards,web=web)
            return Composed(null,today,listOf(today,yesterday),list=cards,web=web,yesterday=yesterday,yesterdayLines=lines)
        }
        val feed=if(!picture) null else runCatching { render(report,appContext) }.onFailure { Log.w(TAG,"report not drawn: ${it.javaClass.simpleName}") }.getOrNull()
            ?.takeIf { it.size<=MAX_PNG }
            ?.let { Message.Feed(it,"[이음 아침 보고] $label",headLine(r)+"\n"+countsLine(r),callsLink(r.day)) }
        return Composed(feed,todayText(r,label),fallback(r,label),chat(r,label),cards,web,late=lateText(r))
    }
    /** v6.6: yesterday's calls as the phone knows them at 06:00: how many are done, how many still wait and for what, then the newest
     * ones that fit ("외 n건" for the rest). With how many lines went in; null on a day without calls. */
    private fun yesterdayText(r:Report):Pair<Message.Text,Int>? {
        if(r.calls<=0 && r.pending<=0 && r.failed<=0 && r.yesterday.isEmpty()) return null
        val head=listOf("[어제 정리] 새벽 정리 없이 폰에서 만든 보고")+
            listOfNotNull(r.calls.takeIf { it>0 }?.let { "어제 통화 ${it}건을 정리했어요" })+
            pendingWords(r).map { (n,words) -> "어제 통화 ${n}건은 $words" }+
            listOfNotNull(r.failed.takeIf { it>0 }?.let { "어제 ${FAILED_WORDS}가 ${it}건 있어요" })
        val (text,used)=fit(head,numbered(r.yesterday),more=(r.calls-r.yesterday.size).coerceAtLeast(0))
        return Message.Text(text,callsLink(r.day)) to used
    }
    /** v7.1.2: the calls summed up late, in one text after the bubbles (which carry the to-dos only); null when they are fewer than
     * [LATE_TEXT_MIN]. It opens home: the calls are from before yesterday, the day [callsLink] opens. */
    private fun lateText(r:Report):Message.Text? = if(r.late.isEmpty() || r.lateCounts.sum()<LATE_TEXT_MIN) null
        else Message.Text(fit(listOf("[$LATE_TITLE]"),numbered(r.late),counts=r.lateCounts).first,HOME_LINK)
    // ---- v3.7 (user 11/12): the whole report as texts, read inside KakaoTalk ----
    private class Block(val title:String,val items:List<String>)
    /** The head, then 오늘 챙길 일, 진행 중, 확인 필요, 어제 정리 and 뒤늦게 정리된 통화, packed into [MAX_TEXTS] texts at most
     * (user 11/13: three bubbles, no more): a text is [LIMIT] at most, a block starts with its "[제목]" after an empty line,
     * and a block that goes on in the next text starts there with "[제목 계속]". When it does not fit, first the lines are
     * shortened ([CHAT_LINE_STEPS]), then the longest block gives up its last line for "외 n건", one line at a time (of two
     * equally long blocks the later one first, so the to-dos stay longest). Only the last text has the [BUTTON] (to the
     * to-dos); the others have [NO_LINK]. */
    internal fun chat(r:Report,label:String):List<Message.Text> {
        val head=listOf("[이음 아침 보고] $label",headLine(r),countsLine(r))+listOfNotNull(r.weather.ifEmpty { null })
        val blocks=listOf(Block("오늘 챙길 일",numbered(r.today)),Block("진행 중",r.inProgress.map { "· $it" }),
            Block("확인 필요",r.check.map { "· $it" }),
            Block("어제 정리",numbered(r.yesterday).ifEmpty { if(r.calls>0) emptyList() else listOf("어제 업무 통화 없음") }),
            Block(LATE_TITLE,numbered(r.late))).filter { it.items.isNotEmpty() }
        var packed=emptyList<String>()
        for(cap in CHAT_LINE_STEPS) { packed=pack(head,blocks,cap);if(packed.size<=MAX_TEXTS) break }
        if(packed.size>MAX_TEXTS) {
            val keep=IntArray(blocks.size) { blocks[it].items.size }
            while(packed.size>MAX_TEXTS) {
                val most=keep.max();if(most<=1) break
                keep[keep.indexOfLast { it==most }]--
                packed=pack(head,blocks.mapIndexed { i,b -> if(keep[i]>=b.items.size) b
                    else Block(b.title,b.items.take(keep[i])+"외 ${b.items.size-keep[i]}건") },CHAT_LINE_STEPS.last())
            }
        }
        if(packed.size>MAX_TEXTS) {
            val last=packed[MAX_TEXTS-1].lines().toMutableList()
            while(last.size>1 && length((last+CHAT_MORE).joinToString("\n"))>LIMIT) last.removeAt(last.size-1)
            packed=packed.take(MAX_TEXTS-1)+(last+CHAT_MORE).joinToString("\n")
        }
        return packed.mapIndexed { i,t -> Message.Text(cut(t,LIMIT),if(i==packed.size-1) TASKS_LINK else NO_LINK) }
    }
    private fun pack(head:List<String>,blocks:List<Block>,lineMax:Int):List<String> {
        val out=mutableListOf<String>();var cur=head.joinToString("\n")
        for(b in blocks) {
            var first=true
            for(raw in b.items) {
                val item=cut(raw,lineMax)
                val add=if(first) "\n\n[${b.title}]\n$item" else "\n$item"
                if(length(cur)+length(add)<=LIMIT) cur+=add
                else { out+=cur;cur="[${b.title}${if(first) "" else " 계속"}]\n$item" }
                first=false
            }
        }
        out+=cur
        return out
    }
    /** The text after the picture: "오늘 챙길 일" (top [TODAY_TEXT_ITEMS], the rest told), then as its last block
     * [LATE_TITLE] (r17-2 M4) when it still fits in [LIMIT]; null when there is neither. */
    private fun todayText(r:Report,label:String):Message.Text? {
        val late=numbered(r.late)
        val first=if(r.today.isEmpty()) null else fit(listOf("[오늘 챙길 일] $label"),numbered(r.today.take(TODAY_TEXT_ITEMS)),
            more=(r.today.size-TODAY_TEXT_ITEMS).coerceAtLeast(0)).first
        if(late.isEmpty()) return first?.let { Message.Text(it,TASKS_LINK) }
        if(first==null) return Message.Text(fit(listOf("[$LATE_TITLE] $label"),late).first,callsLink(r.day))
        // The late block only when its title and a short first line still fit after the to-dos.
        if(length(first)+length(LATE_TITLE)+2+12>LIMIT) return Message.Text(first,TASKS_LINK)
        return Message.Text(fit(listOf(first,LATE_TITLE),late).first,TASKS_LINK)
    }
    /** The text-only fallback (1절 ① to ④): only the messages with something in them, in order, each [LIMIT] at most. */
    private fun fallback(r:Report,label:String):List<Message.Text> {
        val out=mutableListOf<Message.Text>()
        val calls=callsLink(r.day)
        val ys=numbered(r.yesterday)
        val head=listOf("[이음 아침 보고] $label",headLine(r),countsLine(r),"어제 정리")
        if(ys.isEmpty()) out+=Message.Text(fit(head,listOf("어제 업무 통화 없음")).first,calls)
        else {
            // ① takes what it can without "외 n건": the rest goes to ②, which then tells what is still left.
            var used=0
            for(i in 1..ys.size) if(length((head+ys.take(i)).joinToString("\n"))<=LIMIT) used=i else break
            if(used==0) used=1
            if(used>=ys.size) out+=Message.Text(fit(head,ys).first,calls)
            else {
                out+=Message.Text(fit(head,ys.take(used)).first,calls)
                out+=Message.Text(fit(listOf("[어제 정리 계속]"),ys.drop(used)).first,calls)
            }
        }
        if(r.today.isNotEmpty()) out+=Message.Text(fit(listOf("[오늘 챙길 일]"),numbered(r.today)).first,TASKS_LINK)
        val rest=r.inProgress.map { "진행 중: $it" }+r.check.map { "확인 필요: $it" }
        if(rest.isNotEmpty()) out+=Message.Text(fit(listOf("[진행 중과 확인 필요]"),rest).first,TASKS_LINK)
        if(r.late.isNotEmpty()) out+=Message.Text(fit(listOf("[$LATE_TITLE]"),numbered(r.late)).first,calls)
        return out
    }

    // ---- render (DESIGN_V5 2.1-3): the whole report as one tall picture ------------------------------------------------
    /** A picture drawn at 420 dpi (2.625 px per dp, a 1080 px wide phone), so 20sp is 52.5 px. */
    private const val DENSITY=2.625f
    internal const val TITLE_SP=28f
    internal const val SECTION_SP=22f
    /** The smallest text in the picture: 20sp, above the app's 18sp reading size (5절). */
    internal const val BODY_SP=20f
    private const val SIDE=56f
    private const val TOP=64f
    private const val LINE=1.3f
    internal enum class Kind { TITLE, HEAD, SECTION, ITEM, NOTE }
    internal data class Line(val text:String,val kind:Kind)
    /** What [render] drew: the picture, its height and the logical lines (before wrapping), for tests and device-test. */
    internal data class Rendered(val png:ByteArray,val height:Int,val lines:List<Line>)

    /** The report's lines with at most [caps] items per section (yesterday, today, in progress, check); a cut section ends
     * with "외 n건". */
    internal fun lines(r:Report,caps:IntArray=intArrayOf(8,8,3,3,LATE_ITEMS)):List<Line> {
        val out=mutableListOf(Line("${dayLabel(r.day)} 아침 보고",Kind.TITLE),Line(headLine(r),Kind.HEAD),Line(countsLine(r),Kind.HEAD))
        if(r.phone) out+=Line("새벽 정리 없이 폰에서 만든 보고",Kind.NOTE)
        fun section(title:String,items:List<String>,cap:Int,empty:String?) {
            if(items.isEmpty() && empty==null) return
            out+=Line(title,Kind.SECTION)
            if(items.isEmpty()) { out+=Line(empty!!,Kind.NOTE);return }
            items.take(cap).forEach { out+=Line(it,Kind.ITEM) }
            if(items.size>cap) out+=Line("외 ${items.size-cap}건",Kind.NOTE)
        }
        section("어제 정리",numbered(r.yesterday),caps[0],"어제 업무 통화 없음")
        section("오늘 챙길 일",numbered(r.today),caps[1],"새로 챙길 일 없음")
        section("진행 중",r.inProgress,caps[2],null)
        section("확인 필요",r.check,caps[3],null)
        section(LATE_TITLE,numbered(r.late),caps.getOrElse(4) { LATE_ITEMS },null)
        return out
    }
    private fun px(sp:Float)=sp*DENSITY
    private class Faces(val regular:Typeface,val bold:Typeface)
    private fun faces(c:Context?):Faces {
        fun font(id:Int,fallback:Typeface)=c?.let { runCatching { it.resources.getFont(id) }.getOrNull() } ?: fallback
        return Faces(font(kr.callbrief.R.font.pretendard_regular,Typeface.DEFAULT),font(kr.callbrief.R.font.pretendard_bold,Typeface.DEFAULT_BOLD))
    }
    private fun paint(kind:Kind,f:Faces)=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        when(kind) {
            Kind.TITLE -> { textSize=px(TITLE_SP);typeface=f.bold;color=INK }
            Kind.SECTION -> { textSize=px(SECTION_SP);typeface=f.bold;color=ACCENT }
            Kind.HEAD -> { textSize=px(BODY_SP);typeface=f.regular;color=SUBTLE }
            Kind.NOTE -> { textSize=px(BODY_SP);typeface=f.regular;color=SUBTLE }
            Kind.ITEM -> { textSize=px(BODY_SP);typeface=f.regular;color=INK }
        }
    }
    private val INK=Color.rgb(0x19,0x1F,0x28)
    private val SUBTLE=Color.rgb(0x6B,0x76,0x84)
    private val ACCENT=Color.rgb(0x32,0x68,0xF0)
    private val PAGE=Color.rgb(0xF2,0xF4,0xF6)
    /** Breaks [text] into lines no wider than [width], at a space when there is one in the line, else between letters. */
    internal fun wrap(text:String,p:Paint,width:Float):List<String> {
        val out=mutableListOf<String>();var rest=text
        while(rest.isNotEmpty()) {
            var n=p.breakText(rest,true,width,null).coerceAtLeast(1)
            if(n<rest.length) { val sp=rest.lastIndexOf(' ',n);if(sp>n/2) n=sp+1 }
            out+=rest.substring(0,n).trimEnd();rest=rest.substring(n).trimStart()
        }
        return out.ifEmpty { listOf("") }
    }
    private fun gapBefore(k:Kind)=when(k) { Kind.SECTION -> px(18f);Kind.HEAD -> px(4f);else -> 0f }
    private fun measure(ls:List<Line>,f:Faces,width:Float):Float =
        TOP*2+ls.sumOf { l -> val p=paint(l.kind,f);(gapBefore(l.kind)+wrap(l.text,p,width).size*p.textSize*LINE).toDouble() }.toFloat()

    /** The picture of [report] (1080 px wide, 2400 px at most, text 20sp and up); sections lose their last items ("외 n건")
     * until it fits. Deterministic for one report: the same lines every time (tests check lines and words, not pixels). */
    internal fun renderFull(report:JSONObject,context:Context?=appContext,phoneFallback:Boolean=false):Rendered {
        val r=read(report,phoneFallback);val f=faces(context)
        val width=WIDTH-SIDE*2
        val caps=intArrayOf(8,8,3,3,LATE_ITEMS)
        var ls=lines(r,caps)
        while(measure(ls,f,width)>MAX_HEIGHT) {
            val counts=intArrayOf(minOf(caps[0],r.yesterday.size),minOf(caps[1],r.today.size),minOf(caps[2],r.inProgress.size),minOf(caps[3],r.check.size),
                minOf(caps[4],r.late.size))
            val i=counts.indices.maxByOrNull { counts[it] }!!
            if(counts[i]<=1) break
            caps[i]=counts[i]-1;ls=lines(r,caps)
        }
        val height=measure(ls,f,width).toInt().coerceIn(1,MAX_HEIGHT)
        val bmp=Bitmap.createBitmap(WIDTH,height,Bitmap.Config.ARGB_8888)
        val c=Canvas(bmp)
        c.drawColor(PAGE)
        c.drawRoundRect(RectF(SIDE/2,TOP/2,WIDTH-SIDE/2,height-TOP/2),px(16f),px(16f),Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.WHITE })
        var y=TOP
        for(l in ls) {
            val p=paint(l.kind,f);y+=gapBefore(l.kind)
            for(part in wrap(l.text,p,width)) { y+=p.textSize*LINE;if(y-p.descent()>height) break;c.drawText(part,SIDE,y-p.textSize*(LINE-1f)/2-p.descent(),p) }
        }
        val png=ByteArrayOutputStream().use { bmp.compress(Bitmap.CompressFormat.PNG,100,it);it.toByteArray() }
        bmp.recycle()
        return Rendered(png,height,ls)
    }
    /** PNG of the whole report (1080 px wide, at most 2400 px high and 5 MB). */
    fun render(report:JSONObject,context:Context?=appContext):ByteArray=renderFull(report,context).png

    // ---- send (DESIGN_V5 2.1-3) ---------------------------------------------------------------------------------------
    /** Sends today's report once (REPORT_DAY guards a second send); returns null on success, else an error code. */
    suspend fun send(app:Context,report:JSONObject,source:String):String? = send(app,report,source,test=false)
    /** [test] (settings [지금 보내 보기], r15-4 M1): guarded by [TEST_SENT_DAY] alone, once a day, and it writes neither
     * REPORT_DAY nor the last send nor the counters, so a press at 4 a.m. keeps the 05:30 report and the app notice as they
     * are. A token error still takes the link down (the next 05:30 would fail the same way). */
    private suspend fun send(app:Context,report:JSONObject,source:String,test:Boolean,late:Boolean=false):String? = sending.withLock {
        if(!available()) return@withLock UNAVAILABLE
        if(appContext==null) appContext=app.applicationContext
        val s=settings(app) ?: return@withLock "SETTINGS"
        val day=runCatching { LocalDate.parse(report.optString("day")) }.getOrNull()?.toString() ?: CallRecordStore.kstDay(clock()).toString()
        val today=CallRecordStore.kstDay(clock()).toString()
        if(test) { if(s.optString(TEST_SENT_DAY)==today) return@withLock ALREADY_SENT }
        else if(s.optString(PipelineSettingsKeys.REPORT_DAY)==day && !(late && s.optString(PipelineSettingsKeys.REPORT_SOURCE)==SOURCE_PHONE)) return@withLock ALREADY_SENT
        if(!s.optBoolean(PipelineSettingsKeys.KAKAO_LINKED,false)) return@withLock NOT_LINKED
        // v3.7 r17-2 (M3): right before the send the phone counts again what of yesterday still waits (the tidy counted at
        // night), so the first line says it as it is at 05:30. The report's own count stays when the store cannot be read.
        val reportDay=runCatching { LocalDate.parse(day) }.getOrElse { CallRecordStore.kstDay(clock()) }
        val gen=report.optLong("generatedMs",0).takeIf { it>0 && source==SOURCE_ROUTINE }
        val cov=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { (coverageOf ?: ::storeCoverage)(app,reportDay.minusDays(1),gen) }.getOrNull() }
        val sent=if(cov==null) report else JSONObject(report.toString()).apply {
            put("head",(optJSONObject("head")?.let { JSONObject(it.toString()) } ?: JSONObject()).put("pendingCalls",cov.unfinished)
                .put("untranscribedCalls",cov.untranscribed).put("failedCalls",cov.failed)) }
        // v3.7 (user 11/12): texts read inside KakaoTalk; the picture only when the PICTURE setting asks for it.
        // r18 (user 11/13): the to-dos as list bubbles when there are two or more (also the phone's 06:00 report); the texts
        // when there are fewer, or when the list does not go. The user's own template only with the web view (its buttons are fixed).
        val picture=s.optBoolean(PICTURE,false)
        val base=runCatching { webBase() }.getOrDefault("").trim()
        val template=runCatching { listTemplateId() }.getOrDefault(0L).takeIf { it>0 && base.isNotEmpty() } ?: 0L
        val made=compose(sent,source==SOURCE_PHONE,picture,template,base,webMaxIn(s))
        val composed=if(picture || source==SOURCE_PHONE || made.chat.isEmpty()) made else made.copy(feed=null,todayText=null,fallback=made.chat)
        val sender=senderOf(app)
        val tags=read(sent,source==SOURCE_PHONE).items.groupingBy { it.tag }.eachCount()
        val useList=made.list.isNotEmpty() && (source==SOURCE_PHONE || !picture)
        // v7.1.1: why a second report comes. When this does not go, nothing of it does.
        if(late) {
            save(app) { it.put(ReportFetch.LATE_DAY,day) } // before it goes, so a send that dies half way is not made twice
            plain(sender,Message.Text(LATE_LINE,HOME_LINK))?.let { e ->
                save(app) { o -> o.remove(ReportFetch.LATE_DAY);o.put(PipelineSettingsKeys.KAKAO_LAST_ERROR,e)
                    if(e.startsWith(TOKEN_PREFIX)) o.put(PipelineSettingsKeys.KAKAO_LINKED,false) }
                return@withLock e }
        }
        val out=if(useList) {
            val cards=withThumbnails(app,s,sender,made.list)
            // v6.6: the phone's report goes on with yesterday's calls in a text after the bubbles; both as texts when the bubbles do not go.
            if(source==SOURCE_PHONE) deliverList(sender,cards,made.fallback.ifEmpty { listOfNotNull(made.todayText) },listOfNotNull(made.yesterday))
            // v7.1.2: the calls summed up late in a text after the bubbles; [chat] holds them already.
            else deliverList(sender,cards,made.chat,listOfNotNull(made.late),afterOptional=true)
        } else deliver(sender,composed)
        val now=clock()
        fun noteStyle(o:JSONObject) {
            if(out.sent>0) o.put(LAST_STYLE,out.style).put(LAST_CARDS,out.cards).put(LAST_WEB,out.web)
                // v4.4 r25-2: the web view that was built for the bubbles (whether Kakao took it is LAST_WEB).
                .put(LAST_WEB_LEN,if(useList) made.web?.length ?: 0 else 0).put(LAST_WEB_CUT,if(useList) made.web?.cut ?: 0 else 0)
                .put(LAST_TAGS,JSONObject().apply { TAGS.forEach { put(it,tags[it] ?: 0) } }.toString())
            // Review fix: a test send ([지금 보내 보기]) does not add to the running count.
            if(out.listFallback>0 && !test) o.put(LIST_FALLBACK,o.optLong(LIST_FALLBACK,0)+out.listFallback)
        }
        if(test) {
            save(app) { o ->
                noteStyle(o)
                if(out.sent>0) o.put(TEST_SENT_DAY,today).put(LAST_TEXTS,out.sent)
                if(out.plainRetried>0) o.put(PLAIN_RETRIED,o.optLong(PLAIN_RETRIED,0)+out.plainRetried)
                if(out.error?.startsWith(TOKEN_PREFIX)==true) o.put(PipelineSettingsKeys.KAKAO_LINKED,false).put(PipelineSettingsKeys.KAKAO_LAST_ERROR,out.error)
            }
            return@withLock out.error
        }
        // v7.1: the draft for the client's meeting, after a report of the tidy that went (in part at least).
        val client=if(source!=SOURCE_ROUTINE || out.sent==0 || out.error?.startsWith(TOKEN_PREFIX)==true || ClientDraft.mode(s)==ClientDraft.OFF) null
            else ClientDraft.read(report).takeIf { it.draft!=null || it.drop!=null }
        val begun=late && ClientDraft.begun(client?.draft,now)
        save(app) { o ->
            noteStyle(o)
            if(out.sent>0) o.put(PipelineSettingsKeys.REPORT_DAY,day).put(PipelineSettingsKeys.REPORT_SOURCE,source)
            // The heartbeat's report.coverage (DESIGN_V7 3.3): the phone's own count; of the phone's 06:00 report the lines that really
            // went out (v6.6), so a morning whose text did not go, or that told 3 of 27, does not read as a whole one.
            val told=out.went.any(::tellsPending)
            if(out.sent>0 && cov!=null) ReportCoverage.note(o,reportDay,cov,if(source!=SOURCE_PHONE) cov.analyzed else if(made.yesterday?.let { it in out.went }==true) made.yesterdayLines else 0,source,now,told)
            if(out.plainRetried>0) o.put(PLAIN_RETRIED,o.optLong(PLAIN_RETRIED,0)+out.plainRetried)
            if(out.sent>0) o.put(LAST_TEXTS,out.sent)
            if(out.error==null) {
                o.put(PipelineSettingsKeys.KAKAO_LAST_SENT_MS,now).put(PipelineSettingsKeys.KAKAO_SENT_COUNT,o.optLong(PipelineSettingsKeys.KAKAO_SENT_COUNT,0)+1)
                    .put(PipelineSettingsKeys.KAKAO_LAST_ERROR,"")
            } else {
                o.put(PipelineSettingsKeys.KAKAO_FAILED_COUNT,o.optLong(PipelineSettingsKeys.KAKAO_FAILED_COUNT,0)+1)
                    .put(PipelineSettingsKeys.KAKAO_LAST_ERROR,out.error)
                if(out.error.startsWith(TOKEN_PREFIX)) o.put(PipelineSettingsKeys.KAKAO_LINKED,false)
            }
            // v7.1: written with REPORT_DAY before the draft goes, so a send that dies half way is not made twice.
            if(client!=null) o.put(ClientDraft.LAST,ClientDraft.note(day,client,error=if(client.draft==null) null else if(begun) ClientDraft.LATE else ClientDraft.CUT_OFF))
        }
        if(client?.draft!=null && !begun) sendClient(app,sender,client,reportDay,day,ClientDraft.mode(s))
        out.error
    }
    private fun senderOf(app:Context):Sender=senderFactory?.invoke(app) ?: KakaoSdkSender(app.applicationContext)
    /** v7.1.1: the first text of a report that comes a second time ([sendLate]). */
    const val LATE_LINE="아침 6시에는 어제 통화를 다 정리하지 못했어요. 이제 정리가 끝나서 아침 보고를 다시 보내요."
    /** Less than half of yesterday's calls were analysed when the phone's own report of [day] went (not the lines it had room for:
     * those are five at most). */
    internal fun phoneFellShort(s:JSONObject?,day:LocalDate):Boolean {
        if(s?.optString(PipelineSettingsKeys.REPORT_DAY)!=day.toString() || s.optString(PipelineSettingsKeys.REPORT_SOURCE)!=SOURCE_PHONE) return false
        val c=ReportCoverage.snapshot(s)?.takeIf { it.optString(ReportCoverage.DAY)==day.toString() } ?: return false
        return c.optInt(ReportCoverage.ANALYZED)*2<c.optInt(ReportCoverage.CALLS)
    }
    /** v7.1.1: the tidy's report after the phone's own ([ReportFetch.late]): once, since the day's source is "routine" after it. */
    internal suspend fun sendLate(app:Context,report:JSONObject):String? = send(app,report,SOURCE_ROUTINE,test=false,late=true)
    /** v7.1.1: the client's draft of a report read late, when no report of the tidy went today to carry it. After 09:00, or once the
     * meeting has begun, it stands on home only (noted as [ClientDraft.LATE]). */
    internal suspend fun sendClientLate(app:Context,report:JSONObject,reportDay:LocalDate):Unit = sending.withLock {
        if(!available()) return@withLock
        if(appContext==null) appContext=app.applicationContext
        val s=settings(app) ?: return@withLock;val day=reportDay.toString();val mode=ClientDraft.mode(s)
        if(mode==ClientDraft.OFF || !s.optBoolean(PipelineSettingsKeys.KAKAO_LINKED,false) || ClientDraft.lastDay(s)==day) return@withLock
        val r=ClientDraft.read(report).takeIf { it.draft!=null || it.drop!=null } ?: return@withLock
        val now=clock()
        val home=CallRecordStore.kstDay(now)!=reportDay || ReportFetch.tooLate(reportDay,now) || ClientDraft.begun(r.draft,now)
        save(app) { it.put(ClientDraft.LAST,ClientDraft.note(day,r,error=if(r.draft==null) null else if(home) ClientDraft.LATE else ClientDraft.CUT_OFF)) }
        if(r.draft!=null && !home) sendClient(app,senderOf(app),r,reportDay,day,mode)
    }
    /** v7.1: the guide, then the draft alone in a text or two, to copy. Its failure is no failure of the morning report (only a dead
     * token takes the link down); a text that does not go ends it, and nothing of it goes a second time. */
    private suspend fun sendClient(app:Context,sender:Sender,r:ClientDraft.Read,reportDay:LocalDate,day:String,mode:String) {
        val d=r.draft ?: return
        val list=listOf(Message.Text(ClientDraft.guide(reportDay,d,mode),HOME_LINK))+
            if(mode==ClientDraft.ON) ClientDraft.texts(d).map { Message.Text(it,NO_LINK) } else emptyList()
        var went=0;var error:String?=null
        for(t in list) { pause(GAP_MS);error=plain(sender,t);if(error==null) went++ else break }
        if(error!=null) Log.w(TAG,"client draft not sent ($error): $went of ${list.size}")
        save(app) { o ->
            o.put(ClientDraft.LAST,ClientDraft.note(day,r,went,error))
            if(error?.startsWith(TOKEN_PREFIX)==true) o.put(PipelineSettingsKeys.KAKAO_LINKED,false).put(PipelineSettingsKeys.KAKAO_LAST_ERROR,error)
        }
    }
    /** One text as it is, and the same once more when it did not go: unlike [deliver], never with the app's button instead (it would
     * be copied or forwarded along). */
    private suspend fun plain(sender:Sender,t:Message.Text):String? {
        suspend fun once():String? =
            runCatching { sender.send(t,null) }.getOrElse { if(it is kotlinx.coroutines.CancellationException) throw it;(it as? Failure)?.code ?: "SEND_"+it.javaClass.simpleName }?.let(::code)
        val e=once() ?: return null
        if(e.startsWith(TOKEN_PREFIX)) return e
        pause(GAP_MS)
        return once()
    }
    /** How a delivery went: messages that went out, and the first error that stayed (null: all went). */
    internal data class Outcome(val sent:Int,val error:String?,
        /** Texts without a link ([NO_LINK]) that failed once and went (or were tried) again with the app's link. */
        val plainRetried:Int=0,
        /** r18: what went ("list", "text" or "picture"), list bubbles that went, 1 when the list did not go and the texts went
         * in its place, and whether a bubble went with [웹으로 보기]. */
        val style:String=STYLE_TEXT,val cards:Int=0,val listFallback:Int=0,val web:Boolean=false,
        /** v6.6: the messages that went, as they were composed. */
        val went:List<Message> =emptyList())
    const val STYLE_LIST="list";const val STYLE_TEXT="text";const val STYLE_PICTURE="picture"
    /** Settings keys for the heartbeat (`kakao.style`, `kakao.cards`, `kakao.listFallback`, `kakao.web`, `kakao.tags`) and the
     * thumbnails uploaded to Kakao ({tag:{url,atMs}}, a JSON text). */
    const val LAST_STYLE="kakaoLastStyle";const val LAST_CARDS="kakaoLastCards";const val LIST_FALLBACK="kakaoListFallback"
    const val LAST_WEB="kakaoLastWeb";const val LAST_TAGS="kakaoLastTags";const val TAG_IMAGES="kakaoTagImages"
    /** v4.4 r25-2: heartbeat `kakao.webLen` (the last report's fragment length) and `kakao.webCut` (blocks that gave up lines). */
    const val LAST_WEB_LEN="kakaoLastWebLen";const val LAST_WEB_CUT="kakaoLastWebCut"
    /** A thumbnail goes up again after this many days (Kakao keeps an image uploaded for a default template 100 days). */
    const val TAG_IMAGE_DAYS=10L
    private const val DAY_MS=86_400_000L

    /** The thumbnails the bubbles need: kept when uploaded less than [TAG_IMAGE_DAYS] ago, else uploaded now; a tag whose
     * upload fails goes without a picture (the report never waits on one). [kept] is updated in place. */
    internal suspend fun thumbnails(app:Context,sender:Sender,need:Set<String>,kept:JSONObject,now:Long):Map<String,String> {
        val out=linkedMapOf<String,String>()
        for(tag in TAGS.filter { it in need }) {
            val k=kept.optJSONObject(tag)
            val url=k?.optString("url").orEmpty();val at=k?.optLong("atMs",0) ?: 0
            if(url.startsWith("https://") && now>=at && now-at<TAG_IMAGE_DAYS*DAY_MS) { out[tag]=url;continue }
            val png=runCatching { tagPng(app,tag) }.getOrNull() ?: continue
            // Review fix: Kakao's upload may answer with an http:// address (same host over https): taken as https, so the
            // thumbnail is not left out and uploaded again every morning.
            val up=runCatching { sender.uploadImage(png) }.onFailure { if(it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
                ?.trim()?.let { if(it.startsWith("http://")) "https://"+it.removePrefix("http://") else it }
            if(!up.isNullOrBlank() && up.startsWith("https://")) { out[tag]=up;kept.put(tag,JSONObject().put("url",up).put("atMs",now)) }
            else Log.w(TAG,"thumbnail not uploaded: $tag")
        }
        return out
    }
    private suspend fun withThumbnails(app:Context,s:JSONObject,sender:Sender,cards:List<Message.ListCard>):List<Message.ListCard> {
        val kept=runCatching { JSONObject(s.optString(TAG_IMAGES)) }.getOrElse { JSONObject() }
        val before=kept.toString()
        val urls=thumbnails(app,sender,cards.flatMap { c -> c.items.map { it.tag } }.toSet(),kept,clock())
        if(kept.toString()!=before) save(app) { it.put(TAG_IMAGES,kept.toString()) }
        return cards.map { c -> c.copy(items=c.items.map { it.copy(imageUrl=urls[it.tag]) }) }
    }

    /** r18: the list bubbles. The first: when Kakao does not take it (not a token error), once more without [웹으로 보기] if it
     * had one, and when it still does not go, the texts ([chat]) in its place (nothing of the list went, so nothing goes twice).
     * After the first went: the second, and once more (without the web button if it had one); then it stays an error.
     * v6.6: [after] (the phone's text of yesterday's calls) goes after the bubbles, also when the second did not go; not after a
     * token error. When the texts go instead, [chat] already holds it.
     * v7.1.2: [afterOptional]: [after] not going is no failure of the report (only a dead token still is). */
    internal suspend fun deliverList(sender:Sender,cards:List<Message.ListCard>,chat:List<Message.Text>,after:List<Message.Text> =emptyList(),afterOptional:Boolean=false):Outcome {
        var web=false
        suspend fun once(m:Message.ListCard):String? =
            runCatching { sender.send(m,null) }.getOrElse { if(it is kotlinx.coroutines.CancellationException) throw it;(it as? Failure)?.code ?: "SEND_"+it.javaClass.simpleName }?.let(::code)
        suspend fun card(c:Message.ListCard,retry:Boolean):String? {
            val e=once(c) ?: run { if(c.webUrl!=null) web=true;return null }
            if(e.startsWith(TOKEN_PREFIX)) return e
            val again=when {
                c.webUrl!=null && c.templateId==0L -> c.copy(webUrl=null)
                retry -> c
                else -> return e
            }
            Log.w(TAG,"list not sent ($e): once more")
            pause(GAP_MS)
            return once(again) ?: run { if(again.webUrl!=null) web=true;null }
        }
        if(cards.isEmpty()) return deliver(sender,Composed(null,null,chat))
        val first=card(cards[0],retry=false)
        if(first!=null) {
            if(first.startsWith(TOKEN_PREFIX)) return Outcome(0,first,style=STYLE_LIST)
            Log.w(TAG,"list not sent ($first): the texts")
            if(chat.isEmpty()) return Outcome(0,first,style=STYLE_LIST)
            pause(GAP_MS)
            return deliver(sender,Composed(null,null,chat)).copy(style=STYLE_TEXT,listFallback=1)
        }
        val went=mutableListOf<Message>(cards[0])
        var error:String?=null
        for(c in cards.drop(1)) {
            pause(GAP_MS)
            val e=card(c,retry=true)
            if(e==null) went+=c else { error=e;break }
        }
        val bubbles=went.size;var plain=0
        if(after.isNotEmpty() && error?.startsWith(TOKEN_PREFIX)!=true) {
            pause(GAP_MS)
            val t=deliver(sender,Composed(null,null,after))
            went+=t.went;plain=t.plainRetried
            // A dead token is the error to keep: it takes the link down.
            if(afterOptional && t.error!=null && !t.error.startsWith(TOKEN_PREFIX)) Log.w(TAG,"text after the list not sent (${t.error})")
            else if(error==null || t.error?.startsWith(TOKEN_PREFIX)==true) error=t.error ?: error
        }
        return Outcome(went.size,error,plain,STYLE_LIST,bubbles,web=web,went=went)
    }
    /** Settings keys (heartbeat `kakao.plainRetried`, `kakao.texts`): how often a text without a link had to be tried again
     * with the app's link (Kakao may not take a text that leads nowhere), and how many messages the last report was. */
    const val PLAIN_RETRIED="kakaoPlainRetried";const val LAST_TEXTS="kakaoLastTexts"
    /** The feed, then after a pause the text; when the picture or the feed fails, the text fallback, each text tried twice.
     * A token error stops at once (nothing else would go either). */
    internal suspend fun deliver(sender:Sender,c:Composed):Outcome {
        val went=mutableListOf<Message>();var plain=0
        suspend fun once(m:Message,url:String?):String? =
            runCatching { sender.send(m,url) }.getOrElse { (it as? Failure)?.code ?: "SEND_"+it.javaClass.simpleName }?.let(::code)
        /** One text, and once more after a pause when it failed (not for a token error). */
        suspend fun twice(m:Message):String? {
            val e=once(m,null) ?: run { went+=m;return null }
            if(e.startsWith(TOKEN_PREFIX)) return e
            pause(GAP_MS)
            // v3.7: a text without a link that did not go is tried again as before, with the app's link and button.
            val again=if(m is Message.Text && m.link==NO_LINK) { plain++;m.copy(link=TASKS_LINK) } else m
            return once(again,null) ?: run { went+=m;null }
        }
        suspend fun texts(list:List<Message.Text>):String? {
            var first:String?=null
            for((i,t) in list.withIndex()) {
                if(i>0) pause(GAP_MS)
                val e=twice(t) ?: continue
                if(first==null) first=e
                if(e.startsWith(TOKEN_PREFIX)) break
            }
            return first
        }
        val feed=c.feed
        if(feed!=null) {
            val upload:Pair<String?,String?> = runCatching { sender.uploadImage(feed.png) }.fold(
                { url -> if(url.isNullOrBlank()) null to "UPLOAD_FAILED" else url to null },
                { e -> null to ((e as? Failure)?.code?.let(::code) ?: "UPLOAD_"+e.javaClass.simpleName) })
            val error=upload.second ?: once(feed,upload.first)
            if(error==null) {
                went+=feed
                val t=c.todayText ?: return Outcome(went.size,null,plain,STYLE_PICTURE,went=went)
                pause(GAP_MS)
                val e=twice(t)
                return Outcome(went.size,e,plain,STYLE_PICTURE,went=went)
            }
            if(error.startsWith(TOKEN_PREFIX)) return Outcome(0,error,plain)
            Log.w(TAG,"feed not sent ($error): text fallback")
            val list=c.fallback.ifEmpty { listOfNotNull(c.todayText) }
            if(list.isEmpty()) return Outcome(0,error,plain)
            val e=texts(list)
            return Outcome(went.size,e,plain,went=went)
        }
        // No picture (the phone's own report, or a drawing that failed): the texts.
        val list=c.fallback.ifEmpty { listOfNotNull(c.todayText) }
        if(list.isEmpty()) return Outcome(0,NO_REPORT,plain)
        val e=texts(list)
        return Outcome(went.size,e,plain,went=went)
    }

    /** Settings [지금 보내 보기]: today's report if fetched, else the phone fallback, as a test send (once a day by
     * [TEST_SENT_DAY]; the 05:30 report, its counters and the morning notice are left as they are). */
    suspend fun sendNow(app:Context):String? {
        if(!available()) return UNAVAILABLE
        val today=CallRecordStore.kstDay(clock())
        val report=ReportFetch.today(app,today)
        return if(report!=null) send(app,report,SOURCE_ROUTINE,test=true) else send(app,ReportFetch.phoneReport(app,today),SOURCE_PHONE,test=true)
    }
    /** r15-4 (M1): settings key (inside this file, as [ReportFetch.REPORT_BODY]): the KST day of the last test send. */
    const val TEST_SENT_DAY="kakaoTestSentDay"
    /** True when today's (KST) report already went out over KakaoTalk; the 06:00 app notice stays quiet then. */
    fun sentToday(app:Context,nowMs:Long=System.currentTimeMillis()):Boolean {
        val at=settings(app)?.optLong(PipelineSettingsKeys.KAKAO_LAST_SENT_MS,0) ?: 0
        return at>0 && CallRecordStore.kstDay(at)==CallRecordStore.kstDay(nowMs)
    }

    /** A code as kept and sent up in the heartbeat: ASCII letters, digits, '_', '-', ':' only, 80 at most. */
    internal fun code(raw:String):String = raw.filter { it.code<128 && (it.isLetterOrDigit() || it=='_' || it=='-' || it==':') }.take(80).ifEmpty { "UNKNOWN" }
    private fun settings(app:Context):JSONObject? = runCatching { SecureSettings(CallPipelineStartup.storage(app)).snapshot() }.getOrNull()
    private fun save(app:Context,block:(JSONObject)->Unit) { runCatching { SecureSettings(CallPipelineStartup.storage(app)).update(block) }
        .onFailure { Log.w(TAG,"settings not saved: ${it.javaClass.simpleName}") } }
    /** Epoch ms to a KST day (for callers outside the store). */
    internal fun kstDay(ms:Long):LocalDate=Instant.ofEpochMilli(ms).atZone(CallRecordStore.KST).toLocalDate()
}
