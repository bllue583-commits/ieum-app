package kr.callbrief.pipeline

import android.content.Context
import kr.callbrief.SecureSettings
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** v5.5 K1 (design v5.5 2절): `app/version.json` signed with a key that has nothing to do with the mailbox token.
 *
 * CI (release-apk, its own `sign` job, environment `release-sign`) puts the envelope `app/version.signed.json` =
 * `{"payload": base64(version.json bytes), "sig": base64(DER ECDSA P-256/SHA-256 over those bytes), "key": first 8 hex of the
 * public key's SHA-256 (SPKI DER)}` next to version.json. The public key is pinned in the build (`ops/update-key.pub` →
 * [kr.callbrief.BuildConfig.IEUM_UPDATE_KEY]); an empty key = this whole object sleeps (nothing read, nothing counted).
 *
 * Observe (the default): [CallUpdate.check] reads version.json as before and then the envelope, and only counts
 * (`update.sig{ok, okCodes, bad, missing, stale, wouldBlock, readFail, lastCode, enforce}`): would the enforced path have
 * refused this ([wouldBlock], the shadow verdict), and did the envelope say the same as version.json ([stale] when not).
 *
 * Enforce ([enforced]): the check reads only the envelope and uses its payload; a wrong, missing or foreign envelope is a
 * check error (`update.error` SIG_*), and nothing unsigned is installed ([CallUpdate.verified] wants the "signed" mark).
 * The switch only turns on: `update.enforce: true` in the mailbox's app/config.json ([onConfig]) is taken once this build
 * has read a good envelope ([OK] ≥ 1), and is then kept in two places (a file in the app's own folder and the sealed
 * settings; either one is enough, so a settings store that cannot be read does not quietly undo it). Only a new build
 * (one without the key) turns it off. */
internal object UpdateSig {
    const val ENVELOPE="app/version.signed.json"
    /** Settings: the counts (JSON, numbers and one code). */
    const val KEY="updateSig"
    /** Settings: the switch, true once on. */
    const val ENFORCE="updateEnforce"
    /** The switch's second place: a file in noBackupFilesDir. */
    const val MARK_FILE="update-enforce"
    private const val MAX_ENVELOPE=64*1024

    /** Check error codes (`update.error`, [Verdict.code]). */
    enum class Verdict(val code:String) { OK("SIG_OK"), MISSING("SIG_MISSING"), FORM("SIG_FORM"), OTHER_KEY("SIG_KEY"), BAD("SIG_BAD") }
    /** An opened envelope: its verdict and, when [Verdict.OK], the signed bytes as text. */
    data class Opened(val verdict:Verdict,val payload:String?=null)
    /** Thrown by [readEnforced] for a refused envelope: its message is the code ([CallUpdate.checkErrorCode] keeps it). */
    class Refused(val verdict:Verdict):IllegalStateException(verdict.code)

    /** For tests: the public key (base64 SPKI) in place of the build's. */
    @Volatile internal var keyHook:(()->String)?=null
    private fun keyText()=keyHook?.invoke() ?: kr.callbrief.BuildConfig.IEUM_UPDATE_KEY
    /** The pinned key, or null (empty or not a P-256 key): asleep. */
    fun publicKey():PublicKey? = keyOf(keyText())
    fun keyOf(b64:String):PublicKey? = runCatching {
        val t=b64.trim();if(t.isEmpty()) return null
        val k=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(t)))
        (k as ECPublicKey).takeIf { it.params.curve.field.fieldSize==256 }
    }.getOrNull()
    fun keyed()=publicKey()!=null
    /** First 8 hex digits of the SHA-256 of the key's SPKI bytes (what CI writes as "key"). */
    fun fingerprint(k:PublicKey)=fingerprintOf(k.encoded)
    fun fingerprintOf(spki:ByteArray)=MessageDigest.getInstance("SHA-256").digest(spki).take(4).joinToString("") { "%02x".format(it) }
    /** The pinned key's fingerprint over the bytes the build carries (review 12/14 #3: not the provider's re-encoding of the
     * parsed key, which another provider may write differently), null while asleep. */
    fun pinnedFingerprint():String? = runCatching { if(!keyed()) null else fingerprintOf(Base64.getDecoder().decode(keyText().trim())) }.getOrNull()

    /** The pure check of one envelope text against [key]. Never throws. */
    fun open(text:String?,key:PublicKey,fp:String=fingerprint(key)):Opened {
        if(text==null) return Opened(Verdict.MISSING)
        if(text.length>MAX_ENVELOPE) return Opened(Verdict.FORM)
        val o=runCatching { JSONObject(text) }.getOrNull() ?: return Opened(Verdict.FORM)
        val payload=runCatching { Base64.getDecoder().decode(o.getString("payload")) }.getOrNull() ?: return Opened(Verdict.FORM)
        val sig=runCatching { Base64.getDecoder().decode(o.getString("sig")) }.getOrNull() ?: return Opened(Verdict.FORM)
        if(o.optString("key")!=fp) return Opened(Verdict.OTHER_KEY)
        val good=runCatching { Signature.getInstance("SHA256withECDSA").run { initVerify(key);update(payload);verify(sig) } }.getOrDefault(false)
        if(!good) return Opened(Verdict.BAD)
        // The bytes CI signed are UTF-8 JSON; a payload that is not text is not a version.json.
        val s=runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(payload)).toString() }.getOrNull() ?: return Opened(Verdict.FORM)
        return Opened(Verdict.OK,s)
    }

    /** Reads the envelope from [store]: null when it is not there (404); a network or other read error is thrown. */
    private fun fetch(store:CallInboxStore):String? = try { store.get(ENVELOPE) }
        catch(e:Exception) { if(e.message=="INBOX_HTTP_404") null else throw e }

    /** The signed version.json the phone may use, read from [store]: that one only, or [Refused]. Counts it. */
    fun readEnforced(c:Context,store:CallInboxStore,key:PublicKey):String {
        val got=open(fetch(store),key,pinnedFingerprint() ?: fingerprint(key))
        count(c,got,versionText=null,enforcing=true)
        if(got.verdict!=Verdict.OK) throw Refused(got.verdict)
        return got.payload!!
    }

    /** Observe: after version.json was read as [versionText]. Counts what the enforced path would have done. Returns the signed
     * version.json when the envelope is good (whether or not it says the same), else null. Never throws. */
    fun observe(c:Context,store:CallInboxStore,versionText:String):String? = runCatching {
        val key=publicKey() ?: return null
        val text=try { fetch(store) } catch(e:Exception) { bumpOnly(c,"readFail");return null }
        val got=open(text,key,pinnedFingerprint() ?: fingerprint(key))
        count(c,got,versionText,enforcing=false)
        got.payload
    }.getOrNull()

    /** versionCode of a version.json text, or null. */
    fun codeOf(text:String?)=runCatching { JSONObject(text!!).getInt("versionCode") }.getOrNull()
    /** sha256 of a version.json text (lower case), or null. */
    fun shaOf(text:String?)=runCatching { JSONObject(text!!).getString("sha256").lowercase().takeIf { it.isNotEmpty() } }.getOrNull()

    private fun settings(c:Context)=SecureSettings(CallPipelineStartup.storage(c))
    /** The counts belong to one key: a build with another key ([fingerprint] ≠ okKey) starts from nothing, so "ok ≥ 1" and
     * okCodes always mean this build's key. */
    private fun counts(s:JSONObject):JSONObject {
        val o=runCatching { JSONObject(s.optString(KEY,"{}")) }.getOrElse { JSONObject() }
        val fp=pinnedFingerprint() ?: return o
        return if(o.optString("okKey")==fp) o else JSONObject().put("okKey",fp)
    }
    private fun add(o:JSONObject,k:String)=o.put(k,o.optLong(k,0)+1)
    private fun bumpOnly(c:Context,k:String) { runCatching { settings(c).update { s -> s.put(KEY,add(counts(s),k).toString()) } } }

    /** Pure: the counts after one read ([versionText] null under enforce). */
    internal fun counted(before:JSONObject,got:Opened,versionText:String?,enforcing:Boolean,own:Int=kr.callbrief.BuildConfig.VERSION_CODE):JSONObject {
        val o=JSONObject(before.toString())
        when(got.verdict) {
            Verdict.OK -> {
                add(o,"ok")
                // okCodes: signed releases after this build, each once, only going up (review 12/14 #1: not this build's own
                // envelope, not an old envelope put back).
                val code=codeOf(got.payload)
                if(code!=null && code>own && code>o.optInt("okLast",0)) { add(o,"okCodes");o.put("okLast",code) }
                if(versionText!=null && got.payload!=versionText) {
                    add(o,"stale")
                    // #2: a good envelope for an older build than version.json names: enforced, the phone would quietly
                    // stay where it is and miss the update.
                    val shown=codeOf(versionText)
                    if(!enforcing && (code==null || (shown!=null && code<shown))) add(o,"wouldBlock")
                }
            }
            Verdict.MISSING -> add(o,"missing")
            else -> add(o,"bad")
        }
        if(!enforcing && got.verdict!=Verdict.OK) add(o,"wouldBlock")
        o.put("lastCode",got.verdict.code)
        return o
    }
    private fun count(c:Context,got:Opened,versionText:String?,enforcing:Boolean) {
        runCatching { settings(c).update { s -> s.put(KEY,counted(counts(s),got,versionText,enforcing).toString()) } }
    }

    // ---- the switch ----
    private fun markFile(c:Context)=File(c.applicationContext.noBackupFilesDir,MARK_FILE)
    /** On when the key is there and either place says so. */
    fun enforced(c:Context):Boolean {
        if(!keyed()) return false
        if(markFile(c).isFile) return true
        return runCatching { settings(c).snapshot().optBoolean(ENFORCE,false) }.getOrDefault(false)
    }
    /** Pure: the config file asks for enforce. */
    fun wantsEnforce(text:String?):Boolean = runCatching { JSONObject(text ?: return false).optJSONObject("update")?.optBoolean("enforce",false)==true }.getOrDefault(false)
    /** The hourly read of app/config.json ([kr.callbrief.pipeline.bench.Bench.onHeartbeat], [text] null = no file). Turns
     * enforce on when asked and this build has read a good envelope; once on, it puts back whichever place is missing.
     * Never turns it off. */
    fun onConfig(c:Context,settings:SecureSettings,text:String?) {
        if(!keyed()) return
        val fileOn=markFile(c).isFile
        val snap=runCatching { settings.snapshot() }.getOrNull()
        val setOn=snap?.optBoolean(ENFORCE,false)==true
        if(fileOn || setOn) { // already on: both places again
            if(!fileOn) runCatching { markFile(c).apply { parentFile?.mkdirs() }.writeText("1") }
            if(!setOn && snap!=null) runCatching { settings.update { it.put(ENFORCE,true) } }
            return
        }
        if(!wantsEnforce(text) || snap==null) return
        if(counts(snap).optLong("ok",0)<1) { runCatching { settings.update { s -> s.put(KEY,add(counts(s),"enforceWait").toString()) } };return }
        // The file first: if the settings write fails, the switch still holds.
        runCatching { markFile(c).apply { parentFile?.mkdirs() }.writeText("1") }
        runCatching { settings.update { s -> s.put(ENFORCE,true);s.put(KEY,counts(s).put("enforceAtMs",System.currentTimeMillis()).toString()) } }
        CallUpdate.dropUnsigned(c)
    }

    /** The heartbeat's `update.sig` (null while the build has no key). */
    fun heartbeat(c:Context,s:JSONObject):JSONObject? {
        if(!keyed()) return null
        val o=counts(s)
        val out=JSONObject()
        for(k in listOf("ok","okCodes","bad","missing","stale","wouldBlock","readFail","enforceWait")) out.put(k,o.optLong(k,0))
        out.put("lastCode",o.optString("lastCode").takeIf { it.matches(Regex("SIG_[A-Z_]{1,12}")) } ?: JSONObject.NULL)
        out.put("enforce",markFile(c).isFile || s.optBoolean(ENFORCE,false))
        out.put("enforceAtMs",o.optLong("enforceAtMs",0).takeIf { it>0 } ?: JSONObject.NULL)
        return out
    }
}
