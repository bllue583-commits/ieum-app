package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.SecureSettings
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate

/** v6.9 (design v6.6~v7.0 section 7): the app's morning notice makes a sound only when it has something to say. `morning.mode` of
 * app/config.json: [OLD] (as v6.8, the default) or [NEW]: 07:00 unless the hour was picked by hand; a sound only on a working day
 * with an agreed time today or an item made since yesterday ([CallDigestText.morningNew]), else the same notice without one; and
 * no evening report once two weeks of [NotifLedger] saw it opened fewer than [EVENING_TAPS] times ([eveningRests]). */
internal object MorningMode {
    const val SWITCH="morningMode"
    const val OLD="old";const val NEW="new"
    const val HOUR_OLD=6;const val HOUR_NEW=7
    const val EVENING_DAYS=14L;const val EVENING_TAPS=3L
    private fun valid(v:Any?)=(v as? String)?.takeIf { it==OLD || it==NEW }
    fun isNew(s:JSONObject?):Boolean=valid(s?.opt(SWITCH))==NEW

    /** From the heartbeat's read of app/config.json: only an explicit allowed value changes what is stored. The morning work is
     * queued again when its hour changes with it. */
    fun apply(context:Context,settings:SecureSettings,text:String?,requeue:(Context)->Unit={ CallDigestSchedule.rescheduleMorning(it) }) {
        val want=valid(runCatching { JSONObject(text ?: return).optJSONObject("morning")?.opt("mode") }.getOrNull()) ?: return
        val s=settings.snapshot()
        if((valid(s.opt(SWITCH)) ?: OLD)==want) return
        val before=hour(s)
        settings.update { it.put(SWITCH,want) }
        if(hour(settings.snapshot())!=before) requeue(context)
    }
    /** The hour of the morning notice: the one picked by hand, else the mode's own. */
    fun hour(s:JSONObject?):Int { val own=if(isNew(s)) HOUR_NEW else HOUR_OLD;return s?.optInt(PipelineSettingsKeys.MORNING_HOUR,own) ?: own }
    /** [NEW], the day the hour moved from 6 to 7: this morning's notice went out already. */
    fun toldThisMorning(s:JSONObject,now:Long):Boolean {
        val last=s.optLong(PipelineSettingsKeys.LAST_DIGEST_MS,0);if(!isNew(s) || last<=0) return false
        val at=Instant.ofEpochMilli(last).atZone(CallRecordStore.KST)
        return at.toLocalDate()==CallRecordStore.kstDay(now) && at.hour<12
    }
    /** Monday to Friday, no holiday (known up to the last year of [ClaudeCallAnalyzer.HOLIDAYS]). */
    fun workday(d:LocalDate)=d.dayOfWeek!=DayOfWeek.SATURDAY && d.dayOfWeek!=DayOfWeek.SUNDAY && d !in ClaudeCallAnalyzer.HOLIDAYS
    /** [NEW]: the evening report is not posted: the ledger holds all of the [EVENING_DAYS] days before today and the report was opened
     * fewer than [EVENING_TAPS] times in them. Its work still runs (repair, self-check). Once resting it is opened no more, so it
     * rests until the mode goes back. */
    fun eveningRests(s:JSONObject,now:Long):Boolean {
        if(!isNew(s)) return false
        val today=CallRecordStore.kstDay(now);val days=NotifLedger.read(s).optJSONObject("days") ?: return false
        if(days.keys().asSequence().none { it<=today.minusDays(EVENING_DAYS).toString() }) return false
        return (NotifLedger.sums(s,today.minusDays(1),EVENING_DAYS)[NotifLedger.EVENING]?.get(NotifLedger.TAP) ?: 0L)<EVENING_TAPS
    }
    /** Heartbeat `morning{mode, hour, eveningRests}`. */
    fun heartbeat(s:JSONObject,now:Long):JSONObject=JSONObject().put("mode",if(isNew(s)) NEW else OLD).put("hour",hour(s)).put("eveningRests",eveningRests(s,now))
}
