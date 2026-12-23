package kr.callbrief.pipeline

import android.content.Context
import android.util.Log
import androidx.work.WorkManager
import kr.callbrief.SecureSettings
import org.json.JSONObject
import java.io.File
import java.security.KeyStore

/** v6.1: what the removed parts (the engine bench, its samples, the golden screen, 확인 요청) left on the phone goes, once. Two of
 * these files can hold call sound in the clear. Called after every heartbeat; [DONE_KEY] is set when all of it is gone, so a step
 * that failed is tried again the next hour. */
internal object OldParts {
    const val DONE_KEY="oldPartsGone"
    private const val TAG="ieum.oldparts"
    val WORKS=listOf("ieum.bench","ieum.bench.samples","golden-measure","ieum.review.clips")
    val KEYS=listOf("benchConfig","benchState","samplesState","golden","reviewConfig","reviewState")
    const val REPEAT_CALLS="repeatCalls"
    /** Under noBackupFilesDir. */
    val FILES=listOf("bench-models","bench-samples-tmp","review-whole.wav","review-ledger.json","review-ledger.json.bad","review-ledger.json.tmp","golden")
    const val ALIAS="callbrief.golden.v1"

    /** Heartbeat `oldPartsGone` (v6.2): the clean-up ended and none of its files is there now (looked at again, since two of them
     * can hold call sound in the clear). */
    fun gone(app:Context,s:JSONObject):Boolean = s.optBoolean(DONE_KEY,false) && FILES.none { File(app.noBackupFilesDir,it).exists() }

    fun clean(app:Context,cancel:(String)->Unit={ WorkManager.getInstance(app).cancelUniqueWork(it) },dropKey:(String)->Unit=::deleteKey) {
        val settings=SecureSettings(app)
        val snap=runCatching { settings.snapshot() }.getOrNull() ?: return
        // v6.7: today's calls the call card no longer names (fingerprints of numbers and times).
        if(snap.has(REPEAT_CALLS)) runCatching { settings.update { it.remove(REPEAT_CALLS) } }
        if(snap.optBoolean(DONE_KEY,false)) return
        var ok=true
        fun step(name:String,f:()->Unit) { runCatching(f).onFailure { ok=false;Log.w(TAG,"$name: ${it.javaClass.simpleName}") } }
        // The works first: a worker of a class that is gone would only fail, but nothing may write these files again.
        WORKS.forEach { w -> step("work") { cancel(w) } }
        FILES.forEach { n -> step("file") { val f=File(app.noBackupFilesDir,n);check(!f.exists() || f.deleteRecursively()) } }
        step("key") { dropKey(ALIAS) }
        if(ok || KEYS.any(snap::has)) runCatching { settings.update { s -> KEYS.forEach { s.remove(it) };if(ok) s.put(DONE_KEY,true) } }
    }
    private fun deleteKey(alias:String) { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.let { if(it.containsAlias(alias)) it.deleteEntry(alias) } }
}
