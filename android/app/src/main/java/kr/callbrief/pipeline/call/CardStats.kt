package kr.callbrief.pipeline.call

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kr.callbrief.SecureSettings
import kr.callbrief.pipeline.ContactCards
import kr.callbrief.pipeline.PipelineSettingsKeys
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** How often the call card showed and why it did not (design v3.0 7.3, r11-3; v3.4 DESIGN_V4 4.1-5, r14-1): settings
 * [PipelineSettingsKeys.CARD_STATS], the heartbeat's `callCard`. One outcome per call, whoever tells it first: the card
 * ([CallCardOverlay.outcome] into [record]: shown, locked, no permission, no notifications) or the service, which drops calls
 * before they reach the card ([CallCardService.follow] into [follow]: no card for the number, no number, ignored, off).
 *
 * Counts ([KINDS]): `calls` (every call this version saw, so the heartbeat says 0 rather than null once one was seen),
 * `shown`, `shownOutgoing`, `eligibleOutgoing` (calls going out that are not personal, excluded or switched off), `noCard`,
 * `thin` (shown with a thin card), `noNumber` with `noNumberIn`/`noNumberOut`, `noRole` (going out without the optional role,
 * for reference), `ignored` (personal or excluded), `off` (the switch for the direction is off), `locked` (the screen was
 * locked: the notice, not only the window), `cold` (the broadcast started the process), `fgsRefused`, `noPermission` (only
 * when the overlay may not be drawn), `noNotify` (the notice could not be posted), `expanded`, `closedUnder2s`.
 * Times: `ringToCardMs` and `ringToCardMsCold` {p50,max,n} over the last [SAMPLES] calls, from the receiver's
 * [SystemClock.elapsedRealtime] (RINGING in, OFFHOOK out) to the card's outcome (window added or notice posted); `cardOpenMs`
 * the last open of the card file.
 *
 * A call without a number is counted only when it ends: Android sends each call state twice, once without the number, so the
 * first broadcast alone says nothing. Stored as {counts,"day":yyyymmdd (KST),"today":{counts},"ring":[ms],"ringCold":[ms],
 * "cardOpenMs":n}. Counts and milliseconds only, never a number or a name. Written off the caller's thread. */
internal object CardStats {
    const val CALLS="calls";const val SHOWN=CallCardOverlay.SHOWN;const val SHOWN_OUTGOING="shownOutgoing"
    const val ELIGIBLE_OUTGOING="eligibleOutgoing";const val NO_CARD=CallCardOverlay.NO_CARD;const val THIN="thin"
    const val NO_NUMBER=CallCardOverlay.NO_NUMBER;const val NO_NUMBER_IN="noNumberIn";const val NO_NUMBER_OUT="noNumberOut"
    const val NO_ROLE="noRole";const val IGNORED="ignored";const val OFF="off";const val LOCKED="locked";const val COLD="cold"
    const val FGS_REFUSED="fgsRefused";const val NO_PERMISSION=CallCardOverlay.NO_PERMISSION;const val NO_NOTIFY="noNotify"
    const val EXPANDED="expanded";const val CLOSED_UNDER_2S="closedUnder2s"
    /** v3.6.1 (DESIGN_V7 K1, K2): the card's window was seen on the screen ([DRAWN], locked too), the call got the notice instead
     * ([FALLBACK]: the window could not be added, was hidden, or the call ended before it was seen while the notice was up), and
     * of those the window added without an error but never seen within [CallCardOverlay.HIDDEN_AFTER_MS] ([HIDDEN]). */
    const val DRAWN="drawn";const val FALLBACK="fallback";const val HIDDEN="hidden"
    /** v3.6.1: a window that went (the call ended, the card was closed) before it was seen, without the notice: neither. */
    const val GONE="gone"
    /** v3.6.1 fix (review, critical): the window was seen although the overlay check said no when it was put up
     * (`drawnDespiteFalse`). Android may hide such a window on the server side only (AppOps MODE_IGNORED) while the view still
     * draws as VISIBLE, so it is not counted as [DRAWN]: the notice stays until the call ends, and the watchdog and the light
     * count it on the not-drawn side. */
    const val UNCONFIRMED="unconfirmed"
    /** v4.0 r21-2: a call whose card was drawn on a later try after its window could not be added or was hidden
     * ([CallCardOverlay.RETRY_DELAYS_MS]); counted beside [DRAWN]. */
    const val RETRIED="retried"
    /** v4.0 r21-2: today's failure moments by cause code ([CallCardOverlay.failCode]): `today.causes{code: n}`. */
    const val CAUSES="causes"
    /** At most this many different cause codes a day (the newest code past it is not kept). */
    const val MAX_CAUSES=20
    /** Every count the heartbeat carries (zeros when missing). */
    val KINDS=listOf(CALLS,SHOWN,SHOWN_OUTGOING,ELIGIBLE_OUTGOING,NO_CARD,THIN,NO_NUMBER,NO_NUMBER_IN,NO_NUMBER_OUT,NO_ROLE,
        IGNORED,OFF,LOCKED,COLD,FGS_REFUSED,NO_PERMISSION,NO_NOTIFY,EXPANDED,CLOSED_UNDER_2S,DRAWN,FALLBACK,HIDDEN,UNCONFIRMED,RETRIED,
        FLIP_CALLS,DENIED_AT_START,DENIED_AT_END,FALLBACK_SHOWN,FALLBACK_MUTED,NOTICE_TAPS,FALLBACK_SEEN,REPEAT_TODAY,REPEAT_PENDING,REPEAT_SHOWN,REPEAT_FACT,NOTICE_AGAIN,NOTICE_AGAIN_LATE,
        PROMOTE_ASKED,PROMOTED)
    /** v4.8 r29-2: calls coming in whose notice (the card not drawn) alerted once more after the answer
     * ([CallCardOverlay.NOTICE_AGAIN_MS], [noticeAgain]); today's time from the answer (OFFHOOK) to it, the median in ms (the
     * heartbeat's `today.noticeAgainMs`; kept as `today.noticeAgainSamples`, never sent). */
    /** v4.8 r29-4: of [NOTICE_AGAIN], the calls whose alert waited for the display to come on (the phone taken from the ear). */
    const val NOTICE_AGAIN_LATE="noticeAgainLate"
    const val NOTICE_AGAIN="noticeAgain";const val NOTICE_AGAIN_MS="noticeAgainMs";const val NOTICE_AGAIN_SAMPLES="noticeAgainSamples"
    /** v4.9 r30-2 (once per call each): calls whose card notice asked to be a Live Update (Android 16,
     * [CallCardOverlay.EXTRA_REQUEST_PROMOTED_ONGOING]); of those, calls whose notice was found with
     * [android.app.Notification.FLAG_PROMOTED_ONGOING] a second after it was posted (the system made it one: the chip). The
     * heartbeat's `callCard.promote` {api36, canPost, asked, promoted} ([heartbeat]) carries today's. */
    const val PROMOTE_ASKED="promoteAsked";const val PROMOTED="promoted";const val PROMOTE="promote"
    /** v4.7 r28-2 (once per call, never for an ignored one): calls with a number already called today ([REPEAT_TODAY]); of those,
     * calls whose card was due with today's "정리 중이에요" line ([REPEAT_PENDING], [RepeatCalls]); r28-3: calls whose card was due
     * with the line of the facts only ("오늘 09:12 통화(3분)", [REPEAT_FACT]); calls where either line went up in the card's window
     * or its notice ([REPEAT_SHOWN]). */
    const val REPEAT_TODAY="repeatToday";const val REPEAT_PENDING="repeatPending";const val REPEAT_SHOWN="repeatShown";const val REPEAT_FACT="repeatFact"
    /** r24 review 5: calls whose card was not drawn (a fallback or unconfirmed verdict) and whose notice was found up: the
     * calls where the notice was the card. A notice beside a drawn card (the locked screen) is not counted. */
    const val FALLBACK_SEEN="fallbackSeen"
    /** v4.3 r24-1: the app opened from the card's notice ([noticeTap]); today's time from a call's start to its first card
     * notice, the median in ms ([noticeShown], the heartbeat's `today.noticeMs`; kept as `today.noticeSamples`). */
    const val NOTICE_TAPS="noticeTaps";const val NOTICE_MS="noticeMs";const val NOTICE_SAMPLES="noticeSamples"
    /** v4.1 r22-2: calls whose overlay check said yes when the call began, no at a failure of the window during it, and yes
     * again when it ended (the permission itself is not off: something refuses it only during the call); calls where it said
     * no at the start or at the end. */
    const val FLIP_CALLS="flipCalls";const val DENIED_AT_START="deniedAtStart";const val DENIED_AT_END="deniedAtEnd"
    /** v4.1 r22-2: the fallback notice was posted and found among the active notices a second later; it was posted while
     * notices were off or the card's channel was below high importance (no heads-up). Once per call each. */
    const val FALLBACK_SHOWN="fallbackShown";const val FALLBACK_MUTED="fallbackMuted"
    /** v4.1 r22-2: `today` extras: the day's first failure moment (KST HHmm as a number, 1709 = 17:09), the last drawn window
     * before it (epoch ms, maybe an earlier day), and (at the heartbeat) the app's last install or update (epoch ms). */
    const val FIRST_FAIL_HM="firstFailHm";const val OK_BEFORE_MS="okBeforeMs";const val INSTALLED_MS="installedMs";const val LAST_OK_MS="lastOkMs"
    /** v3.6.1 (K3): the newest calls kept in `recent` (the heartbeat's `callCard.recent[]`), and the only keys an entry has. */
    const val RECENT=20
    val RECENT_KEYS=setOf("day","at","result","cause","canDraw","canDrawAfter","mode","pid","ageS","cold","locked","car","btAudio",
        "commDevice","drawMs","error","out",
        // v4.0 r21-2: the tries after a failure, every failure's code, the screen and the call's state at the first failure, and
        // on a cold process how the last one ended (ApplicationExitInfo REASON_*) and how long before ([CallCardOverlay.agoBucket]).
        "retries","fails","screenOn","callState","exit","exitAgo",
        // v4.1 r22-2: the raw app-op mode, the time since the last install and the installer's kind ([Probe]).
        "rawMode","upd","inst")
    /** What the card may tell [record]. */
    private val OUTCOMES=setOf(SHOWN,LOCKED,NO_PERMISSION,NO_NOTIFY,NO_CARD,NO_NUMBER)
    /** Outcomes where something reached the person (a window or a notice): they carry a ring-to-card time. */
    private val REACHED=setOf(SHOWN,LOCKED,NO_PERMISSION)
    /** Ring-to-card times kept (the newest). */
    const val SAMPLES=50
    /** A broadcast this soon after the process started (and the first one in it) started the process: a cold card. */
    const val COLD_MS=5_000L
    /** A card closed by hand sooner than this after it showed is counted as [CLOSED_UNDER_2S]. */
    const val QUICK_CLOSE_MS=2_000L
    private const val TAG="CardStats"
    private val KST:ZoneId=ZoneId.of("Asia/Seoul")
    @Volatile internal var clock:()->Long={ System.currentTimeMillis() }
    /** [SystemClock.elapsedRealtime]; replaceable in host tests. */
    @Volatile internal var elapsed:()->Long={ SystemClock.elapsedRealtime() }
    /** When this process started ([android.os.Process.getStartElapsedRealtime]); replaceable in host tests. */
    @Volatile internal var processStart:()->Long={ android.os.Process.getStartElapsedRealtime() }
    /** Whether a notice may be posted ([NO_NOTIFY]). v3.6.1 (K2): the overlay permission and the lock are no longer read again
     * here: the card tells what it found when it put the window up. Replaceable in host tests. */
    @Volatile internal var notifyAllowed:(Context)->Boolean={ c -> c.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled()!=false }
    /** The number's card is a thin one (call log only). Memory first ([ContactCards.get]). Replaceable in host tests. */
    @Volatile internal var isThin:(Context,String)->Boolean={ c,k -> ContactCards.get(c,k)?.thin!=null }
    /** The optional outgoing-call role is held ([CallCardService.roleHeld]). */
    @Volatile internal var roleHeld:(Context)->Boolean={ c -> CallCardService.roleHeld(c) }
    /** v3.6.1 (K3): the phone's state for a `recent` entry of a call the card never reached. Replaceable in host tests. */
    @Volatile internal var probe:(Context)->Probe?={ c -> runCatching { CardProbe.read(c) }.getOrNull() }
    /** v4.1 r22-2: the overlay check now ([android.provider.Settings.canDrawOverlays]), at a call's start and end. Replaceable in host tests. */
    @Volatile internal var canDrawNow:(Context)->Boolean={ c -> android.provider.Settings.canDrawOverlays(c) }

    private val lock=Any()
    /** A state other than IDLE was seen since the last IDLE. */
    private var inCall=false
    /** This call's outcome, once told. */
    private var told:String?=null
    /** A state of this call came without its number (it may still come with the next broadcast). */
    private var noNumberSeen=false
    /** This call turned out personal or excluded: nothing but [IGNORED] is counted for it. */
    private var ignoredSeen=false
    /** The card switch for this call's direction is off. */
    private var offSeen=false
    private var direction:CallSession.Direction?=null
    private var key:String?=null
    /** The receiver's time of this call's first state, and whether that broadcast started the process. */
    private var startAt:Long?=null
    private var cold=false
    private var fgsTold=false;private var expandTold=false;private var closeTold=false
    /** v4.1 r22-2: the overlay check when this call began (null: not read), a failure with the check saying no during it, and
     * the fallback notice's check told for it. */
    private var allowedAtStart:Boolean?=null;private var deniedDuring=false;private var noticeTold=false
    /** v4.7 r28-2: [repeat] and [repeatShown] were told for this call. */
    private var repeatTold=false;private var repeatShownTold=false
    /** v4.8 r29-2: [noticeAgain] was told for this call. */
    private var againTold=false
    /** The broadcast now being handled ([signal]); its time starts a new call. */
    private var signalAt:Long?=null;private var signalCold=false
    /** No broadcast reached this process yet ([coldNow]). */
    @Volatile private var firstSignal=true

    private val writer=Executors.newSingleThreadExecutor { r -> Thread(r,"ieum-card-stats").apply { isDaemon=true } }
    /** Host tests: waits until the counts are written. */
    internal fun awaitIdle() { writer.submit {}.get(10,TimeUnit.SECONDS) }

    /** [CallStateReceiver]: whether the broadcast at [at] (elapsed realtime) started this process (the first one, within [COLD_MS]). */
    fun coldNow(at:Long):Boolean = synchronized(lock) {
        val first=firstSignal;firstSignal=false
        first && at-processStart()<COLD_MS
    }
    /** [CallStateReceiver], before the state is handled: the broadcast's time and whether it was cold. */
    fun signal(at:Long,coldStart:Boolean) = synchronized(lock) { signalAt=at;signalCold=coldStart }

    /** This call's broadcast started the process (the card puts it in its `recent` entry). */
    fun callCold():Boolean = synchronized(lock) { cold }

    /** The card's own outcome for this call when it put the window up (once per call; a second one for the same call is dropped).
     * [what]: [SHOWN] (the window was added, the screen unlocked), [LOCKED] (added while locked, the notice beside it),
     * [NO_PERMISSION] (the overlay check said no when the window was put up, or the window could not be added: the notice),
     * [NO_NOTIFY], [NO_CARD] or [NO_NUMBER]. v3.6.1 (K2): taken as the card tells it, nothing is read again (before, a permission
     * read here a moment later turned a refused window into [LOCKED]); a notice that cannot be posted also counts [NO_NOTIFY].
     * Whether the window was then seen is told later, by [verdict]. */
    fun record(context:Context,what:String) {
        if(what !in OUTCOMES) return
        val app=context.applicationContext ?: context
        val notify=runCatching { notifyAllowed(app) }.getOrDefault(true)
        val (kind,noNotify)=classify(what,notify)
        val inc=LinkedHashMap<String,Int>();var sample:Pair<Long,Boolean>?=null
        val at=elapsed()
        val k:String?
        synchronized(lock) {
            if(told!=null || ignoredSeen) return
            told=kind;k=key
            inc[kind]=1
            if(noNotify && kind!=NO_NOTIFY) inc[NO_NOTIFY]=1
            if(kind in REACHED) {
                startAt?.let { s -> sample=(at-s).coerceAtLeast(0) to cold }
                if(direction==CallSession.Direction.OUT && kind!=NO_PERMISSION) inc[SHOWN_OUTGOING]=1
            }
        }
        if(kind in REACHED && k!=null && runCatching { isThin(app,k) }.getOrDefault(false)) inc[THIN]=1
        write(app,inc,sample)
    }
    /** [what] the card told: (the outcome, whether its notice could not be posted as well). Only a notice can fail to post. */
    internal fun classify(what:String,notify:Boolean):Pair<String,Boolean> = when(what) {
        NO_PERMISSION,LOCKED -> what to !notify
        else -> what to false
    }

    /** v3.6.1 (K1 to K3): what became of the card's window in one call, told once by [CallCardOverlay] when it knows. [result]
     * [DRAWN], [UNCONFIRMED] (seen although the overlay check said no: cause `drawnDespiteFalse`), [FALLBACK] or [GONE]; [cause]
     * `ok`, `okRetry` (seen on the one second try after a hidden window), `drawnDespiteFalse`, [HIDDEN],
     * `addView:<exception class>` or `short` (the window went before it was seen); [canDraw] when the window was put up,
     * [canDrawAfter] when this was told; [probe] the phone then; [drawMs] from adding the window to its first drawing. */
    data class Attempt(val result:String,val cause:String,val canDraw:Boolean,val canDrawAfter:Boolean?=null,val probe:Probe?=null,
        val locked:Boolean=false,val cold:Boolean=false,val drawMs:Long?=null,val error:String?=null,val out:Boolean=false,
        /** v4.0 r21-2: tries after a failure, the failures' codes ("-" between), the screen and call state at the first failure,
         * the last process's exit reason and how long before (a cold process only). */
        val retries:Int=0,val fails:String?=null,val screenOn:Boolean?=null,val callState:String?=null,val exit:Int?=null,val exitAgo:String?=null)
    /** The phone around the window ([CardProbe.read]): the raw app-op mode of drawing over apps ([android.app.AppOpsManager]
     * MODE_*: 0 allowed, 1 ignored, 2 errored, 3 default, 4 foreground; -1 not read), this process (pid, age in seconds), car mode,
     * a Bluetooth audio device connected, and the call audio's device type ([android.media.AudioDeviceInfo] TYPE_*; null: none). */
    data class Probe(val mode:Int,val pid:Int,val ageS:Long,val car:Boolean,val btAudio:Boolean,val commDevice:Int?,
        /** v4.1 r22-2: the raw app-op mode ([CardProbe.overlayRawMode], the user's own setting; [mode] is the one with the
         * system's restrictions applied: when they differ the system refuses, not the user), the time since the last install
         * ([CardProbe.updateBucket]) and the installer's kind ([CardProbe.installerKind]). */
        val raw:Int=-1,val update:String?=null,val installer:String?=null)

    /** v3.6.1: counts [DRAWN], [UNCONFIRMED] or [FALLBACK] (and [HIDDEN]) for [a] and keeps it in `recent`. Not tied to the call's state: the
     * card tells it once per call, also when the window is judged after the call ended. */
    fun verdict(context:Context,a:Attempt) {
        val inc=LinkedHashMap<String,Int>()
        when(a.result) {
            DRAWN -> { inc[DRAWN]=1;if(a.retries>0) inc[RETRIED]=1;write(context,inc,null,entry(a,clock()),okAt=clock());return }
            UNCONFIRMED -> inc[UNCONFIRMED]=1
            FALLBACK -> { inc[FALLBACK]=1;if(a.cause==HIDDEN) inc[HIDDEN]=1 }
        }
        write(context,inc,null,entry(a,clock()))
    }
    /** One `recent` entry: numbers, yes/no and short codes, never a number or a name. */
    internal fun entry(a:Attempt,now:Long):JSONObject {
        val t=Instant.ofEpochMilli(now).atZone(KST)
        val o=JSONObject().put("day",day(now)).put("at","%02d:%02d".format(t.hour,t.minute)).put("result",a.result).put("cause",a.cause)
            .put("canDraw",a.canDraw).put("locked",a.locked).put("cold",a.cold).put("out",a.out)
        a.canDrawAfter?.let { o.put("canDrawAfter",it) }
        a.drawMs?.let { o.put("drawMs",it) }
        a.error?.let { o.put("error",it) }
        if(a.retries>0) o.put("retries",a.retries)
        a.fails?.let { o.put("fails",it) };a.screenOn?.let { o.put("screenOn",it) };a.callState?.let { o.put("callState",it) }
        a.exit?.let { o.put("exit",it) };a.exitAgo?.let { o.put("exitAgo",it) }
        a.probe?.let { p -> o.put("mode",p.mode).put("pid",p.pid).put("ageS",p.ageS).put("car",p.car).put("btAudio",p.btAudio)
            if(p.raw>=0) o.put("rawMode",p.raw);p.update?.let { o.put("upd",it) };p.installer?.let { o.put("inst",it) }
            p.commDevice?.let { o.put("commDevice",it) } }
        return o
    }

    /** v4.0 r21-2: one failure moment of the card's window, [code] from [CallCardOverlay.failCode]: counted in `today.causes`. */
    fun failure(context:Context,code:String) {
        val c=causeCode(code)
        if(c.isEmpty()) return
        if(c.contains(":d0")) synchronized(lock) { if(inCall) deniedDuring=true }
        write(context,emptyMap(),null,causes=mapOf(c to 1),failAt=clock())
    }
    /** v4.1 r22-2: what became of the fallback notice of this call ([CallCardOverlay] a second after posting it): [shown] found
     * among the active notices, [muted] notices off or the channel below high importance. Told once per call; the settings
     * are not changed (the heartbeat says it). */
    fun fallbackNotice(context:Context,shown:Boolean,muted:Boolean) {
        if(synchronized(lock) { if(noticeTold) false else { noticeTold=true;true } }) {
            val inc=LinkedHashMap<String,Int>();if(shown) inc[FALLBACK_SHOWN]=1;if(muted) inc[FALLBACK_MUTED]=1
            if(inc.isNotEmpty()) write(context,inc,null)
        }
    }
    /** v4.3 r24-1: the card's notice went up for the first time in this call ([CallCardOverlay]): the time since the call's
     * first state (the receiver's), kept among today's samples. Nothing when the call's start is not known. */
    fun noticeShown(context:Context) {
        val at=elapsed()
        val ms=synchronized(lock) { startAt?.let { (at-it).coerceAtLeast(0) } } ?: return
        write(context,emptyMap(),null,noticeMs=ms)
    }
    /** v4.8 r29-2: the card's notice alerted once more [ms] after this call was answered ([CallCardOverlay]); once per call,
     * never for an ignored one. */
    fun noticeAgain(context:Context,ms:Long,late:Boolean=false) {
        if(synchronized(lock) { if(againTold || ignoredSeen) false else { againTold=true;true } })
            write(context,if(late) mapOf(NOTICE_AGAIN to 1,NOTICE_AGAIN_LATE to 1) else mapOf(NOTICE_AGAIN to 1),null,noticeAgainMs=ms.coerceAtLeast(0))
    }
    /** v4.3 r24-1: the app was opened by a tap on the card's notice ([kr.callbrief.pipeline.MainActivity]). */
    fun fallbackSeen(context:Context) { write(context,mapOf(FALLBACK_SEEN to 1),null) }
    /** v4.9 r30-2: this call's notice asked to be a Live Update ([CallCardOverlay], once per call). */
    fun promoteAsked(context:Context) { write(context,mapOf(PROMOTE_ASKED to 1),null) }
    /** v4.9 r30-2: this call's notice was found promoted ([CallCardOverlay], once per call). */
    fun promoted(context:Context) { write(context,mapOf(PROMOTED to 1),null) }
    /** v4.9 r30-2: [android.app.NotificationManager.canPostPromotedNotifications] now (API 36; the person may turn it off in
     * the app's notification settings); null below API 36 or when it cannot be read. */
    fun canPostPromoted(c:Context):Boolean? = if(android.os.Build.VERSION.SDK_INT<android.os.Build.VERSION_CODES.BAKLAVA) null else
        runCatching { c.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() }.getOrNull()
    fun noticeTap(context:Context) { write(context,mapOf(NOTICE_TAPS to 1),null) }
    /** Every call state the service sees ([CallCardService.follow]), with its verdict [reason]: [CallCardService.SHOW],
     * [NO_NUMBER], [NO_CARD], [CallCardService.IGNORED], [CallCardService.OFF], [CallCardService.WAITING] or null. IDLE ends the
     * call: then `calls` and what is only known at the end (no number, ignored, off, a call going out) are counted. */
    fun follow(context:Context,snap:CallSession.Snapshot,reason:String?) {
        val inc=LinkedHashMap<String,Int>()
        var askRole=false
        var unreached:Attempt?=null
        // v4.1 r22-2: the overlay check at the call's start and end (a binder call, outside the lock).
        val starting=snap.state!=CallSession.State.IDLE && synchronized(lock) { !inCall }
        val ending=snap.state==CallSession.State.IDLE && synchronized(lock) { inCall }
        val drawNow=if(starting || ending) runCatching { canDrawNow(context) }.getOrNull() else null
        synchronized(lock) {
            val at=signalAt;val c=signalCold;signalAt=null;signalCold=false
            if(snap.state==CallSession.State.IDLE) {
                if(inCall) {
                    inc[CALLS]=1
                    if(cold) inc[COLD]=1
                    if(allowedAtStart==false) inc[DENIED_AT_START]=1
                    if(drawNow==false) inc[DENIED_AT_END]=1
                    if(allowedAtStart==true && deniedDuring && drawNow==true) inc[FLIP_CALLS]=1
                    when {
                        ignoredSeen -> inc[IGNORED]=1
                        offSeen -> inc[OFF]=1
                        else -> {
                            if(direction==CallSession.Direction.OUT) { inc[ELIGIBLE_OUTGOING]=1;askRole=true }
                            if(noNumberSeen && told==null) {
                                inc[NO_NUMBER]=1
                                inc[if(direction==CallSession.Direction.OUT) NO_NUMBER_OUT else NO_NUMBER_IN]=1
                            }
                        }
                    }
                    // v3.6.1 (K3): a call the card never put a window up for is kept in `recent` too (the card tells its own).
                    if(told==null || told==NO_CARD) {
                        val r=when { ignoredSeen -> IGNORED;offSeen -> OFF;told==NO_CARD -> NO_CARD;noNumberSeen -> NO_NUMBER;else -> "none" }
                        unreached=Attempt(r,r,canDraw=false,cold=cold,out=direction==CallSession.Direction.OUT)
                    }
                }
                resetCall()
            } else {
                // A new call: whatever the card told late about the one before is not held against this one.
                if(!inCall) { resetCall();inCall=true;startAt=at;cold=c;allowedAtStart=drawNow }
                snap.direction?.let { direction=it }
                snap.phoneKey?.let { key=it }
                if(snap.ignored) ignoredSeen=true
                when(reason) {
                    NO_NUMBER -> noNumberSeen=true
                    CallCardService.IGNORED -> ignoredSeen=true
                    CallCardService.OFF -> offSeen=true
                    NO_CARD -> if(told==null && !ignoredSeen) { told=NO_CARD;inc[NO_CARD]=1 }
                }
            }
        }
        if(askRole && !runCatching { roleHeld(context) }.getOrDefault(false)) inc[NO_ROLE]=1
        val e=unreached?.let { u -> entry(u.copy(probe=runCatching { probe(context) }.getOrNull()),clock()).apply { remove("canDraw") } }
        if(inc.isNotEmpty() || e!=null) write(context,inc,null,e)
    }

    /** v4.7 r28-2: this call's number was called earlier today ([today]) and today's line is due, "정리 중이에요" ([pending]) or
     * the facts only ([fact], r28-3); told once per call by [CallCardService.follow] once the number is known. Nothing for an
     * ignored call. */
    fun repeat(context:Context,today:Boolean,pending:Boolean,fact:Boolean) {
        val inc=LinkedHashMap<String,Int>()
        synchronized(lock) {
            if(!inCall || repeatTold || ignoredSeen) return
            repeatTold=true
            if(today) inc[REPEAT_TODAY]=1
            if(today && pending) inc[REPEAT_PENDING]=1
            if(today && fact) inc[REPEAT_FACT]=1
        }
        if(inc.isNotEmpty()) write(context,inc,null)
    }
    /** v4.7 r28-2: today's line went up in the card's window or its notice ([CallCardOverlay]); once per call. */
    fun repeatShown(context:Context) {
        if(synchronized(lock) { if(repeatShownTold || ignoredSeen) false else { repeatShownTold=true;true } }) write(context,mapOf(REPEAT_SHOWN to 1),null)
    }
    /** The service could not be started from the background ([CallCardService.follow]) or could not go foreground. Once per call. */
    fun fgsRefused(context:Context) { if(synchronized(lock) { if(fgsTold) false else { fgsTold=true;true } }) write(context,mapOf(FGS_REFUSED to 1),null) }
    /** r14-2: the person opened the folded card again. Once per call. */
    fun expanded(context:Context) { if(synchronized(lock) { if(expandTold || !inCall) false else { expandTold=true;true } }) write(context,mapOf(EXPANDED to 1),null) }
    /** r14-2: the person closed the card [shownMs] after it showed; counted when sooner than [QUICK_CLOSE_MS]. Once per call. */
    fun closed(context:Context,shownMs:Long) {
        if(shownMs>=QUICK_CLOSE_MS) return
        if(synchronized(lock) { if(closeTold) false else { closeTold=true;true } }) write(context,mapOf(CLOSED_UNDER_2S to 1),null)
    }

    private fun resetCall() {
        inCall=false;told=null;noNumberSeen=false;ignoredSeen=false;offSeen=false;direction=null;key=null;startAt=null;cold=false
        fgsTold=false;expandTold=false;closeTold=false;allowedAtStart=null;deniedDuring=false;noticeTold=false
        repeatTold=false;repeatShownTold=false;againTold=false
    }

    private fun write(context:Context,inc:Map<String,Int>,sample:Pair<Long,Boolean>?,entry:JSONObject?=null,causes:Map<String,Int> =emptyMap(),
                      okAt:Long?=null,failAt:Long?=null,noticeMs:Long?=null,noticeAgainMs:Long?=null) {
        val app=context.applicationContext ?: context
        val now=clock()
        val open=ContactCards.lastOpenMs.takeIf { it>=0 }
        writer.execute { runCatching { SecureSettings(app).update { s -> s.put(PipelineSettingsKeys.CARD_STATS,add(read(s),inc,now,sample,open,entry,causes,okAt,failAt,noticeMs,noticeAgainMs)) } }
            .onFailure { Log.w(TAG,"not counted: ${it.javaClass.simpleName}") } }
    }

    /** KST day of [ms] as yyyymmdd. */
    fun day(ms:Long):Int { val d=Instant.ofEpochMilli(ms).atZone(KST).toLocalDate();return d.year*10_000+d.monthValue*100+d.dayOfMonth }

    /** The stored counts (an object, or the same as text); empty when there are none. */
    fun read(s:JSONObject):JSONObject = when(val v=s.opt(PipelineSettingsKeys.CARD_STATS)) {
        is JSONObject -> v
        is String -> runCatching { JSONObject(v) }.getOrDefault(JSONObject())
        else -> JSONObject() }

    /** [stats] with one more [what] at [now]. */
    fun add(stats:JSONObject,what:String,now:Long):JSONObject=add(stats,mapOf(what to 1),now)
    /** [stats] with [inc] added at [now]: the totals and today's (a new KST day starts today's from zero); [sample] a ring-to-card
     * time (ms, cold) kept among the newest [SAMPLES]; [cardOpenMs] the last card file open; [entry] one more `recent` call (the
     * newest [RECENT] kept). */
    fun add(stats:JSONObject,inc:Map<String,Int>,now:Long,sample:Pair<Long,Boolean>?=null,cardOpenMs:Long?=null,entry:JSONObject?=null,
            causes:Map<String,Int> =emptyMap(),okAt:Long?=null,failAt:Long?=null,noticeMs:Long?=null,noticeAgainMs:Long?=null):JSONObject {
        val out=clean(stats)
        val today=day(now)
        val same=stats.optInt("day",0)==today
        val t=if(same) clean(stats.optJSONObject("today") ?: JSONObject()) else clean(JSONObject())
        inc.forEach { (k,n) -> if(k in KINDS) { out.put(k,out.getInt(k)+n);t.put(k,t.getInt(k)+n) } }
        // v4.0 r21-2: today's cause codes (a new day starts them from nothing).
        val kept=if(same) causesOf(stats.optJSONObject("today")) else JSONObject()
        causes.forEach { (k,n) -> if(kept.has(k) || kept.length()<MAX_CAUSES) kept.put(k,kept.optInt(k)+n) }
        if(kept.length()>0) t.put(CAUSES,kept)
        // v4.1 r22-2: the last drawn window (kept over days) and the day's first failure with the last drawn one before it.
        val lastOk=(stats.opt(LAST_OK_MS) as? Number)?.toLong()
        val old=if(same) stats.optJSONObject("today") else null
        (old?.opt(FIRST_FAIL_HM) as? Number)?.let { t.put(FIRST_FAIL_HM,it.toInt()) }
        (old?.opt(OK_BEFORE_MS) as? Number)?.let { t.put(OK_BEFORE_MS,it.toLong()) }
        if(failAt!=null && !t.has(FIRST_FAIL_HM)) { val z=Instant.ofEpochMilli(failAt).atZone(KST);t.put(FIRST_FAIL_HM,z.hour*100+z.minute)
            lastOk?.let { t.put(OK_BEFORE_MS,it) } }
        (okAt ?: lastOk)?.let { out.put(LAST_OK_MS,it) }
        // v4.3 r24-1: today's call-start-to-notice times (a new day starts them from nothing), the newest [SAMPLES].
        val ns=numbers(old?.optJSONArray(NOTICE_SAMPLES)).toMutableList();noticeMs?.let { ns+=it }
        if(ns.isNotEmpty()) t.put(NOTICE_SAMPLES,JSONArray(ns.takeLast(SAMPLES)))
        // v4.8 r29-2: today's answer-to-notice-again times, the same way.
        val ag=numbers(old?.optJSONArray(NOTICE_AGAIN_SAMPLES)).toMutableList();noticeAgainMs?.let { ag+=it }
        if(ag.isNotEmpty()) t.put(NOTICE_AGAIN_SAMPLES,JSONArray(ag.takeLast(SAMPLES)))
        out.put("day",today).put("today",t)
        for(name in listOf("ring","ringCold")) {
            val kept=numbers(stats.optJSONArray(name)).toMutableList()
            if(sample!=null && (name=="ringCold")==sample.second) kept+=sample.first
            if(kept.isNotEmpty()) out.put(name,JSONArray(kept.takeLast(SAMPLES)))
        }
        (cardOpenMs ?: (stats.opt("cardOpenMs") as? Number)?.toLong())?.let { out.put("cardOpenMs",it) }
        val recent=recent(stats.optJSONArray("recent")).toMutableList()
        entry?.let { recent+=safe(it) }
        if(recent.isNotEmpty()) out.put("recent",JSONArray(recent.takeLast(RECENT)))
        return out
    }
    /** `today.causes` as stored: code keys ([failure]'s), whole counts only. */
    private fun causesOf(today:JSONObject?):JSONObject = JSONObject().apply {
        val c=today?.optJSONObject(CAUSES) ?: return@apply
        // Review L7: the same code filter as [failure] for whatever the settings hold.
        for(k in c.keys()) { val n=(c.opt(k) as? Number)?.toInt() ?: continue;if(n>0 && length()<MAX_CAUSES && causeCode(k)==k) put(k,n) } }
    /** A cause code as [failure] keeps it: 40 characters at most, ASCII letters, digits, `_`, `-`, `:`, no 6 digits (empty: none). */
    internal fun causeCode(code:String):String = code.take(40).filter { ch -> ch.code<128 && ch.isLetterOrDigit() || ch=='_' || ch=='-' || ch==':' }
        .takeIf { it.isNotEmpty() && it.count(Char::isDigit)<6 } ?: ""
    /** The stored `recent` entries, each with [RECENT_KEYS] only. */
    private fun recent(a:JSONArray?):List<JSONObject> = a?.let { (0 until it.length()).mapNotNull { i -> it.optJSONObject(i)?.let(::safe) } }.orEmpty()
    /** [o] with [RECENT_KEYS] only: numbers, yes/no and short codes (ASCII letters, digits, `_`, `-`, `:`). */
    internal fun safe(o:JSONObject):JSONObject = JSONObject().apply {
        for(k in RECENT_KEYS) when(val v=o.opt(k)) {
            is Boolean -> put(k,v)
            is Number -> if(v !is Double || v.isFinite()) put(k,v)
            // A code, never anything with as many digits as a phone number.
            is String -> v.take(60).filter { c -> c.code<128 && c.isLetterOrDigit() || c=='_' || c=='-' || c==':' }
                .takeIf { it.isNotEmpty() && it.count(Char::isDigit)<6 }?.let { put(k,it) }
        }
    }
    private fun numbers(a:JSONArray?):List<Long> = a?.let { (0 until it.length()).mapNotNull { i -> (it.opt(i) as? Number)?.toLong()?.takeIf { v -> v>=0 } } }.orEmpty()

    /** The counts only (whole numbers, 0 when missing): what the heartbeat may carry. */
    fun clean(o:JSONObject):JSONObject = JSONObject().apply { KINDS.forEach { k -> put(k,(o.opt(k) as? Number)?.toInt()?.coerceAtLeast(0) ?: 0) } }

    /** {p50,max,n} of [ms] (n 0 and no p50 when empty). */
    internal fun summary(ms:List<Long>):JSONObject {
        val o=JSONObject().put("n",ms.size)
        if(ms.isEmpty()) return o
        val s=ms.sorted()
        return o.put("p50",s[(s.size-1)/2]).put("max",s.last())
    }

    /** The heartbeat's `callCard`: every count (zeros when not counted), today's KST day and today's counts (zeros on a new day,
     * so a quiet day closes the watchdog's issue), `ringToCardMs`, `ringToCardMsCold`, `cardOpenMs` and (v3.6.1) `recent`, the
     * newest [RECENT] calls ([entry], oldest first). Null before this
     * version saw any call. [now] null: the day as stored. */
    fun heartbeat(s:JSONObject,now:Long?=null,installedMs:Long?=null,api36:Boolean=false,canPost:Boolean?=null):JSONObject? {
        val st=read(s)
        if(KINDS.none { st.has(it) }) return null
        val stored=st.optInt("day",0);val day=now?.let(::day) ?: stored
        val t=clean(if(day==stored) st.optJSONObject("today") ?: JSONObject() else JSONObject())
        if(day==stored) causesOf(st.optJSONObject("today")).takeIf { it.length()>0 }?.let { t.put(CAUSES,it) }
        if(day==stored) st.optJSONObject("today")?.let { o -> for(k in listOf(FIRST_FAIL_HM,OK_BEFORE_MS)) (o.opt(k) as? Number)?.let { t.put(k,it.toLong()) } }
        // v4.3 r24-1: the median only (a number), not the samples.
        if(day==stored) numbers(st.optJSONObject("today")?.optJSONArray(NOTICE_SAMPLES)).takeIf { it.isNotEmpty() }?.let { t.put(NOTICE_MS,summary(it).getLong("p50")) }
        if(day==stored) numbers(st.optJSONObject("today")?.optJSONArray(NOTICE_AGAIN_SAMPLES)).takeIf { it.isNotEmpty() }?.let { t.put(NOTICE_AGAIN_MS,summary(it).getLong("p50")) }
        installedMs?.takeIf { it>0 }?.let { t.put(INSTALLED_MS,it) }
        val out=clean(st).put("day",day).put("today",t)
        out.put("ringToCardMs",summary(numbers(st.optJSONArray("ring")))).put("ringToCardMsCold",summary(numbers(st.optJSONArray("ringCold"))))
        (st.opt("cardOpenMs") as? Number)?.toLong()?.let { out.put("cardOpenMs",it) }
        out.put("recent",JSONArray(recent(st.optJSONArray("recent")).takeLast(RECENT)))
        out.put(PROMOTE,promote(t,api36,canPost))
        return out
    }

    /** v4.9 r30-2: `callCard.promote`: Android 16 or later ([api36]), the promotion allowed now ([canPost], null when not
     * read), and today's calls that asked ([PROMOTE_ASKED]) and were promoted ([PROMOTED]). */
    internal fun promote(today:JSONObject,api36:Boolean,canPost:Boolean?):JSONObject = JSONObject().put("api36",api36)
        .put("canPost",canPost ?: JSONObject.NULL).put("asked",today.optInt(PROMOTE_ASKED,0)).put("promoted",today.optInt(PROMOTED,0))

    /** Host tests: back to the start. */
    internal fun resetForHost() {
        synchronized(lock) { resetCall();signalAt=null;signalCold=false;firstSignal=true }
        clock={ System.currentTimeMillis() };elapsed={ SystemClock.elapsedRealtime() };processStart={ android.os.Process.getStartElapsedRealtime() }
        probe={ c -> runCatching { CardProbe.read(c) }.getOrNull() }
        notifyAllowed={ c -> c.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled()!=false }
        isThin={ c,k -> ContactCards.get(c,k)?.thin!=null };roleHeld={ c -> CallCardService.roleHeld(c) }
        canDrawNow={ c -> android.provider.Settings.canDrawOverlays(c) }
    }
}

/** v3.6.1 (DESIGN_V7 K3): what the phone says around the card's window, read without any permission. Every read is cheap (a
 * binder call or two) and runs off the ringing path ([CallCardOverlay] reads it on its own thread after the window is added). */
internal object CardProbe {
    /** The raw mode of the app op "draw over other apps" for this app ([android.app.AppOpsManager] MODE_*), -1 when not read. */
    fun overlayMode(c:Context):Int = runCatching {
        val ops=c.getSystemService(android.app.AppOpsManager::class.java) ?: return@runCatching -1
        val uid=android.os.Process.myUid()
        if(android.os.Build.VERSION.SDK_INT>=29) ops.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,uid,c.packageName)
        else @Suppress("DEPRECATION") ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,uid,c.packageName)
    }.getOrDefault(-1)
    fun pid():Int = android.os.Process.myPid()
    /** Seconds since this process started ([android.os.Process.getStartElapsedRealtime]). */
    fun ageS():Long = ((SystemClock.elapsedRealtime()-android.os.Process.getStartElapsedRealtime())/1_000).coerceAtLeast(0)
    fun car(c:Context):Boolean = runCatching { c.getSystemService(android.app.UiModeManager::class.java)?.currentModeType==android.content.res.Configuration.UI_MODE_TYPE_CAR }.getOrDefault(false)
    private val BT=setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,26 /* TYPE_BLE_HEADSET */,27 /* TYPE_BLE_SPEAKER */)
    /** A Bluetooth audio output is connected (the device list needs no permission). */
    fun btAudio(c:Context):Boolean = runCatching { c.getSystemService(android.media.AudioManager::class.java)
        ?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)?.any { it.type in BT }==true }.getOrDefault(false)
    /** The call audio's device type (API 31+), null when none or not known. */
    fun commDevice(c:Context):Int? = if(android.os.Build.VERSION.SDK_INT<31) null else runCatching {
        c.getSystemService(android.media.AudioManager::class.java)?.communicationDevice?.type }.getOrNull()
    fun read(c:Context):CardStats.Probe = CardStats.Probe(overlayMode(c),pid(),ageS(),car(c),btAudio(c),commDevice(c),
        overlayRawMode(c),lastUpdateMs(c)?.let { updateBucket(System.currentTimeMillis()-it) },installerKind(c))
    /** v4.1 r22-2: the raw mode of the same app op (API 29+, [android.app.AppOpsManager.unsafeCheckOpRawNoThrow]): the user's
     * setting before the system's restrictions; -1 when not read. [overlayMode] is the mode with them. */
    fun overlayRawMode(c:Context):Int = if(android.os.Build.VERSION.SDK_INT<29) -1 else runCatching {
        val ops=c.getSystemService(android.app.AppOpsManager::class.java) ?: return@runCatching -1
        ops.unsafeCheckOpRawNoThrow(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,android.os.Process.myUid(),c.packageName)
    }.getOrDefault(-1)
    /** v4.1 r22-2: this app's last install or update ([android.content.pm.PackageInfo.lastUpdateTime], epoch ms), null when not read. */
    fun lastUpdateMs(c:Context):Long? = runCatching { c.packageManager.getPackageInfo(c.packageName,0).lastUpdateTime.takeIf { it>0 } }.getOrNull()
    /** v4.1 r22-2: how long ago, in buckets: u1 (under 1 hour), u6, u24, u48, uo (older). */
    fun updateBucket(ms:Long):String = when { ms<3_600_000L -> "u1";ms<6*3_600_000L -> "u6";ms<24*3_600_000L -> "u24";ms<48*3_600_000L -> "u48";else -> "uo" }
    /** Stores by their installer package (the kind only goes up, never the name). */
    private val STORES=setOf("com.android.vending","com.sec.android.app.samsungapps","com.skt.skaf.A000Z00040","com.kt.olleh.storefront","com.lguplus.appstore")
    private val PACKAGE_INSTALLERS=setOf("com.google.android.packageinstaller","com.android.packageinstaller","com.samsung.android.packageinstaller")
    /** v4.1 r22-2: who installed the running version ([android.content.pm.PackageManager.getInstallSourceInfo], API 30+), as a
     * kind only: `is` this app itself (its own update), `ip` a store, `ik` the system's package installer (a file opened by
     * hand), `in` none, `io` another app; null when not read. */
    fun installerKind(c:Context):String? = if(android.os.Build.VERSION.SDK_INT<30) null else runCatching {
        installerKindOf(c.packageManager.getInstallSourceInfo(c.packageName).installingPackageName,c.packageName) }.getOrNull()
    internal fun installerKindOf(installer:String?,self:String):String = when(installer) {
        null,"" -> "in";self -> "is";in STORES -> "ip";in PACKAGE_INSTALLERS -> "ik";else -> "io" }
    /** v4.0 r21-2: how this app's last process ended ([android.app.ApplicationExitInfo] reason, epoch ms), API 30+; null when
     * none is kept or it cannot be read. No permission needed (the app's own exits). */
    fun lastExit(c:Context):Pair<Int,Long>? = if(android.os.Build.VERSION.SDK_INT<30) null else runCatching {
        c.getSystemService(android.app.ActivityManager::class.java)?.getHistoricalProcessExitReasons(c.packageName,0,1)?.firstOrNull()?.let { it.reason to it.timestamp } }.getOrNull()
}
