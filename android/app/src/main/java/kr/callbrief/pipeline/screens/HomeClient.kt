package kr.callbrief.pipeline

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.LinearLayout
import kr.callbrief.pipeline.report.ClientDraft

/** v7.1: today's draft for the client's meeting on home, between today's story and "먼저 볼 체크할 일", with [복사]. Only on the
 * day of the meeting ([ClientDraft.today]); the same words as the KakaoTalk text. */
internal object HomeClient {
    const val TAG="home_client"
    const val COPY="복사";const val COPIED="복사했어요"
    const val NOTE="통화에서 모은 초안이에요. 틀릴 수 있어요. ${ClientDraft.LEFT_OUT}. 이미 말씀하신 것은 빼고 쓰세요"
    fun title(d:ClientDraft.Draft)=if(d.at.isEmpty()) "발주처 회의에서 말씀드릴 것" else "발주처 회의 ${d.at} 말씀드릴 것"

    fun add(a:MainActivity,body:LinearLayout,d:ClientDraft.Draft) {
        body.addView(CallUi.section(a,title(d)).apply { tag=TAG+"_head" })
        body.addView(CallUi.flat(a).apply { tag=TAG
            addView(CallUi.meta(a,NOTE).apply { tag=TAG+"_note" })
            d.numbered.forEach { addView(CallUi.text(a,it,CallUi.BODY).apply { tag=TAG+"_line";setPadding(0,CallUi.dp(a,10),0,0) }) }
            addView(CallUi.linkButton(a,COPY) {}.also { b ->
                b.tag=TAG+"_copy"
                CallUi.onTap(b) {
                    val ok=runCatching { (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("",d.numbered.joinToString("\n"))) }.isSuccess
                    if(ok) { b.text=COPIED;UseStats.add(UseStats.CLIENT_COPY) }
                }
            },LinearLayout.LayoutParams(-2,-2).apply { marginStart=-CallUi.dp(a,10) })
        })
    }
}
