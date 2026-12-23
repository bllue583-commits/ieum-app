package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.LedgerPrune
import kr.co.callsummary.core.android.ProtectedDatabase
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** v3.8 r18 (DESIGN_V7 4.1): what the sealed store's daily ledger prune did ([PRUNE], heartbeat `dbPrune`) and the writes
 * it refused for its size ([FULL], heartbeat `dbFull`, the light "저장 공간이 다 찼어요", S4). Numbers, days and codes only. */
internal object DbStore {
    /** {day, atMs, deleted{table: rows}, charsBefore, charsAfter, skipped, ms, copyAtMs, copy}, the last run. */
    const val PRUNE="dbPrune"
    /** {count, firstMs, lastMs}: the call store refused a write because the whole store is at its limit ([kr.callbrief.DbLimit] or 100,000
     * rows; [ProtectedDatabase.CAPACITY_TOTAL]). Only this one says "다 찼어요". */
    const val FULL="dbFull"
    /** {count, lastMs}: every other capacity refusal (one row over 1 MiB, or another sealed store such as the cards file). */
    const val ROW_TOO_BIG="dbRowTooBig"
    /** v5.6 (design v5.7 9-2 #3): {day, atMs, and the counts of [kr.callbrief.LedgerRetire.count]}, the last run. */
    const val RETIRE="dbRetire"
    /** v5.8: {day, atMs, files, loose}: the sealed recordings in the vault after the daily prune, and those no reference names. */
    const val VAULT="vaultFiles"
    fun vaultJson(files:Int,loose:Int,now:Long,old:kr.callbrief.OldIntakes.Result?=null):JSONObject=JSONObject().put("day",Telemetry.day(now)).put("atMs",now).put("files",files).put("loose",loose)
        .also { o -> old?.let { o.put("givenUp",it.givenUp).put("givenUpNew",it.fresh).put("fuse",it.fuse).put("dropped",it.dropped).put("dropFailed",it.failed).put("dropHeld",it.held)
            .put("looseGivenUp",it.waiting).put("looseOpen",it.open).put("looseOther",it.other) } }
    /** The old recordings given up ([kr.callbrief.OldIntakes.Result]); null when that step did not run (a call, an error). */
    private val VAULT_OLD=listOf("givenUp","givenUpNew","fuse","dropped","dropFailed","dropHeld","looseGivenUp","looseOpen","looseOther")
    fun vaultHeartbeat(stored:Any?):JSONObject? = jsonOf(stored)?.let { o -> JSONObject().put("day",o.optString("day").takeIf { DAY.matches(it) } ?: JSONObject.NULL)
        .put("atMs",num(o.opt("atMs"))).put("files",num(o.opt("files"))).put("loose",num(o.opt("loose"))).also { b -> VAULT_OLD.forEach { b.put(it,num(o.opt(it))) } } }
    /** The version code whose first prune ran (not skipped): the first run after an update is queued until it is this build's. */
    const val PRUNED_VERSION="dbPruneVersion"
    /** The light and the watchdog say "다 찼어요" while the last refusal is at most this old. */
    const val FULL_RECENT_MS=24*3_600_000L
    const val FULL_WORDS="저장 공간이 다 찼어요. 새 통화가 저장되지 않을 수 있어요. 관리하는 분께 알려 주세요."

    private val DAY=Regex("""\d{4}-\d{2}-\d{2}""")
    private fun jsonOf(v:Any?):JSONObject? = when(v) { is JSONObject -> v;is String -> runCatching { JSONObject(v) }.getOrNull();else -> null }
    private fun num(v:Any?):Any = (v as? Number)?.toLong()?.takeIf { it>=0 } ?: JSONObject.NULL

    fun pruneJson(r:LedgerPrune.Result,now:Long):JSONObject {
        val deleted=JSONObject();r.deleted.forEach { (t,n) -> deleted.put(PhoneStatus.code(t).take(40),n) }
        return JSONObject().put("day",Telemetry.day(now)).put("atMs",now).put("deleted",deleted)
            .put("charsBefore",num(r.charsBefore)).put("charsAfter",num(r.charsAfter))
            .put("skipped",r.skipped?.let(PhoneStatus::code)?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
            .put("ms",r.ms).put("copyAtMs",num(r.copyAtMs)).put("copy",r.copy ?: JSONObject.NULL)
    }
    /** True when [stored] is a result of the same day that deleted rows and [next] deleted none (or was skipped): the day's
     * real deletion stays in the heartbeat. */
    fun keepEarlier(stored:Any?,next:JSONObject):Boolean {
        val o=jsonOf(stored) ?: return false
        fun sum(j:JSONObject)=j.optJSONObject("deleted")?.let { d -> d.keys().asSequence().sumOf { d.optLong(it) } } ?: 0L
        return o.optString("day")==next.optString("day") && sum(o)>0 && sum(next)==0L
    }
    /** The heartbeat's `dbPrune` from the stored value (whatever is stored under the key: numbers and codes only). */
    fun pruneHeartbeat(stored:Any?):JSONObject? {
        val o=jsonOf(stored) ?: return null
        val deleted=JSONObject()
        o.optJSONObject("deleted")?.let { d -> d.keys().forEach { k -> val n=PhoneStatus.code(k).take(40);if(n.isNotEmpty() && n.count(Char::isDigit)<6) deleted.put(n,d.optLong(k)) } }
        return JSONObject().put("day",o.optString("day").takeIf { DAY.matches(it) } ?: JSONObject.NULL).put("atMs",o.optLong("atMs"))
            .put("deleted",deleted).put("charsBefore",num(o.opt("charsBefore"))).put("charsAfter",num(o.opt("charsAfter")))
            .put("skipped",PhoneStatus.code(o.optString("skipped").takeIf { o.opt("skipped") is String } ?: "").takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
            .put("ms",num(o.opt("ms"))).put("copyAtMs",num(o.opt("copyAtMs")))
            .put("copy",o.optString("copy").takeIf { it in COPY_CODES } ?: JSONObject.NULL)
    }
    fun retireJson(c:JSONObject,now:Long):JSONObject = JSONObject(c.toString()).put("day",Telemetry.day(now)).put("atMs",now)
    private val RETIRE_NUMBERS=listOf("atMs","days","retireDays","keepDays","cutoffMs","storedCutoffMs","scopes","eligible","held","recent","noMeta",
        "docs","oldRoots","pins","versionReq3","chars","unreadable","copyWaitMs","charsAfterRetire","ms",
        // v5.7: why held and RETRY rows stay (LedgerRetire.count).
        "heldNew","heldPending","retryNew","retryPending","retryVault","retryStale","retryOldestDays","retryNewestDays")
    /** A count put off (a call then): only this code, and only when that day has no count yet ([takesRetire]). */
    private val RETIRE_SKIPS=setOf(LedgerPrune.SKIP_IN_CALL)
    /** True when [next] goes in; false when it is a put-off count and [stored] is a real count of the same day (that stays). */
    fun takesRetire(stored:Any?,next:JSONObject):Boolean { val o=jsonOf(stored) ?: return true
        return !(next.has("skipped") && !o.has("skipped") && o.optString("day")==next.optString("day")) }
    /** The heartbeat's `dbRetire` from the stored value: the listed numbers, bySelection{current,old}, byAge{d30..d90},
     * byStatus{STATE: n} (state names as codes) and v5.7 heldErr/retryErr{CODE: n}, whatever else is stored. */
    fun retireHeartbeat(stored:Any?):JSONObject? {
        val o=jsonOf(stored) ?: return null
        val out=JSONObject().put("day",o.optString("day").takeIf { DAY.matches(it) } ?: JSONObject.NULL)
        RETIRE_NUMBERS.forEach { k -> out.put(k,(o.opt(k) as? Number)?.toLong() ?: JSONObject.NULL) }
        o.optString("skipped").takeIf { it in RETIRE_SKIPS }?.let { out.put("skipped",it) }
        fun nums(k:String,keys:List<String>?):JSONObject { val j=JSONObject();val src=o.optJSONObject(k) ?: return j
            for(key in keys ?: src.keys().asSequence().toList()) {
                val name=if(keys!=null) key else PhoneStatus.code(key).take(30).takeIf { it.isNotEmpty() && it.none(Char::isDigit) } ?: continue
                (src.opt(key) as? Number)?.let { j.put(name,it.toLong()) } }
            return j }
        out.put("bySelection",nums("bySelection",listOf("current","old"))).put("byAge",nums("byAge",listOf("d30","d45","d60","d90"))).put("byStatus",nums("byStatus",null))
            .put("retryAge",nums("retryAge",kr.callbrief.LedgerRetire.RETRY_AGES))
        // Codes as LedgerRetire.errCounts writes them; any other key is dropped here, not cleaned into one.
        fun errs(k:String):JSONObject { val j=JSONObject();val src=o.optJSONObject(k) ?: return j
            src.keys().asSequence().filter { it==kr.callbrief.LedgerRetire.OTHER || kr.callbrief.LedgerRetire.errCode(it) }.take(kr.callbrief.LedgerRetire.ERR_TOP+1)
                .forEach { key -> (src.opt(key) as? Number)?.let { j.put(key,it.toLong()) } }
            return j }
        out.put("heldErr",errs("heldErr")).put("retryErr",errs("retryErr"))
        return out
    }
    private val COPY_CODES=setOf(LedgerPrune.COPY_MADE,LedgerPrune.COPY_KEPT,LedgerPrune.COPY_DELETED,LedgerPrune.COPY_NONE)
    fun fullHeartbeat(stored:Any?):JSONObject {
        val o=jsonOf(stored) ?: JSONObject()
        return JSONObject().put("count",o.optLong("count",0).coerceAtLeast(0)).put("firstMs",num(o.opt("firstMs"))).put("lastMs",num(o.opt("lastMs")))
    }
    /** The last refusal as stored in the settings ([install] writes each one soon after it happens; no IO here). */
    fun lastFullMs(s:JSONObject):Long = jsonOf(s.opt(FULL))?.optLong("lastMs",0) ?: 0L
    fun fullRecent(lastMs:Long,now:Long):Boolean = lastMs>0 && now-lastMs<=FULL_RECENT_MS // a time just after [now] (another clock read) counts too

    fun rowTooBigHeartbeat(stored:Any?):JSONObject {
        val o=jsonOf(stored) ?: JSONObject()
        return JSONObject().put("count",o.optLong("count",0).coerceAtLeast(0)).put("lastMs",num(o.opt("lastMs")))
    }

    private val lock=Any()
    private var flushedFull=0L
    private var flushedOther=0L
    private val scheduled=AtomicBoolean()
    private val writer=Executors.newSingleThreadExecutor()
    /** Once per process: each refusal is written to the settings soon after, off the refusing thread (the store is locked there). */
    fun install(context:Context) {
        val app=context.applicationContext ?: context
        ProtectedDatabase.onCapacityFailure { if(scheduled.compareAndSet(false,true)) runCatching { writer.execute { try { flush(app) } finally { scheduled.set(false) } } }.onFailure { scheduled.set(false) } }
    }
    private fun add(s:JSONObject,key:String,n:Long,last:Long) {
        val o=jsonOf(s.opt(key)) ?: JSONObject()
        o.put("count",o.optLong("count",0)+n).put("lastMs",maxOf(o.optLong("lastMs",0),last))
        if(key==FULL && o.optLong("firstMs",0)<=0) o.put("firstMs",last)
        s.put(key,o.toString())
    }
    /** The refusals this process counted since the last flush go into [FULL] (whole call store at its limit) or [ROW_TOO_BIG]
     * (anything else). The settings are not the sealed store, so this works when the store is full. */
    fun flush(context:Context) = synchronized(lock) {
        val db=kr.callbrief.GeneralLocalStore.DATABASE
        val full=ProtectedDatabase.capacityFailures(ProtectedDatabase.CAPACITY_TOTAL,db)
        val other=ProtectedDatabase.capacityFailures()-full
        if(full<=flushedFull && other<=flushedOther) return@synchronized
        val fullLast=ProtectedDatabase.lastCapacityFailureMs(ProtectedDatabase.CAPACITY_TOTAL,db);val anyLast=ProtectedDatabase.lastCapacityFailureMs()
        runCatching { kr.callbrief.SecureSettings(context.applicationContext ?: context).update { s ->
            if(full>flushedFull) add(s,FULL,full-flushedFull,fullLast)
            if(other>flushedOther) add(s,ROW_TOO_BIG,other-flushedOther,anyLast) } }.onSuccess { flushedFull=full;flushedOther=other }
    }
}
