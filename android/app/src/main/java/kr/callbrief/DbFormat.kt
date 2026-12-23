package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.android.ProtectedDatabase
import org.json.JSONObject

/** v5.2 (DESIGN_V8 13, design v5.2 3절): the sealed call store's write format, from the mailbox's app/config.json `db.format`
 * (1 or 2), kept in settings [KEY] and put in force where the store is opened ([GeneralLocalStore], the one place, P3).
 * Only an explicit `format` 1 or 2 changes it; a missing file, a broken file, no `db` block or a value outside {1,2} keeps
 * what is stored (P2). Nothing stored: format 1. Only the call store ([GeneralLocalStore.DATABASE]) ever writes format 2;
 * every build reads both. */
internal object DbFormat {
    const val KEY="dbFormat"
    /** Totals over processes (P4): proofs passed, proofs that did not match, errors, writes forced to format 2 over the line
     * (P6), and the once-a-day format-1 size with the format-2 size of the same moment (P7). */
    const val STATS="dbFormatStats"
    const val DAY_MS=86_400_000L
    fun valid(v:Any?):Int?=(v as? Number)?.takeIf { it.toDouble()==it.toInt().toDouble() }?.toInt()?.takeIf { it==1 || it==2 }
    /** The format [text] (the config file, null: none) asks for explicitly, null when it says nothing usable. */
    fun of(text:String?):Int? = runCatching { JSONObject(text ?: return null).optJSONObject("db")?.opt("format") }.getOrNull()?.let(::valid)
    fun apply(settings:SecureSettings,text:String?) {
        val want=of(text)
        if(want!=null && valid(settings.snapshot().opt(KEY))!=want) settings.update { it.put(KEY,want) }
        val s=settings.snapshot();this.want=valid(s.opt(KEY))
        load(s)
    }
    /** Puts the stored format in force for the next write. */
    fun load(s:JSONObject?) {
        val lean=valid(s?.opt(KEY))==2
        ProtectedDatabase.leanWrites(if(lean) setOf(GeneralLocalStore.DATABASE) else emptySet(),PROOF_TAG)
    }
    /** v5.7: what the round-trip proof is proved for. Not the build number any more: the proof runs inside the store's lock (17 s
     * on the phone) and has nothing new to show while the snapshot and restore code is the same. v5.6 left "v1082" on
     * the phone; v5.7 made the writing of format 2 faster, v5.8 gave both formats a movable
     * size line; each proves it once more. It changes whenever ProtectedDatabase.java changes (DbFormatTest holds the pair), to a value never used
     * before; the phone then proves once more. A proof that failed under a tag also stays failed until the tag changes. */
    const val PROOF_TAG="v5.8-line"
    /** Called where the store opens: the stored format before the first write. Never throws. The proof's tag is named first, so a
     * process whose settings cannot be read still knows it (P6 needs it; v5.2 M1). */
    fun loadFrom(context:Context) {
        runCatching { ProtectedDatabase.buildTag(PROOF_TAG) }
        runCatching { SecureSettings(context.applicationContext ?: context).snapshot() }.getOrNull()?.let { s ->
            runCatching { load(s) };runCatching { DbLimit.load(s) } } // v5.8: the write line next to it
    }

    /** This process's counts already added to [STATS]. */
    private var reportedProved=0;private var reportedMismatches=0;private var reportedErrors=0;private var reportedForced=0
    @Volatile private var beat:JSONObject?=null
    @Volatile private var want:Int?=null

    /** Before each heartbeat (P4): adds this process's new counts to the totals in settings and, once a day while the store
     * writes format 2, counts what format 1 would take now (nothing is written) next to the format-2 bytes of that moment (P7:
     * the last seal's, or the open's; not known yet in this process: not counted, tried at the next heartbeat). Never throws. */
    fun note(context:Context,now:Long=System.currentTimeMillis(),oneBytes:(String)->Long=ProtectedDatabase::formatOneBytes) { runCatching {
        val st=ProtectedDatabase.leanStats(GeneralLocalStore.DATABASE)
        val settings=SecureSettings(context.applicationContext ?: context)
        val proved=st.proved;val mismatches=st.mismatches;val errors=st.errors;val forced=st.forced
        val snap=settings.snapshot();want=valid(snap.opt(KEY))
        val old=snap.optJSONObject(STATS) ?: JSONObject()
        val totals=JSONObject(old.toString())
        synchronized(this) {
            totals.put("proved",old.optLong("proved")+(proved-reportedProved))
            totals.put("mismatches",old.optLong("mismatches")+(mismatches-reportedMismatches))
            totals.put("errors",old.optLong("errors")+(errors-reportedErrors))
            totals.put("forced",old.optLong("forced")+(forced-reportedForced))
        }
        val lean=st.last==2 || (st.last==0 && st.opened==2)
        val leanBytes=st.plainBytes
        if(lean && leanBytes>0 && now-old.optLong("oneAtMs",0L)>=DAY_MS) {
            // -1: the store is not open in this process (try next heartbeat); -2: failed (counted as tried, not again today);
            // over the write line comes back as the line + 1.
            val n=oneBytes(GeneralLocalStore.DATABASE)
            if(n>=0) { totals.put("oneBytes",n);totals.put("oneLeanBytes",leanBytes) }
            if(n!=-1L) totals.put("oneAtMs",now)
        }
        if(totals.toString()!=old.toString()) settings.update { it.put(STATS,totals) }
        synchronized(this) { reportedProved=proved;reportedMismatches=mismatches;reportedErrors=errors;reportedForced=forced }
        beat=totals
    } }

    /** Heartbeat `dbFormat`: the format asked for, v5.8 the write line in MiB and the heap after a write against its maximum, this process's last write and open format, the last seal's plain bytes, the
     * totals over processes ([note]), the last proof's milliseconds and the day's format-1 / format-2 pair (P7). */
    fun heartbeat():JSONObject { val st=ProtectedDatabase.leanStats(GeneralLocalStore.DATABASE);val t=beat
        return JSONObject().put("want",want ?: JSONObject.NULL).put("limitMiB",DbLimit.mib())
            .put("heapMb",ProtectedDatabase.sealHeapBytes().let { if(it<0) JSONObject.NULL else it/1_048_576 }).put("heapMaxMb",Runtime.getRuntime().maxMemory()/1_048_576).put("last",st.last).put("opened",st.opened).put("plainBytes",st.plainBytes)
            .put("proved",t?.optLong("proved") ?: st.proved.toLong()).put("mismatches",t?.optLong("mismatches") ?: st.mismatches.toLong())
            .put("errors",t?.optLong("errors") ?: st.errors.toLong()).put("forced",t?.optLong("forced") ?: st.forced.toLong()).put("proofMs",st.proofMs)
            .put("oneBytes",t?.takeIf { it.has("oneBytes") }?.optLong("oneBytes") ?: JSONObject.NULL)
            .put("oneLeanBytes",t?.takeIf { it.has("oneLeanBytes") }?.optLong("oneLeanBytes") ?: JSONObject.NULL)
            .put("oneAtMs",t?.takeIf { it.has("oneAtMs") }?.optLong("oneAtMs") ?: JSONObject.NULL) }

    internal fun resetForHost() { synchronized(this) { reportedProved=0;reportedMismatches=0;reportedErrors=0;reportedForced=0 };beat=null;want=null }
}
