package kr.callbrief

import kr.co.callsummary.core.android.ProtectedDatabase
import org.json.JSONObject

/** v5.8 (design v5.7 10절): how large the call store may be when it is written, from the mailbox's app/config.json
 * `db.limitMiB` (16, 24 or 32), kept in settings [KEY]. Like [DbFormat]: only an explicit allowed value changes what is
 * stored; nothing stored: 16, as before v5.8. Every build from v5.8 on reads up to 32 MiB whatever this says, and a store
 * already over a lowered line goes on being written ([ProtectedDatabase.plainLimit]). */
internal object DbLimit {
    const val KEY="dbLimitMiB"
    val SIZES=setOf(16,24,32)
    const val DEFAULT=16
    fun valid(v:Any?):Int?=when(v) { is Int -> v;is Long -> v.takeIf { it in 0..1000 }?.toInt();else -> null }?.takeIf { it in SIZES }
    fun of(text:String?):Int? = runCatching { JSONObject(text ?: return null).optJSONObject("db")?.opt("limitMiB") }.getOrNull()?.let(::valid)
    fun apply(settings:SecureSettings,text:String?) {
        val want=of(text)
        if(want!=null && valid(settings.snapshot().opt(KEY))!=want) settings.update { it.put(KEY,want) }
        load(settings.snapshot())
    }
    /** Puts the stored line in force for the next write. */
    fun load(s:JSONObject?) = ProtectedDatabase.plainLimit(GeneralLocalStore.DATABASE,(valid(s?.opt(KEY)) ?: DEFAULT)*1024*1024)
    /** The line in force, which the shares ([kr.callbrief.pipeline.StatusLights.dbPercent]) are measured on. */
    fun bytes():Long=ProtectedDatabase.plainLimit(GeneralLocalStore.DATABASE).toLong()
    fun mib():Int=(bytes()/(1024*1024)).toInt()
}
