package kr.callbrief

import org.json.JSONObject

/** v5.6 (design v5.7 R5, 9-2 #7, 9-3): the two switches of the old-record retirement, from the mailbox's app/config.json
 * `db.retireDays` (0 = off, or 30, 45, 60, 90: the discovery rows of a recording older than that retire) and
 * `db.requestKeepDays` (3 or 14: how long the request of a stored version is kept). Kept in settings [DAYS_KEY] and
 * [KEEP_KEY]. Like [DbFormat]: only an explicit allowed value changes what is stored; no file, a broken file, no `db` block,
 * no key or a value outside the set keeps it. Nothing stored: 0 days (off) and 14 days (as before v5.6). */
internal object DbRetire {
    const val DAYS_KEY="dbRetireDays"
    const val KEEP_KEY="dbRequestKeepDays"
    val DAYS=setOf(0,30,45,60,90)
    val KEEPS=setOf(3,14)
    const val KEEP_DEFAULT=14
    /** The days the counts use while the switch is off (design 9-4: the 30-day forecast). */
    const val COUNT_DAYS=30
    /** A whole JSON number (org.json gives Integer or Long); 30.0, "30" and true are not. */
    private fun whole(v:Any?):Int?=when(v) { is Int -> v;is Long -> v.takeIf { it in 0..1000 }?.toInt();else -> null }
    fun validDays(v:Any?):Int?=whole(v)?.takeIf { it in DAYS }
    fun validKeep(v:Any?):Int?=whole(v)?.takeIf { it in KEEPS }
    /** What [text] (the config file, null: none) asks for explicitly: (days, keep), each null when it says nothing usable. */
    fun of(text:String?):Pair<Int?,Int?> {
        val d=runCatching { JSONObject(text ?: return null to null).optJSONObject("db") }.getOrNull() ?: return null to null
        return validDays(d.opt("retireDays")) to validKeep(d.opt("requestKeepDays"))
    }
    fun apply(settings:SecureSettings,text:String?) {
        val (days,keep)=of(text)
        if(days==null && keep==null) return
        val s=settings.snapshot()
        if((days!=null && validDays(s.opt(DAYS_KEY))!=days) || (keep!=null && validKeep(s.opt(KEEP_KEY))!=keep))
            settings.update { o -> if(days!=null) o.put(DAYS_KEY,days);if(keep!=null) o.put(KEEP_KEY,keep);o }
    }
    /** The days in force (0: off). */
    fun days(s:JSONObject?):Int=validDays(s?.opt(DAYS_KEY)) ?: 0
    /** The request keep in force, in days. */
    fun keepDays(s:JSONObject?):Int=validKeep(s?.opt(KEEP_KEY)) ?: KEEP_DEFAULT
}
