package kr.callbrief.pipeline

import android.os.Looper
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** v5.5 K1 (design v5.5 2절 K1-시험): the signed version.json. A fake mailbox through [CallInboxStore] like
 * [UpdateAutoInstallTest]; a test key in place of the build's ([UpdateSig.keyHook]).
 * Checks: {good, wrong signature, no envelope, other payload, other key} × {observe, enforce}; the switch (kept when the config
 * drops it, not on before a good envelope, held by its file when the settings cannot be read, both places put back); the
 * install (a kept file without the mark is dropped when enforce locks and is not installed, BlockRetry's unchecked retry
 * included; a kept file for the same build with another sha is got again). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class UpdateSigTest:ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val next=kr.callbrief.BuildConfig.VERSION_CODE+1
    private val apk=ByteArray(40_000) { (it%241).toByte() }
    private val sha=java.security.MessageDigest.getInstance("SHA-256").digest(apk).joinToString(""){"%02x".format(it)}
    private fun ec():KeyPair=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pair=ec()
    private val other=ec()
    private fun b64(b:ByteArray)=Base64.getEncoder().encodeToString(b)
    private fun s():JSONObject=SecureSettings(app).snapshot()
    private fun sig():JSONObject=JSONObject(s().optString(UpdateSig.KEY,"{}"))
    private fun versionJson(code:Int=next,sha256:String=sha)=JSONObject().put("versionCode",code).put("versionName","v5.6").put("apk","releases/assets/1")
        .put("sha256",sha256).put("notes","새 버전이에요").put("size",apk.size).toString()
    private fun envelope(payload:String,signer:KeyPair=pair,keyOf:KeyPair=signer,tamper:Boolean=false):String {
        val bytes=payload.toByteArray()
        val s=Signature.getInstance("SHA256withECDSA").run { initSign(signer.private);update(bytes);sign() }
        val shown=if(tamper) versionJson(code=next+5).toByteArray() else bytes
        return JSONObject().put("payload",b64(shown)).put("sig",b64(s)).put("key",UpdateSig.fingerprint(keyOf.public)).toString()
    }

    /** [env] null = no envelope (404). */
    private inner class Store(val version:String=versionJson(),val env:String?=envelope(versionJson()),var apkBytes:ByteArray=apk,val envError:Exception?=null):CallInboxStore {
        var downloads=0;val reads=mutableListOf<String>()
        override fun put(path:String,json:String) {}
        override fun list(dir:String)=emptyList<Pair<String,String>>()
        override fun delete(path:String,sha:String) {}
        override fun get(path:String):String { reads+=path;return when(path) {
            "app/version.json" -> version
            UpdateSig.ENVELOPE -> { envError?.let { throw it };env ?: throw ClaudeCallException("INBOX_HTTP_404") }
            else -> throw ClaudeCallException("INBOX_HTTP_404") } }
        override fun download(path:String,to:File,progress:(Long,Long)->Unit) { downloads++;to.writeBytes(apkBytes);progress(apkBytes.size.toLong(),apkBytes.size.toLong()) }
    }

    @Before fun setUp() {
        UpdateSig.keyHook={ b64(pair.public.encoded) }
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        // Downloads only: no background session in these tests (that path is UpdateAutoInstallTest's).
        SecureSettings(app).update { it.put(PipelineSettingsKeys.AUTO_INSTALL,false) }
    }
    @After fun tearDown() { UpdateSig.keyHook=null;File(app.noBackupFilesDir,UpdateSig.MARK_FILE).delete() }
    private fun enforceNow() { File(app.noBackupFilesDir,UpdateSig.MARK_FILE).writeText("1");SecureSettings(app).update { it.put(UpdateSig.ENFORCE,true) } }
    private fun errorCode()=s().optString(PipelineSettingsKeys.UPDATE_ERROR_CODE)

    // ---- observe: the check goes on as before, the envelope is only counted ----
    @Test fun observeGood() {
        val st=Store();assertTrue(CallUpdate.check(app,st));assertEquals(1,st.downloads)
        val o=sig();assertEquals(1L,o.optLong("ok"));assertEquals(1L,o.optLong("okCodes"));assertEquals(0L,o.optLong("wouldBlock"));assertEquals(0L,o.optLong("stale"))
        assertEquals("SIG_OK",o.optString("lastCode"));assertTrue("the kept file is marked",CallUpdate.signedMark(app))
        // Every check adds to ok; okCodes only for another build number.
        CallUpdate.check(app,Store());assertEquals(2L,sig().optLong("ok"));assertEquals(1L,sig().optLong("okCodes"))
    }
    @Test fun observeWrongSignature() {
        val st=Store(env=envelope(versionJson(),tamper=true));assertTrue(CallUpdate.check(app,st));assertEquals(1,st.downloads)
        val o=sig();assertEquals(1L,o.optLong("bad"));assertEquals(1L,o.optLong("wouldBlock"));assertEquals(0L,o.optLong("ok"))
        assertEquals("SIG_BAD",o.optString("lastCode"));assertFalse(CallUpdate.signedMark(app));assertEquals("",errorCode())
    }
    @Test fun observeNoEnvelope() {
        val st=Store(env=null);assertTrue(CallUpdate.check(app,st));assertEquals(1,st.downloads)
        val o=sig();assertEquals(1L,o.optLong("missing"));assertEquals(1L,o.optLong("wouldBlock"));assertEquals("SIG_MISSING",o.optString("lastCode"))
    }
    @Test fun observeOtherPayloadIsStale() {
        // CI wrote version.json and not yet its envelope: the envelope still vouches for the build before.
        val older=versionJson(code=next-1,sha256="0".repeat(64))
        val st=Store(env=envelope(older));assertTrue(CallUpdate.check(app,st));assertEquals(1,st.downloads)
        val o=sig();assertEquals(1L,o.optLong("ok"));assertEquals(1L,o.optLong("stale"))
        assertEquals("enforced, the phone would have stayed on the older build",1L,o.optLong("wouldBlock"));assertEquals(0L,o.optLong("okCodes"))
        assertFalse("a stale envelope does not vouch for this file",CallUpdate.signedMark(app))
    }
    @Test fun observeOtherKey() {
        val st=Store(env=envelope(versionJson(),signer=other));assertTrue(CallUpdate.check(app,st))
        val o=sig();assertEquals(1L,o.optLong("bad"));assertEquals("SIG_KEY",o.optString("lastCode"));assertEquals(1L,o.optLong("wouldBlock"))
        // Signed by another key but labelled with ours: still bad.
        CallUpdate.check(app,Store(env=envelope(versionJson(),signer=other,keyOf=pair)));assertEquals("SIG_BAD",sig().optString("lastCode"));assertEquals(2L,sig().optLong("bad"))
    }
    @Test fun noKeyIsAsleep() {
        UpdateSig.keyHook={ "" }
        val st=Store(env=null);assertTrue(CallUpdate.check(app,st))
        assertEquals(listOf("app/version.json"),st.reads);assertFalse(s().has(UpdateSig.KEY))
        enforceNow();assertFalse("no key: never enforced",UpdateSig.enforced(app))
        assertNull(UpdateSig.heartbeat(app,s()))
    }

    // ---- enforce: only the envelope ----
    @Test fun enforceGood() {
        enforceNow()
        val st=Store(version="not read");assertTrue(CallUpdate.check(app,st));assertEquals(1,st.downloads)
        assertFalse("version.json is not read",st.reads.contains("app/version.json"))
        assertTrue(CallUpdate.signedMark(app));assertTrue(CallUpdate.verified(app))
        assertEquals(0L,sig().optLong("wouldBlock"));assertEquals(1L,sig().optLong("ok"))
    }
    @Test fun enforceWrongSignature() {
        enforceNow()
        val st=Store(env=envelope(versionJson(),tamper=true))
        assertThrows(Exception::class.java) { CallUpdate.check(app,st) }
        assertEquals(0,st.downloads);assertEquals("SIG_BAD",errorCode());assertEquals(0L,sig().optLong("wouldBlock"))
    }
    @Test fun enforceNoEnvelope() {
        enforceNow()
        val st=Store(env=null);assertThrows(Exception::class.java) { CallUpdate.check(app,st) }
        assertEquals(0,st.downloads);assertEquals("SIG_MISSING",errorCode())
    }
    @Test fun enforceOtherPayloadUsesTheSignedOne() {
        enforceNow()
        // version.json names a newer build the envelope does not vouch for: the signed one (this build) wins, nothing is got.
        val st=Store(env=envelope(versionJson(code=kr.callbrief.BuildConfig.VERSION_CODE)))
        assertFalse(CallUpdate.check(app,st));assertEquals(0,st.downloads);assertNull(CallUpdate.ready(app))
    }
    @Test fun enforceOtherKey() {
        enforceNow()
        val st=Store(env=envelope(versionJson(),signer=other));assertThrows(Exception::class.java) { CallUpdate.check(app,st) }
        assertEquals(0,st.downloads);assertEquals("SIG_KEY",errorCode())
    }

    // ---- the switch ----
    private val on="""{"update":{"enforce":true}}"""
    @Test fun switchWaitsForAGoodEnvelope() {
        UpdateSig.onConfig(app,SecureSettings(app),on)
        assertFalse(UpdateSig.enforced(app));assertEquals(1L,sig().optLong("enforceWait"))
        CallUpdate.check(app,Store(env=envelope(versionJson(),tamper=true)))
        UpdateSig.onConfig(app,SecureSettings(app),on);assertFalse("bad envelopes do not count",UpdateSig.enforced(app))
        CallUpdate.check(app,Store())
        UpdateSig.onConfig(app,SecureSettings(app),on);assertTrue(UpdateSig.enforced(app))
        assertTrue(File(app.noBackupFilesDir,UpdateSig.MARK_FILE).isFile);assertTrue(s().optBoolean(UpdateSig.ENFORCE))
        assertEquals(true,UpdateSig.heartbeat(app,s())!!.getBoolean("enforce"))
    }
    @Test fun countsOfAnotherKeyDoNotOpenTheSwitch() {
        CallUpdate.check(app,Store());assertEquals(1L,sig().optLong("ok"))
        UpdateSig.keyHook={ b64(other.public.encoded) } // a build with another key
        UpdateSig.onConfig(app,SecureSettings(app),on);assertFalse(UpdateSig.enforced(app))
        assertEquals(0L,UpdateSig.heartbeat(app,s())!!.getLong("ok"))
    }
    @Test fun turningOnDropsASessionWaitingForTheTap() {
        CallUpdate.check(app,Store(env=null))
        SecureSettings(app).update { it.put(PipelineSettingsKeys.AUTO_INSTALL,true) }
        assertTrue(CallUpdate.installInBackground(app));assertEquals(1,app.packageManager.packageInstaller.allSessions.size)
        SecureSettings(app).update { it.put(UpdateSig.KEY,JSONObject().put("ok",1).put("okKey",UpdateSig.fingerprint(pair.public)).toString()) }
        UpdateSig.onConfig(app,SecureSettings(app),on)
        assertTrue(UpdateSig.enforced(app));assertNull(CallUpdate.ready(app));assertFalse(CallUpdate.sessionInProgress(app))
    }
    @Test fun switchStaysOnWhenTheConfigDropsIt() {
        CallUpdate.check(app,Store());UpdateSig.onConfig(app,SecureSettings(app),on);assertTrue(UpdateSig.enforced(app))
        UpdateSig.onConfig(app,SecureSettings(app),"""{"update":{"enforce":false}}""");assertTrue(UpdateSig.enforced(app))
        UpdateSig.onConfig(app,SecureSettings(app),null);assertTrue(UpdateSig.enforced(app))
        UpdateSig.onConfig(app,SecureSettings(app),"{}");assertTrue(UpdateSig.enforced(app))
    }
    @Test fun switchHeldByItsFileWhenTheSettingsCannotBeRead() {
        CallUpdate.check(app,Store());UpdateSig.onConfig(app,SecureSettings(app),on)
        app.getSharedPreferences("private_settings",android.content.Context.MODE_PRIVATE).edit().putString("state","x:y").commit()
        assertThrows(Exception::class.java) { SecureSettings(app).snapshot() }
        assertTrue(UpdateSig.enforced(app))
        val st=Store(env=null);assertThrows(Exception::class.java) { CallUpdate.check(app,st) };assertEquals(0,st.downloads)
    }
    @Test fun switchPutsBackAMissingPlace() {
        CallUpdate.check(app,Store());UpdateSig.onConfig(app,SecureSettings(app),on)
        File(app.noBackupFilesDir,UpdateSig.MARK_FILE).delete();assertTrue("the settings alone",UpdateSig.enforced(app))
        UpdateSig.onConfig(app,SecureSettings(app),null);assertTrue(File(app.noBackupFilesDir,UpdateSig.MARK_FILE).isFile)
    }

    // ---- the install ----
    @Test fun anUnsignedKeptFileIsDroppedWhenEnforceLocks() {
        CallUpdate.check(app,Store(env=null));assertNotNull(CallUpdate.ready(app));assertFalse(CallUpdate.signedMark(app))
        SecureSettings(app).update { it.put(UpdateSig.KEY,JSONObject().put("ok",1).put("okKey",UpdateSig.fingerprint(pair.public)).toString()) }
        UpdateSig.onConfig(app,SecureSettings(app),on)
        assertTrue(UpdateSig.enforced(app));assertNull("dropped",CallUpdate.ready(app));assertFalse(CallUpdate.file(app).exists())
    }
    @Test fun anUnsignedKeptFileIsNotInstalledUnderEnforce() {
        CallUpdate.check(app,Store(env=null));assertTrue(CallUpdate.verified(app))
        enforceNow() // as if it came on some other way, the file still here
        assertFalse(CallUpdate.verified(app));assertEquals(CallUpdate.UNSIGNED,errorCode())
        assertFalse(CallUpdate.installInBackground(app));assertEquals(0,app.packageManager.packageInstaller.allSessions.size)
    }
    @Test fun theUncheckedRetryIsCheckedUnderEnforce() {
        CallUpdate.check(app,Store(env=null))
        enforceNow()
        assertEquals(0,CallUpdate.commitRetry(app,verify=false));assertEquals(0,app.packageManager.packageInstaller.allSessions.size)
    }
    @Test fun aKeptFileForTheSameBuildWithAnotherShaIsGotAgain() {
        val fake=ByteArray(40_000) { 7 };val fakeSha=java.security.MessageDigest.getInstance("SHA-256").digest(fake).joinToString(""){"%02x".format(it)}
        CallUpdate.check(app,Store(version=versionJson(sha256=fakeSha),env=null,apkBytes=fake))
        assertEquals(fakeSha,CallUpdate.ready(app)!!.sha256)
        enforceNow()
        val st=Store();assertTrue(CallUpdate.check(app,st));assertEquals("got the signed one",1,st.downloads)
        assertEquals(sha,CallUpdate.ready(app)!!.sha256);assertTrue(CallUpdate.signedMark(app));assertTrue(CallUpdate.verified(app))
    }
    @Test fun aSignedKeptFileStillInstallsUnderEnforce() {
        CallUpdate.check(app,Store())
        enforceNow()
        assertTrue(CallUpdate.verified(app))
        assertNotEquals(0,CallUpdate.commitRetry(app,verify=false))
        shadowOf(Looper.getMainLooper()).idle()
    }

    // ---- the same format as CI's signer (tools/derive_signing_key.py --sign, test seed of tools/release/test_check_envelope.py) ----
    @Test fun anEnvelopeSignedByTheCiToolOpens() {
        val pub="MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEzosl6JbyGMb20uVl6uXBu62/o0N/gPoClcoAcFzf5Fj4F2YkDPJZDpUTzcNaNTLKeWJ4fMN29MR90AXYFWlm9g=="
        val env="{\"payload\": \"eyJ2ZXJzaW9uQ29kZSI6IDEyMDAsICJ2ZXJzaW9uTmFtZSI6ICJ2NS42IiwgImFwayI6ICJyZWxlYXNlcy9hc3NldHMvMSIsICJzaGEyNTYiOiAiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYiIsICJzaXplIjogMywgIm5vdGVzIjogIuyDiCDrsoTsoITsnbTsl5DsmpQifQ==\", \"sig\": \"MEYCIQDSGg9U1qspADMvsGfzWN3JQoORFXxU21UMvYxPVq2JBwIhALrDu0bkijD+CWgQHVO4oXThDHxjaZM/MDyJvMyeD44x\", \"key\": \"d96a4a6a\"}"
        val o=UpdateSig.open(env,UpdateSig.keyOf(pub)!!)
        assertEquals(UpdateSig.Verdict.OK,o.verdict)
        assertEquals(1200,UpdateSig.codeOf(o.payload));assertEquals("ab".repeat(32),UpdateSig.shaOf(o.payload))
        assertEquals("새 버전이에요",JSONObject(o.payload!!).getString("notes"))
    }

    // ---- review 12/14 ----
    @Test fun theShippedKeyParsesWithItsFingerprint() {
        UpdateSig.keyHook=null
        assertTrue("ops/update-key.pub is in the build",UpdateSig.keyed());assertEquals("35f1f1ab",UpdateSig.pinnedFingerprint())
    }
    @Test fun aGarbageKeySleeps() {
        UpdateSig.keyHook={ "not-a-key" }
        val st=Store(env=null);assertTrue(CallUpdate.check(app,st));assertEquals(listOf("app/version.json"),st.reads)
        assertFalse(UpdateSig.keyed());assertNull(UpdateSig.pinnedFingerprint());assertFalse(s().has(UpdateSig.KEY))
    }
    @Test fun aFailedEnvelopeReadOnlyCountsUnderObserve() {
        for((i,e) in listOf<Exception>(java.io.IOException("reset"),ClaudeCallException("INBOX_HTTP_403")).withIndex()) {
            val st=Store(envError=e);assertTrue(CallUpdate.check(app,st));assertEquals(1,st.downloads)
            assertEquals(i+1L,sig().optLong("readFail"));assertEquals(0L,sig().optLong("wouldBlock"));assertEquals("",errorCode())
            CallUpdate.discard(app)
        }
    }
    @Test fun aBrokenEnvelopeDoesNotStopTheInstallUnderObserve() {
        val good=JSONObject(envelope(versionJson()))
        val broken=listOf("{not json",JSONObject().put("payload","x".repeat(70_000)).toString(),
            JSONObject(good.toString()).put("payload","%%%").toString(),JSONObject(good.toString()).put("sig","***").toString())
        for((i,env) in broken.withIndex()) {
            val st=Store(env=env);assertTrue(CallUpdate.check(app,st));assertEquals(1,st.downloads)
            assertEquals(i+1L,sig().optLong("bad"));assertEquals("SIG_FORM",sig().optString("lastCode"));assertEquals("",errorCode())
            CallUpdate.discard(app)
        }
    }
    @Test fun upToDateCountsButNotItsOwnBuild() {
        val own=versionJson(code=kr.callbrief.BuildConfig.VERSION_CODE)
        assertFalse(CallUpdate.check(app,Store(version=own,env=envelope(own))))
        val o=sig();assertEquals(1L,o.optLong("ok"));assertEquals(0L,o.optLong("okCodes"));assertEquals(0L,o.optLong("stale"));assertEquals(0L,o.optLong("wouldBlock"))
    }
    @Test fun okCodesOnlyGoUp() {
        fun ok(code:Int)=UpdateSig.Opened(UpdateSig.Verdict.OK,versionJson(code=code))
        var o=JSONObject()
        for(code in listOf(100,101,101,100,99,103,102)) o=UpdateSig.counted(o,ok(code),null,true,own=100)
        assertEquals("101 and 103: its own 100, a repeat and the old ones put back do not count",2L,o.optLong("okCodes"));assertEquals(103,o.optInt("okLast"))
        assertEquals(7L,o.optLong("ok"))
    }
}
