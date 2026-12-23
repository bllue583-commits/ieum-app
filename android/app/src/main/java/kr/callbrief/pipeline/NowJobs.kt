package kr.callbrief.pipeline

import kr.callbrief.SecureSettings
import org.json.JSONObject

/** v6.5 (design v6.1-v6.5, 바로 도는 일은 안 만들기): a job that ends the same day by passing it on, going or calling ("지금 갈게요",
 * "바로 보내 드릴게요") is no check item to keep. The analysis marks it (`nature` "now") and [sure] looks once more. Goes out
 * counting: such an item is made as before and only marked in the call's `applied`, and [AutoClose.replay] counts how many came
 * up again ([AutoClose.SKIP]). "on" leaves them out. */
internal object NowJobs {
    /** Settings: `tasks.skipNow` of app/config.json. */
    const val SWITCH="tasksSkipNow"
    const val OFF="off";const val COUNT="count";const val ON="on"
    /** Why it was not made, in the call's `applied`. */
    const val REASON="now"
    private fun valid(v:Any?)=(v as? String)?.takeIf { it==OFF || it==COUNT || it==ON }
    /** Only an explicit allowed value changes what is stored. */
    fun apply(settings:SecureSettings,text:String?) {
        val want=valid(runCatching { JSONObject(text ?: return).optJSONObject("tasks")?.opt("skipNow") }.getOrNull()) ?: return
        if(valid(settings.snapshot().opt(SWITCH))!=want) settings.update { it.put(SWITCH,want) }
    }
    fun mode(s:JSONObject?):String=valid(s?.opt(SWITCH)) ?: COUNT

    private val WAIT=listOf("회신","답변","답장","확답","기다")
    /** The phone's own look at an item the analysis called "now": a new one, no time agreed ([timeGiven]: the answer had one), no
     * date after the call's day, no money, amount, safety or contract word ([AutoClose.guarded]) and no answer waited for. */
    fun sure(t:ClaudeCallAnalysis.Task,timeGiven:Boolean,callDay:java.time.LocalDate?):Boolean =
        t.now && t.op=="create" && !timeGiven && (t.due==null || t.due==callDay?.toString()) &&
            (t.title+"\n"+t.quote).let { x -> !AutoClose.guarded(x) && WAIT.none { it in x } }
}
