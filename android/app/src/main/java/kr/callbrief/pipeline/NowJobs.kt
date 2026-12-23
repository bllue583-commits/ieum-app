package kr.callbrief.pipeline

import kr.callbrief.SecureSettings
import org.json.JSONObject

/** v6.5 (design v6.1-v6.5, 바로 도는 일은 안 만들기): a job that ends the same day by passing it on, going or calling ("지금 갈게요",
 * "바로 보내 드릴게요") is no check item to keep. The analysis marks it (`nature` "now") and [sure] looks once more. Goes out
 * counting: such an item is made as before and only marked in the call's `applied`, and [AutoClose.replay] counts how many came
 * up again ([AutoClose.SKIP]). v6.8: they are never left out; the rule "now" of `tasks.rules` hides them the night after instead
 * ([AutoHide]), so one that is spoken of again shows. An "on" stored by an earlier build reads as "count". */
internal object NowJobs {
    /** Settings: `tasks.skipNow` of app/config.json. */
    const val SWITCH="tasksSkipNow"
    const val OFF="off";const val COUNT="count"
    private fun valid(v:Any?)=(v as? String)?.takeIf { it==OFF || it==COUNT }
    /** Only an explicit allowed value changes what is stored. */
    fun apply(settings:SecureSettings,text:String?) {
        val want=valid(runCatching { JSONObject(text ?: return).optJSONObject("tasks")?.opt("skipNow") }.getOrNull()) ?: return
        if(valid(settings.snapshot().opt(SWITCH))!=want) settings.update { it.put(SWITCH,want) }
    }
    fun mode(s:JSONObject?):String=valid(s?.opt(SWITCH)) ?: COUNT

    private val WAIT=listOf("회신","답변","답장","확답","기다")
    /** Another day, and work that takes more than a call: never "now". */
    private val LATER=listOf("내일","모레","글피","요일","다음 주","다음주","누수","보수","설치","레미콘","공문","이체","톤","루베")
    /** The phone's own look at an item the analysis called "now": a new one, promised for sure, no time agreed ([timeGiven]: the answer
     * had one) or said ([DueTime.read]), no date after the call's day, no money, amount, safety or contract word ([AutoClose.guarded],
     * also with the numbers in digits), no answer waited for and none of [LATER]. What cannot be told is later. */
    fun sure(t:ClaudeCallAnalysis.Task,timeGiven:Boolean,callDay:java.time.LocalDate?):Boolean =
        t.now && t.op=="create" && !t.tentative && !timeGiven && callDay!=null && (t.due==null || t.due==callDay.toString()) &&
            (t.title+"\n"+t.quote).let { x -> !AutoClose.guarded(x) && !AutoClose.guarded(NumberGuard.normalize(x)) && DueTime.read(x).isEmpty() && (WAIT+LATER).none { it in x } }
}
