package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.DbFormat
import kr.callbrief.DbLimit
import kr.callbrief.DbRetire
import kr.callbrief.SecureSettings
import kr.callbrief.pipeline.report.ClientDraft
import kr.callbrief.pipeline.report.KakaoReport
import kr.callbrief.pipeline.report.SiteConfig

/** The one way in for the mailbox's app/config.json (v6.1; before, inside the engine bench). Read once after every heartbeat; each
 * switch keeps its value in settings, so what a read changed is in the next heartbeat. */
internal object RemoteConfig {
    const val PATH="app/config.json"
    /** Called by the heartbeat ([PhoneStatus.publish]) once it is sent, or failed. No file, a network error or a file that is
     * no JSON object leaves every switch as it is; a file without a block means what each switch says of it below. Never throws; one switch that
     * fails does not keep the others from being read. */
    fun onHeartbeat(app:Context,store:CallInboxStore) { runCatching {
        val settings=SecureSettings(app)
        val text=runCatching { store.get(PATH).also { org.json.JSONObject(it) } }.getOrNull()
        // Without a readable file only this runs: enforce, once on, puts back whichever of its two places is missing.
        if(text==null) { UpdateSig.onConfig(app,settings,null);return }
        // power.*: the day's battery budget (v4.3), its share and the night's minutes.
        runCatching { PowerConfig.apply(settings,text) }
        // db.format (v5.2), db.limitMiB (v5.8), db.retireDays and db.requestKeepDays (v5.6): the sealed store.
        runCatching { DbFormat.apply(settings,text) }
        runCatching { DbLimit.apply(settings,text) }
        runCatching { DbRetire.apply(settings,text) }
        // tasks.autoClose (v5.9: the count), then tasks.rules, quietDays, pastDays (v6.0: what is hidden).
        runCatching { AutoClose.apply(settings,text) }
        runCatching { AutoHide.apply(app,settings,text) }
        // tasks.skipNow (v6.5): jobs that end the same day.
        runCatching { NowJobs.apply(settings,text) }
        // remind.mode, leadMin (v6.4): the line before an agreed time.
        runCatching { Remind.apply(settings,text) }
        // morning.mode (v6.9): a sound only when there is something to say.
        runCatching { MorningMode.apply(app,settings,text) }
        // kakao.webMax (v4.4): the web view's fragment cap; kakao.client (v7.1): the draft for the client's meeting.
        runCatching { KakaoConfig.apply(settings,text) }
        // site (v4.5): the site of the forecast (no phone location).
        runCatching { SiteConfig.apply(settings,text) }
        // update.enforce (v5.5): on only; a missing file or false never turns it off.
        runCatching { UpdateSig.onConfig(app,settings,text) }
    } }
}

/** v4.3 r24-3 (DESIGN_V8 6-4): `power.budgetMin` (v4.6 r27-1: and `power.budgetPct`, 3..15; v5.0 r31-1: and `power.nightMin`, 0..180) of the mailbox's app/config.json, read at every
 * heartbeat ([RemoteConfig.onHeartbeat]). A whole number 10..60 is kept in settings and put in force; no `power` block or
 * a value out of range (5, 100, "40") means the default (the stored value goes). No file, a network error or an unreadable
 * file never reach here (the last value stays). */
internal object PowerConfig {
    /** The budget [text] (the config file, null: none) asks for, null for the default. */
    fun budgetOf(text:String?):Int? = runCatching { org.json.JSONObject(text ?: return null).optJSONObject("power")?.opt("budgetMin") }.getOrNull()
        ?.let { TranscriptionPower.validBudget(it) }
    /** v4.6 r27-1: the battery share (%) [text] asks for (`power.budgetPct`, 3..15), null for the default. */
    fun budgetPctOf(text:String?):Int? = runCatching { org.json.JSONObject(text ?: return null).optJSONObject("power")?.opt("budgetPct") }.getOrNull()
        ?.let { TranscriptionPower.validBudgetPct(it) }
    /** v5.0 r31-1 (DESIGN_V8 11-2): the night's minutes [text] asks for (`power.nightMin`, 0..180, 0 = off), null for the default. */
    fun nightMinOf(text:String?):Int? = runCatching { org.json.JSONObject(text ?: return null).optJSONObject("power")?.opt("nightMin") }.getOrNull()
        ?.let { TranscriptionPower.validNightMin(it) }
    fun apply(settings:SecureSettings,text:String?) {
        keep(settings,PipelineSettingsKeys.POWER_BUDGET_MIN,budgetOf(text)) { TranscriptionPower.validBudget(it) }
        keep(settings,PipelineSettingsKeys.POWER_BUDGET_PCT,budgetPctOf(text)) { TranscriptionPower.validBudgetPct(it) }
        keep(settings,PipelineSettingsKeys.POWER_NIGHT_MIN,nightMinOf(text)) { TranscriptionPower.validNightMin(it) }
        TranscriptionPower.load(settings.snapshot())
    }
    private fun keep(settings:SecureSettings,key:String,want:Int?,valid:(Any?)->Int?) {
        val snap=settings.snapshot()
        val stored=valid(snap.opt(key))
        if(want!=stored || (want==null && snap.has(key))) settings.update { if(want==null) it.remove(key) else it.put(key,want) }
    }
}

/** v4.4 r25 review: `kakao.webMax` of the mailbox's app/config.json, read like [PowerConfig]: a whole number 1000..6000 is kept
 * in settings ([KakaoReport.WEB_MAX_KEY]); no `kakao` block or a value out of range means
 * the default (the stored value goes). */
internal object KakaoConfig {
    fun webMaxOf(text:String?):Int? = runCatching { org.json.JSONObject(text ?: return null).optJSONObject("kakao")?.opt("webMax") }.getOrNull()
        ?.let { KakaoReport.validWebMax(it) }
    fun clientOf(text:String?):String? = runCatching { org.json.JSONObject(text ?: return null).optJSONObject("kakao")?.opt("client") }.getOrNull()
        .let { ClientDraft.valid(it) }
    fun apply(settings:SecureSettings,text:String?) {
        val want=webMaxOf(text)
        val key=KakaoReport.WEB_MAX_KEY
        val snap=settings.snapshot()
        val stored=KakaoReport.validWebMax(snap.opt(key))
        if(want!=stored || (want==null && snap.has(key))) settings.update { if(want==null) it.remove(key) else it.put(key,want) }
        // v7.1: `kakao.client` ("on", "guide", "off"); no such key, or anything else, is the default ([ClientDraft.DEFAULT]).
        val client=clientOf(text);val now=snap.opt(ClientDraft.SWITCH)
        if(client!=now) settings.update { if(client==null) it.remove(ClientDraft.SWITCH) else it.put(ClientDraft.SWITCH,client) }
    }
}
