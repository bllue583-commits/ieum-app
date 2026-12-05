package kr.callbrief

import kr.co.callsummary.core.android.ProtectedDatabase
import org.json.JSONObject

/** v5.2 (DESIGN_V8 13): the sealed call store's write format, from the mailbox's app/config.json `db.format` (1 or 2; absent or
 * anything else: 1), kept in settings [KEY] as last read (a network error keeps the last value) and put in force at every
 * store open. Only the call store ([GeneralLocalStore.DATABASE]) ever writes format 2; every build reads both. */
internal object DbFormat {
    const val KEY="dbFormat"
    fun valid(v:Any?):Int?=(v as? Number)?.takeIf { it.toDouble()==it.toInt().toDouble() }?.toInt()?.takeIf { it==1 || it==2 }
    /** The format [text] (the config file, null: none) asks for, null for the default (1). */
    fun of(text:String?):Int? = runCatching { JSONObject(text ?: return null).optJSONObject("db")?.opt("format") }.getOrNull()?.let(::valid)
    fun apply(settings:SecureSettings,text:String?) {
        val want=of(text);val snap=settings.snapshot();val stored=valid(snap.opt(KEY))
        if(want!=stored || (want==null && snap.has(KEY))) settings.update { if(want==null) it.remove(KEY) else it.put(KEY,want) }
        load(settings.snapshot())
    }
    /** Puts the stored format in force for the next write. */
    fun load(s:JSONObject?) {
        val lean=valid(s?.opt(KEY))==2
        ProtectedDatabase.leanWrites(if(lean) setOf(GeneralLocalStore.DATABASE) else emptySet(),"v"+BuildConfig.VERSION_CODE)
    }
    /** Heartbeat `dbFormat`: the call store's lean numbers in this process. */
    fun heartbeat():JSONObject { val st=ProtectedDatabase.leanStats(GeneralLocalStore.DATABASE)
        return JSONObject().put("last",st.last).put("proved",st.proved).put("mismatches",st.mismatches)
            .put("errors",st.errors).put("proofMs",st.proofMs) }
}
