package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.callsummary.core.android.ProtectedDatabase
import kr.co.callsummary.vault.*
import kr.co.ieum.discovery.DiscoveryTypes.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

/** Actual protected SQL + host JCE audio vault + production native sink. Real Android/Keystore 0. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NativeAutomaticDiscoveryTest {
    private val now=Instant.parse("2026-10-12T02:00:00Z").toEpochMilli()
    private lateinit var context:Context
    private val io=Executors.newSingleThreadExecutor()
    private fun <T> worker(action:()->T):T=try{io.submit<T>{action()}.get(25,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw e.cause!!}
    private fun <T> long(action:()->T):T=try{io.submit<T>{action()}.get(180,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw e.cause!!}
    class Keys:VaultKeys {
        var key:SecretKey?=null;var decrypts=0;var onDecrypt:()->Unit={}
        override fun state(alias:String)=if(key==null)VaultKeys.State.MISSING else VaultKeys.State.AVAILABLE
        fun create(alias:String){check(key==null);key=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey()}
        override fun encrypt(alias:String)=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.ENCRYPT_MODE,checkNotNull(key))}
        override fun decrypt(alias:String,iv:ByteArray):Cipher{decrypts++;onDecrypt();return Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.DECRYPT_MODE,checkNotNull(key),GCMParameterSpec(128,iv))}}
    }
    private lateinit var keys:Keys
    /** Wall time moves with [elapsed]; a simulated reboot resets [elapsed] and moves [wallBase] forward. */
    private class Time:kr.co.ieum.discovery.DiscoveryTypes.Clock {var elapsed=0L;var boot="host_boot_1";var wallBase=1_000_000_000L
        override fun now()=Moment(boot,elapsed,wallBase+elapsed)
        fun reboot(id:String,gapMs:Long){wallBase+=elapsed+gapMs;elapsed=0;boot=id}}
    private class Source:SelectedRecordingSource {
        override val explicitlySyntheticScope=true
        override val rootUri="content://ieum.synthetic/tree/chosen"
        val docs=linkedMapOf<String,SourceDocument>();val bytes=hashMapOf<String,ByteArray>();var grant=true;var allowed=true;var excluded=false;var complete=true
        var opens=0;var stats=0;var checks=0;var onRead:()->Unit={};var onInventory:()->Unit={};val failOpens=mutableSetOf<String>();val revoked=mutableSetOf<String>()
        override fun checkSelected(){checks++;check(grant){"SELECTED_FOLDER_READ_GRANT_REQUIRED"}}
        override fun inventory():SourceInventory {onInventory();return SourceInventory(docs.values.toList(),docs.keys.toSet(),complete)}
        override fun stat(document:SourceDocument):SourceDocument {stats++;checkSelected();if(!bytes.containsKey(document.documentId))throw FileNotFoundException("SYNTHETIC_MISSING");return docs.getValue(document.documentId)}
        override fun excluded(document:SourceDocument)=excluded
        override fun checkReadable(document:SourceDocument){checkSelected();check(!excluded){"EXCLUDED_BEFORE_READ"};check(allowed && document.documentId !in revoked){"CONTACT_OR_IDENTITY_REVIEW_REQUIRED"}}
        override fun open(document:SourceDocument):InputStream {checkReadable(document);opens++;if(document.documentId in failOpens)throw IOException("SYNTHETIC_RETRY");return object:ByteArrayInputStream(bytes.getValue(document.documentId)){override fun read(b:ByteArray,o:Int,n:Int):Int{val count=super.read(b,o,n);onRead();return count}}}
        fun put(id:String="one",sample:Int=0,modified:Long=0,partial:Boolean=false,name:String="SYNTHETIC_FILENAME_CANARY.wav",samples:Int=4) {
            val b=ByteBuffer.allocate(44+2*samples).order(ByteOrder.LITTLE_ENDIAN).apply{put("RIFF".toByteArray());putInt(36+2*samples);put("WAVEfmt ".toByteArray());putInt(16);putShort(1);putShort(1);putInt(8000);putInt(16000);putShort(2);putShort(16);put("data".toByteArray());putInt(2*samples);repeat(samples){putShort(sample.toShort())}}.array()
            bytes[id]=b;docs[id]=SourceDocument(id,"$rootUri/document/$id",name,b.size.toLong(),"audio/wav",modified,partial)
        }
    }
    private val config=Config(10,10000,1000,25000000,2)
    @Before fun fresh(){context=RuntimeEnvironment.getApplication();context.getSharedPreferences(GeneralLocalStore.RESEAL_PREFS,Context.MODE_PRIVATE).edit().clear().commit();IeumApplication.shutdown();File(context.noBackupFilesDir,"protected-databases-v1").deleteRecursively();File(context.noBackupFilesDir,"local-recordings-v2").deleteRecursively();ShadowTextKeys.KEYS.clear();ShadowTextKeys.CREATES.set(0);ShadowTextKeys.deny=false;ShadowTextAtomicFile.failNext=false;keys=Keys()}
    @After fun done(){io.shutdown();assertTrue(io.awaitTermination(5,TimeUnit.SECONDS))}
    private fun store()=GeneralLocalStore(context,{c->
        val root=c.noBackupFilesDir.toPath().resolve("audio-vault-v2")
        GeneralLocalStore.VaultAccess(EncryptedAudioVault(root,keys,{p->FileChannel.open(p,StandardOpenOption.READ).use{it.force(true)}}),root,keys::create)
    },{now})
    private fun selected(source:Source)=Selection(GeneralLocalStore.OWNER+"_synthetic",source.rootUri,1)
    private fun session(s:GeneralLocalStore,source:Source,t:Time,fault:FaultHook=FaultHook {})=NativeDiscoverySession(s,source,selected(source),{JSONObject()},t,{now},true,config,fault)
    private fun rows(sql:String)=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use{it.requireProtectedPersistence();it.query(sql)}
    private fun only(s:GeneralLocalStore)=s.snapshot().getJSONObject(0)
    private fun ready(s:GeneralLocalStore,source:Source,t:Time,action:(NativeDiscoverySession)->Unit){session(s,source,t).use{it.cycle(1,1);t.elapsed+=10;it.cycle(1,1);action(it)}}
    @Test fun N01NormalSinkCreatesNativeEncryptedSourceAndUnknownTime()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){assertEquals(1L,only(s).getLong("source_version"));assertTrue(only(s).isNull("original_started_at"));assertTrue(only(s).isNull("person_id"));assertTrue(only(s).isNull("task_id"));assertEquals(1,rows("SELECT * FROM vault2_refs").size);assertEquals(1,rows("SELECT * FROM discovery_intake_requests").size)}}
        assertFalse(context.getDatabasePath(GeneralLocalStore.DATABASE).exists());assertTrue(ProtectedDatabase.file(context,GeneralLocalStore.DATABASE).isFile)
    }
    @Test fun N02ExcludedHasZeroOpensAndNoFreshMetadataRow()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000);excluded=true};ready(s,src,Time()){assertEquals(0,src.opens);assertEquals(0,s.snapshot().length());assertEquals(0,it.engine.rows().size);assertEquals(0,rows("SELECT * FROM discovery_documents").size)}}
    }
    @Test fun N03UnknownCounterpartyIsHeldBeforeRead()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000);allowed=false};ready(s,src,Time()){assertEquals(Status.HELD_UNCONFIRMED,it.engine.rows().single().status);assertEquals(0,src.opens);assertEquals(0,rows("SELECT * FROM receipts").size)}}
    }
    @Test fun N04PartialWaitThenCompleteIsImported()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000,partial=true)};val t=Time();session(s,src,t).use{it.cycle(1,1);t.elapsed+=20;it.cycle(1,1);assertEquals(0,src.opens);src.put(modified=now-300000);it.cycle(1,1);t.elapsed+=10;it.cycle(1,1);assertEquals(1,s.snapshot().length())}}
    }
    @Test fun N05BootstrapReusesExistingNativeRecordingAndVersion()=worker {
        val src=Source().apply{put(modified=now-300000)};var original=""
        store().use{s->s.initializeEmpty();val t=Time();session(s,src,t).use{it.cycle(1,1);t.elapsed+=10;it.cycle(1,1)};original=only(s).getString("file_id")}
        store().use{s->ready(s,src,Time()){assertEquals(original,only(s).getString("file_id"));assertEquals(1L,only(s).getLong("source_version"));assertEquals(1L,it.engine.rows().single().sourceVersion);assertEquals(1,rows("SELECT * FROM vault2_refs").size)}}
    }
    @Test fun N07SameHashDifferentDocumentsStaySeparateNativeRecordings()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000);put("two",modified=now-300000,name="SYNTHETIC_SECOND.wav")};val t=Time();session(s,src,t).use{it.cycle(2,2);t.elapsed+=10;it.cycle(2,2);assertEquals(2,s.snapshot().length());assertEquals(2,rows("SELECT * FROM vault2_refs").size)}}
    }
    @Test fun N08NativeReceiptAckLossThenRawMissingUsesZeroReopenAndDecrypt()=worker {
        val src=Source().apply{put(modified=now-300000)};val t=Time();var once=false
        store().use{s->s.initializeEmpty();session(s,src,t,FaultHook{if(it=="AFTER_NATIVE_RECEIPT_BEFORE_DISCOVERY_ACK"&&!once){once=true;throw Failure("SYNTHETIC_NATIVE_ACK_LOST")}}).use{n->n.cycle(1,1);t.elapsed+=10;n.cycle(1,1);assertTrue(once)}}
        src.bytes.clear();src.opens=0;src.stats=0;val decrypts=keys.decrypts
        store().use{s->session(s,src,t).use{assertEquals("RECEIPT_RECOVERED",it.engine.processNext());assertEquals(0,src.opens);assertEquals(0,src.stats);assertEquals(decrypts,keys.decrypts);assertEquals(1,s.snapshot().length());assertEquals(1,rows("SELECT * FROM receipts").size)}}
    }
    @Test fun N09RenameChangesNativeMetadataWithoutExtraContentVersion()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};val t=Time();session(s,src,t).use{n->n.cycle(1,1);t.elapsed+=10;n.cycle(1,1);src.put(modified=now-300000,name="SYNTHETIC_RENAMED_CANARY.wav");n.cycle(1,1);t.elapsed+=10;n.cycle(1,1);assertEquals("SYNTHETIC_RENAMED_CANARY.wav",only(s).getString("display_name"));assertEquals(1L,only(s).getLong("source_version"));assertEquals(1,rows("SELECT * FROM vault2_refs").size)}}
    }
    @Test fun N11LateGrantRevocationCannotCommitNativeReceipt()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000);onRead={grant=false}};ready(s,src,Time()){assertEquals(0,s.snapshot().length());assertEquals(0,rows("SELECT * FROM receipts").size)}}
    }
    @Test fun N12AllQueueMetadataAndReceiptPayloadAreAbsentFromDiskPlaintext()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){}}
        val canary="SYNTHETIC_FILENAME_CANARY".toByteArray();context.noBackupFilesDir.walkTopDown().filter{it.isFile}.forEach{f->val b=f.readBytes();assertFalse(f.name,(0..b.size-canary.size).any{i->canary.indices.all{j->b[i+j]==canary[j]}})}
        assertEquals(0,context.noBackupFilesDir.walkTopDown().count{it.name=="discovery.queue"})
    }
    @Test fun N13ReceiptRequestIsImmutable()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){}}
        try{rows("UPDATE discovery_intake_requests SET commit_payload='changed'");fail("immutable request") }catch(_:RuntimeException){}
        assertEquals(1,rows("SELECT * FROM receipts").size)
    }
    /** First run after consent creates the on-device vault key itself (no setup screen any more). */
    @Test fun N14VaultKeyIsCreatedOnFirstAcceptedRun()=worker {
        store().use{s->val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){assertNotNull(keys.key);assertEquals("READY",s.setupState())}}
    }
    @Test fun N15WithoutConsentNeverOpensPersonalData()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)}
            val general=object:SelectedRecordingSource by src {override val explicitlySyntheticScope=false;override val collectionAccepted=false}
            val t=Time();NativeDiscoverySession(s,general,selected(src),{JSONObject()},t,{now},false,config).use{n->
                n.cycle(1,1);t.elapsed+=20;val report=n.cycle(1,1);assertTrue(report.localOutcomes.contains("PERSONAL_DATA_COLLECTION_NOT_ACCEPTED"));assertEquals(0,src.opens);assertEquals(0,s.snapshot().length())}
        }
    }
    @Test fun N16IncompleteListingNeverRetiresUnseenLocalQueueRows()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};val t=Time();ready(s,src,t){n->src.docs.clear();src.complete=false;n.engine.scanPage();assertNotEquals(Status.MISSING_ALIAS,n.engine.rows().single().status);assertEquals(1,s.snapshot().length())}}
    }
    @Test fun N17SourceScopeChangeRejectsOldReceiptRecovery()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){n->
            val operations=rows("SELECT operation_id FROM discovery_intake_requests");val event=operations.single()["operation_id"].toString()
            try{s.recoverDiscoveryReceipt(Selection("other_owner",src.rootUri,1),event);fail("wrong owner scope")}catch(e:IllegalStateException){assertTrue(e.message.orEmpty().contains("SCOPE_MISMATCH"))}
        }}
    }
    @Test fun N19CancelledInventoryWritesNoProtectedDocumentCacheOrQueue()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)}
            session(s,src,Time()).use{n->src.onInventory={n.engine.cancelRun()};assertEquals(0,n.engine.scanPage());assertEquals(0,n.engine.rows().size);assertEquals(0,rows("SELECT name FROM sqlite_master WHERE type='table' AND name='discovery_documents'").size);assertEquals(0,src.opens)}
        }
    }
    @Test fun N20CancelledInventoryKeepsExistingStoredAliasAndHistory()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){n->
            src.docs.clear();src.opens=0;src.onInventory={n.engine.cancelRun()};assertEquals(0,n.engine.scanPage());assertEquals(Status.STORED,n.engine.rows().single().status);assertEquals(1L,only(s).getLong("source_version"));assertEquals(1,rows("SELECT * FROM discovery_documents").size);assertEquals(0,src.opens)
        }}
    }
    @Test fun N21PartialFirstCompleteFinalPageSurvivesProtectedQueueReopen()=worker {
        val src=Source().apply{put(modified=now-300000)};val t=Time()
        store().use{s->s.initializeEmpty();ready(s,src,t){}}
        src.docs.clear();src.put("a",modified=now-300000);src.put("z",modified=now-300000);var pages=0;src.onInventory={src.complete=++pages>1};src.opens=0
        val paged=Config(10,10000,1000,25000000,1)
        repeat(2){store().use{s->NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,paged).use{n->assertEquals(1,n.engine.scanPage())}}}
        store().use{s->session(s,src,t).use{n->assertEquals(Status.STORED,n.engine.rows().single{it.metadata.documentId=="one"}.status);assertEquals(1,s.snapshot().length());assertEquals(1,rows("SELECT * FROM vault2_refs").size);assertEquals(0,src.opens)}}
    }
    @Test fun N22ExplicitSameContentReceiptRecoveryHasNoRawStatOpenOrDecrypt()=worker {
        val src=Source().apply{put(modified=now-300000)};val t=Time();var armed=false;var lost=false
        store().use{s->s.initializeEmpty();session(s,src,t,FaultHook{if(armed&&it=="AFTER_NATIVE_RECEIPT_BEFORE_DISCOVERY_ACK"&&!lost){lost=true;throw Failure("SYNTHETIC_ACK_LOST")}}).use{n->
            n.cycle(1,1);t.elapsed+=10;n.cycle(1,1);armed=true;src.put(modified=now-300000,name="SYNTHETIC_RENAMED.wav");n.cycle(1,1);t.elapsed+=10;n.cycle(1,1);assertTrue(lost);assertNotNull(n.engine.rows().single().pending)
        }}
        src.bytes.clear();src.opens=0;src.stats=0;val decrypts=keys.decrypts
        store().use{s->session(s,src,t).use{n->assertEquals("LOCAL_RECEIPT_RECOVERED",n.engine.recoverLocalReceipt("one"));assertNull(n.engine.rows().single().pending);assertEquals(1L,n.engine.rows().single().sourceVersion);assertEquals(1,rows("SELECT * FROM vault2_refs").size);assertEquals(0,src.opens);assertEquals(0,src.stats);assertEquals(decrypts,keys.decrypts)}}
    }
    @Test fun N23RetryDoesNotStarveReadyNativeJobsAcrossProtectedStoreReopens()=worker {
        val src=Source().apply{put("a",modified=now-300000);put("b",modified=now-300000);put("c",modified=now-300000);failOpens.add("a")};val t=Time();val wide=Config(10,10000,1000,25000000,10)
        store().use{s->s.initializeEmpty();NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,wide).use{n->n.engine.scanPage();t.elapsed+=10;n.engine.scanPage();assertEquals("LOCAL_IO_FAILED",n.engine.processNext())}}
        repeat(2){store().use{s->session(s,src,t).use{n->assertEquals("STORED_LOCAL",n.engine.processNext())}}}
        store().use{s->session(s,src,t).use{n->assertEquals(2,s.snapshot().length());assertEquals(0L,n.engine.rows().single{it.metadata.documentId=="a"}.sourceVersion);assertTrue(n.engine.rows().filter{it.metadata.documentId!="a"}.all{it.sourceVersion==1L})}}
    }
    @Test fun N24LateCancellationRollsBackAcceptedCacheAndQueueTogether()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};lateinit var n:NativeDiscoverySession
            n=session(s,src,Time(),FaultHook{if(it=="BEFORE_SCAN_COMMIT")n.engine.cancelRun()})
            n.use{assertEquals(0,n.engine.scanPage());assertEquals(0,n.engine.rows().size);assertEquals(0,rows("SELECT name FROM sqlite_master WHERE type='table' AND name='discovery_documents'").size);assertEquals(0,s.snapshot().length());assertEquals(0,src.opens)}
        }
    }
    @Test fun N25FilesBeforeTheCutoffAreNeverSeenAndTheNewestUnstoredFileGoesFirst()=worker {
        val src=Source().apply{put("a",modified=now-900000);put("b",modified=now-300000);put("old",modified=now-5000000)};val t=Time();val wide=Config(10,10000,1000,25000000,10)
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,wide,FaultHook{},now-1000000).use{n->
                n.cycle(1,1);t.elapsed+=10;n.cycle(1,1)
                assertEquals(setOf("a","b"),n.engine.rows().map{it.metadata.documentId}.toSet())
                assertEquals(Status.STORED,n.engine.rows().single{it.metadata.documentId=="b"}.status)
                assertEquals(Status.READY,n.engine.rows().single{it.metadata.documentId=="a"}.status)}}
    }
    @Test fun N26AStoredFileWaitsForTheRecheckInterval()=worker {
        val day=Config(10,10000,86_400_000L,25000000,10);val src=Source().apply{put(modified=now-300000)};val t=Time()
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,day).use{n->
                n.cycle(1,1);t.elapsed+=10;n.cycle(1,1);val opens=src.opens;assertEquals(1,opens)
                t.elapsed+=3_600_000;n.cycle(1,1);n.cycle(1,1);assertEquals(opens,src.opens)
                t.elapsed+=86_400_000;n.cycle(1,1);n.cycle(1,1);assertTrue(src.opens>opens)}}
    }
    /** v5.1 (DESIGN_V8 12, A): a privacy setting change gives every file a new policy revision. A stored file that stays
     * allowed takes the new decision without being read again; a new file after it is read as usual. */
    @Test fun N33APolicyRevisionDoesNotReadStoredFilesAgain()=worker {
        val src=Source().apply{put("a",modified=now-900000);put("b",modified=now-300000)};val t=Time();val privacy=JSONObject()
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject(privacy.toString())},t,{now},true,config).use{n->
                n.cycle(1,2);t.elapsed+=10;n.cycle(1,2)
                assertEquals(2,src.opens);assertTrue(n.engine.rows().all{it.status==Status.STORED})
                val before=n.engine.rows().map{it.decision.revision}.toSet().single()
                val receipts=rows("SELECT * FROM receipts").size;val requests=rows("SELECT * FROM discovery_intake_requests").size
                privacy.put("exclusions",org.json.JSONArray().put("SYNTHETIC_EXCLUSION"))
                repeat(3){n.cycle(1,2);t.elapsed+=10}
                assertEquals("no read again",2,src.opens)
                assertEquals(receipts,rows("SELECT * FROM receipts").size);assertEquals(requests,rows("SELECT * FROM discovery_intake_requests").size)
                assertTrue(n.engine.rows().all{it.status==Status.STORED && it.decision.revision>before})
                src.put("c",modified=now-200000);repeat(6){n.cycle(2,2);t.elapsed+=10}
                assertEquals(3,src.opens);assertEquals(3,s.snapshot().length())}}
    }
    /** v5.1 (DESIGN_V8 12, A2): a lost folder grant no longer turns stored files into WAITING_GRANT, which read every one of
     * them again when the grant came back. */
    @Test fun N34AGrantPauseDoesNotReadStoredFilesAgain()=worker {
        val src=Source().apply{put("a",modified=now-900000);put("b",modified=now-300000)};val t=Time()
        store().use{s->s.initializeEmpty();session(s,src,t).use{n->
            n.cycle(1,2);t.elapsed+=10;n.cycle(1,2);assertEquals(2,src.opens)
            src.grant=false;runCatching{n.cycle(1,2)};t.elapsed+=10
            assertTrue(n.engine.rows().all{it.status==Status.STORED})
            src.grant=true;repeat(3){n.cycle(1,2);t.elapsed+=10}
            assertEquals(2,src.opens);assertTrue(n.engine.rows().all{it.status==Status.STORED})
            assertEquals(2,rows("SELECT * FROM receipts").size)}}
    }
    @Test fun N27TimeBudgetKeepsGoingUntilTheLineIsEmpty()=worker {
        val src=Source().apply{put("a",modified=now-900000);put("b",modified=now-600000);put("c",modified=now-300000)};val t=Time();val wide=Config(10,10000,1000,25000000,10)
        src.onInventory={t.elapsed+=50}
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,wide).use{n->
                n.cycle(1,1,8000L)
                assertEquals(3,s.snapshot().length());assertTrue(n.engine.rows().all{it.status==Status.STORED})}}
    }
    @Test fun N29ARebootDoesNotHashStoredFilesAgainButTheDailyRecheckStays()=worker {
        val day=Config(10,10000,86_400_000L,25000000,10);val src=Source().apply{put("a",modified=now-900000);put("b",modified=now-300000)};val t=Time()
        fun session(s:GeneralLocalStore)=NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,day)
        store().use{s->s.initializeEmpty();session(s).use{n->n.cycle(1,2);t.elapsed+=10;n.cycle(1,2)}}
        assertEquals(2,src.opens)
        t.reboot("host_boot_2",600_000)
        store().use{s->session(s).use{n->repeat(3){n.cycle(1,2);t.elapsed+=10}
            assertEquals(2,src.opens);assertTrue(n.engine.rows().all{it.status==Status.STORED})}}
        t.reboot("host_boot_3",3_600_000)
        store().use{s->session(s).use{n->n.cycle(1,2);t.elapsed+=10;n.cycle(1,2);assertEquals(2,src.opens)
            t.elapsed+=86_400_000;n.cycle(1,2);n.cycle(1,2)
            assertEquals(4,src.opens);assertTrue(n.engine.rows().all{it.status==Status.UNCHANGED})}}
    }
    @Test fun N30ReadsOnlyWatchTheStopFlagAndARevokedFileIsCaughtWhenItIsOpened()=worker {
        val src=Source().apply{put("a",modified=now-900000,samples=100_000);put("b",modified=now-300000,samples=100_000)}
        var fence=0;val guarded=AutomaticRecordingDiscovery.guarded(src,{fence++;true})
        val atRead=mutableListOf<Pair<Int,Int>>();src.onRead={atRead+=src.checks to fence;src.revoked+="a"}
        val t=Time();val wide=Config(10,10000,1000,25000000,10)
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,guarded,selected(src),{JSONObject()},t,{now},true,wide).use{n->
                n.engine.scanPage();t.elapsed+=10;n.engine.scanPage()
                assertEquals("STORED_LOCAL",n.engine.processNext())
                assertTrue(atRead.size>=3);assertEquals("no permission check between chunks",1,atRead.toSet().size)
                assertEquals(1,src.opens)
                assertEquals("DISCOVERY_ACCESS_CHANGED",n.engine.processNext())
                assertEquals(1,src.opens);assertEquals(1,s.snapshot().length())
                assertEquals(Status.HELD_UNCONFIRMED,n.engine.rows().single{it.metadata.documentId=="a"}.status)}}
    }
    @Test fun N31OneCycleListsTheFolderOnce()=worker {
        val src=Source().apply{put("a",modified=now-900000);put("b",modified=now-600000);put("c",modified=now-300000)};var listings=0;src.onInventory={listings++}
        val t=Time();val paged=Config(10,10000,1000,25000000,1)
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,paged).use{n->
                n.cycle(4,1);assertEquals(1,listings);assertEquals(3,n.engine.rows().size)
                t.elapsed+=10;n.cycle(4,3);assertEquals(2,listings);assertEquals(3,s.snapshot().length())}}
    }

    // ---- r7-2 (design 3.2) ----
    private val cutoff=kr.callbrief.pipeline.FirstPass.FROM_MS
    /** #1: a 2025 filename time keeps the file out of the vault even when its modified time is recent (moved/restored). */
    @Test fun R72A2025FilenameTimeNeverReachesTheVault()=worker {
        val src=Source().apply{put("old",sample=1,modified=now-300000,name="통화 녹음_합성_250806_150359.wav");put("new",sample=2,modified=now-300000,name="통화 녹음_합성_261011_100000.wav")}
        val t=Time();val wide=Config(10,10000,1000,25000000,10)
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,wide,FaultHook{},cutoff).use{n->
                n.cycle(1,2);t.elapsed+=10;n.cycle(1,2)
                assertEquals(setOf("new"),n.engine.rows().map{it.metadata.documentId}.toSet())
                assertEquals(1,rows("SELECT * FROM vault2_refs").size);assertEquals(1,src.opens)
                assertEquals(0,rows("SELECT * FROM discovery_documents WHERE document_id='old'").size)}}
    }
    /** #2: 2500 files, 2000 before 10/1: the three new calls are all stored. The other 497 are still being written (partial). */
    @Test fun R72NewCallsAreFoundInAFolderWith2000OldRecordings()=worker {
        val src=Source()
        for(i in 0 until 2000)src.docs["old$i"]=SourceDocument("old$i","${src.rootUri}/document/old$i","통화 녹음_합성_250806_15${"%02d".format(i/60%60)}${"%02d".format(i%60)}.wav",52,"audio/wav",now-300000)
        for(i in 0 until 497)src.docs["mid$i"]=SourceDocument("mid$i","${src.rootUri}/document/mid$i","SYNTHETIC_MID_$i.wav",52,"audio/wav",now-300000,partial=true)
        listOf("new1","new2","new3").forEachIndexed{i,id->src.put(id,sample=i+1,modified=now-300000,name="통화 녹음_합성_26101${i+1}_100000.wav")}
        assertEquals(2500,src.docs.size)
        val t=Time();val big=Config(10,10000,1000,25000000,512)
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,big,FaultHook{},cutoff).use{n->
                n.cycle(4,3);t.elapsed+=10;n.cycle(4,3)
                val byId=n.engine.rows().associateBy{it.metadata.documentId}
                assertTrue(byId.keys.none{it.startsWith("old")});assertEquals(500,byId.size)
                assertTrue(listOf("new1","new2","new3").all{byId.getValue(it).status==Status.STORED})
                assertEquals(3,rows("SELECT * FROM vault2_refs").size)}}
    }
    /** #5: a file over the size line is held (never read) and counted for the heartbeat. */
    @Test fun R72TooLargeIsHeldAndCounted()=worker {
        val src=Source().apply{put("big",modified=now-300000,samples=100);put("small",sample=1,modified=now-300000)}
        val t=Time();val tight=Config(10,10000,1000,100,10)
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,tight).use{n->
                n.cycle(1,2);t.elapsed+=10;n.cycle(1,2)
                assertEquals(Status.HELD_UNSUPPORTED,n.engine.rows().single{it.metadata.documentId=="big"}.status)
                assertEquals(1,n.heldTooLarge());assertEquals(1,src.opens)}}
    }
    @Test fun R72LimitIs60MbInDiscoveryAndVault() {
        assertEquals(60_000_000L,kr.co.ieum.discovery.DiscoveryTypes.Config.MAX_AUDIO_BYTES);assertEquals(60_000_000L,AudioBinding.MAX_BYTES)
        assertEquals(60_000_000L,kr.co.ieum.discovery.DiscoveryTypes.Config.conservative().maxBytes)
        AudioBinding("p","r",1,"a".repeat(64),59_000_000L) // accepted
        assertThrows(VaultException::class.java){AudioBinding("p","r",1,"a".repeat(64),60_000_001L)}
    }
    /** A store made before v2.6 carries 25 MB in its database checks; opening it widens them once, data and triggers kept. */
    @Test fun R72OldStoreDatabaseLineIsWidenedTo60Mb()=worker {
        val core=context.assets.open("call_core_schema.sql").bufferedReader().use{it.readText()}.replace("byte_count>60000000","byte_count>25000000")
        val ledger=context.assets.open("vault2_ledger.sql").bufferedReader().use{it.readText()}
        AndroidSqlPort(context,GeneralLocalStore.DATABASE,core.byteInputStream()).use{p->p.requireProtectedPersistence()
            p.transaction{ledger.replace("plaintext_bytes<=60000000","plaintext_bytes<=25000000").split("\n-- statement-break\n").forEach{p.execute(it)}}
            assertEquals(25_000_000L,VaultSizeLimit.current(p))}
        store().use{s->assertEquals(60_000_000L,s.audioByteLimit());s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){}}
        assertTrue(rows("SELECT sql FROM sqlite_master WHERE name='vault2_refs'").single()["sql"].toString().contains("plaintext_bytes<=60000000"))
        assertTrue(rows("SELECT sql FROM sqlite_master WHERE name='observe_execute'").single()["sql"].toString().contains("byte_count>60000000"))
        assertEquals(1,rows("SELECT name FROM sqlite_master WHERE name='vault2_ref_no_update'").size)
        assertEquals(1,rows("SELECT * FROM vault2_refs").size)
    }
    /** #3: the queue keeps the latest 100 audit notes and an unchanged transaction rewrites no row. */
    @Test fun R72QueueKeepsLatestAuditAndWritesOnlyChangedRows()=worker {
        val src=Source().apply{put(modified=now-300000)}
        store().use{s->s.initializeEmpty();ready(s,src,Time()){n->
            val q=s.discoveryQueue(selected(src))
            q.transact<Unit>{st->repeat(150){st.audit.add("SYNTHETIC_NOTE_$it")}}
            val audit=q.snapshot().audit;assertEquals(100,audit.size);assertEquals("SYNTHETIC_NOTE_149",audit.last())
            val before=rows("SELECT rowid,payload FROM discovery_queue_rows")
            q.transact<Unit>{}
            assertEquals(before,rows("SELECT rowid,payload FROM discovery_queue_rows"))
            q.transact<Unit>{st->st.rows.clear()}
            assertEquals(0,rows("SELECT * FROM discovery_queue_rows").size)}}
    }

    @Test fun N28PruneVaultDeletesOriginalOnlyAfterTranscriptWasDoneFor14Days()=worker {
        store().use{s->s.initializeEmpty();val src=Source().apply{put(modified=now-300000)};ready(s,src,Time()){
            val ref=rows("SELECT * FROM vault2_refs").single();val blob=File(context.noBackupFilesDir,"local-recordings-v2/audio-vault-v2/"+ref["ciphertext_sha256"]+".vault")
            assertTrue(blob.isFile);assertEquals(0,s.pruneVault(now+30*86400000L))
            kr.callbrief.pipeline.CallTranscriptionStore(context).close()
            AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use{p->p.requireProtectedPersistence()
                p.execute("INSERT INTO call_transcription_jobs(recording_id,source_version,audio_sha,state,updated_ms) VALUES(?,?,?,'DONE',?)",ref["recording_id"],ref["source_version"],ref["plaintext_sha256"],now)}
            assertEquals(0,s.pruneVault(now+13*86400000L));assertTrue(blob.isFile)
            assertEquals(1,s.pruneVault(now+15*86400000L));assertFalse(blob.exists())
            assertEquals(0,s.pruneVault(now+16*86400000L));assertEquals(1,rows("SELECT * FROM vault_pruned").size);assertEquals(1,rows("SELECT * FROM vault2_refs").size)
        }}
    }

    @Test fun N32PruneVaultAlsoDeletesRecordingsSkippedForGoodAndTheLedgerMatchesTheFiles()=worker {
        val ids=listOf("a","b","c","d","e")
        val src=Source().apply{ids.forEachIndexed{i,id->put(id,sample=i+1,modified=now-900000+i*1000L,name="SYNTHETIC_$id.wav")}}
        val t=Time();val paged=Config(10,10000,1000,25000000,1)
        store().use{s->s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,paged).use{n->n.cycle(10,1);t.elapsed+=10;n.cycle(10,5) // closing the session ends the store's work
            val refs=rows("SELECT * FROM vault2_refs");assertEquals(5,refs.size)
            val vaultDir=File(context.noBackupFilesDir,"local-recordings-v2/audio-vault-v2")
            fun blob(r:Map<String,Any?>)=File(vaultDir,r["ciphertext_sha256"].toString()+".vault")
            // a: before 10/1, b: no speech, c: archived (the user can undo it), d: transcribed, e: no speech later on.
            val byName=refs.associateBy { r -> rows("SELECT display_name FROM recordings WHERE recording_id='${r["recording_id"]}'").single()["display_name"].toString().removePrefix("SYNTHETIC_").removeSuffix(".wav") }
            assertEquals(ids.toSet(),byName.keys)
            val day=86_400_000L
            kr.callbrief.pipeline.CallTranscriptionStore(context).close()
            fun job(id:String,state:String,reason:String,at:Long)=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use{p->p.requireProtectedPersistence()
                val r=byName.getValue(id);p.execute("INSERT INTO call_transcription_jobs(recording_id,source_version,audio_sha,state,reason,updated_ms) VALUES(?,?,?,?,?,?)",r["recording_id"],r["source_version"],r["plaintext_sha256"],state,reason,at)}
            job("a","SKIPPED","BEFORE_START",now);job("b","SKIPPED","NO_SPEECH",now);job("c","SKIPPED","ARCHIVED",now)
            job("d","DONE","",now+5*day);job("e","SKIPPED","NO_SPEECH",now+10*day)
            assertEquals("nothing is 14 days old yet",0,s.pruneVault(now+13*day));assertTrue(ids.all{blob(byName.getValue(it)).isFile})
            assertEquals(2,s.pruneVault(now+15*day))
            assertFalse(blob(byName.getValue("a")).exists());assertFalse(blob(byName.getValue("b")).exists())
            assertTrue("an undoable skip keeps its original",blob(byName.getValue("c")).isFile)
            assertTrue(blob(byName.getValue("d")).isFile);assertTrue(blob(byName.getValue("e")).isFile)
            kr.callbrief.pipeline.CallTranscriptionStore(context).use{ts->
                val offered=ts.candidates()
                assertEquals("a pruned recording is not offered again",setOf("c","d","e").map{byName.getValue(it)["recording_id"]}.toSet(),offered.map{it.key.recordingId}.toSet())
                // "No speech" came from the audio: offering it again as eligible must not queue it (it was queued on every pass before).
                ts.offer(offered.single{it.key.recordingId==byName.getValue("e")["recording_id"]},true,"")
                assertEquals(null,ts.nextQueued())}
            assertEquals("SKIPPED",rows("SELECT state FROM call_transcription_jobs WHERE recording_id='${byName.getValue("e")["recording_id"]}'").single()["state"])
            assertEquals(2,s.pruneVault(now+30*day))
            assertEquals(0,s.pruneVault(now+60*day))
            // The ledger and the vault agree: every reference row stays, the pruned ones are noted, and exactly the rest have a file.
            assertEquals(5,rows("SELECT * FROM vault2_refs").size)
            val pruned=rows("SELECT * FROM vault_pruned").onEach{assertTrue((it["at_ms"] as Number).toLong()>0)}.map{it["ciphertext_sha256"].toString()}.toSet()
            assertEquals(setOf("a","b","d","e").map{byName.getValue(it)["ciphertext_sha256"].toString()}.toSet(),pruned)
            val files=vaultDir.listFiles{f->f.name.endsWith(".vault")}!!.map{it.name.removeSuffix(".vault")}.toSet()
            assertEquals(refs.map{it["ciphertext_sha256"].toString()}.toSet()-pruned,files)
        }}
    }

    // ---- v5.7: slow writes, a board that moves, and old failures (12/23) ----
    private val day=86_400_000L
    /** Every whole-store write takes [perSealMs] on this clock, and the wall is the test's [now]. */
    private inner class SlowTime(val perSealMs:Long):kr.co.ieum.discovery.DiscoveryTypes.Clock {
        var extra=0L;private val from=ProtectedDatabase.sealCount(GeneralLocalStore.DATABASE)
        override fun now():Moment { val e=extra+perSealMs*(ProtectedDatabase.sealCount(GeneralLocalStore.DATABASE)-from);return Moment("host_boot_1",e,now+e) }
    }
    private fun boardMoves()=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use { p -> p.requireProtectedPersistence()
        p.transaction { p.execute("UPDATE board_state SET revision=revision+1");null } }
    private val phone=Config(20_000,120_000,kr.co.ieum.discovery.DiscoveryTypes.Config.RECHECK_MS,25_000_000,512)

    /** Writes of 17 s and of 30 s (six or seven to one recording, a lease of 120 s), and a result applied after every pass:
     * the recording gets in within a few passes. */
    @Test fun N40ANewRecordingGetsInAlthoughTheLeaseRunsOutAndTheBoardMoves()=worker {
        for((round,ms) in listOf(17_000L,30_000L).withIndex()) {
            if(round>0) fresh()
            val src=Source().apply{put(modified=now-300_000)};val t=SlowTime(ms);val outcomes=ArrayList<String>()
            src.onRead={ t.extra+=5_000 }
            store().use{s->s.initializeEmpty()}
            for(pass in 1..8) {
                store().use{s->NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,phone).use{n->outcomes+=n.cycle(1,4).localOutcomes}}
                boardMoves();t.extra+=60_000
            }
            assertTrue("$ms: the lease did run out: $outcomes",outcomes.any { it=="STALE_DISCOVERY_LEASE" || it=="DISCOVERY_ACCESS_CHANGED" || it=="LOCAL_IO_FAILED" })
            assertEquals("$ms: $outcomes",1,rows("SELECT * FROM recordings").size);assertEquals(1,rows("SELECT * FROM vault2_refs").size)
            assertEquals(0,rows("SELECT * FROM vault2_pending WHERE completed=0").size)
            store().use{s->NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{now},true,phone).use{n->val r=n.engine.rows().single();assertEquals(Status.STORED,r.status);assertNull(r.pending);assertNull(r.error)}}
        }
    }

    /** An intake cut off after its audio is sealed, then the board moves: a recording of the last 14 days goes on, an older one
     * stays held as before, and so does a new version of a recording that is there already when that recording changed. */
    @Test fun N41OnlyARecentFirstIntakeGoesOnAfterTheBoardMoved()=worker {
        fun cut(src:Source,t:Time) {
            var once=false
            val broken=GeneralLocalStore(context,{c->val root=c.noBackupFilesDir.toPath().resolve("audio-vault-v2")
                GeneralLocalStore.VaultAccess(EncryptedAudioVault(root,keys,{p->FileChannel.open(p,StandardOpenOption.READ).use{it.force(true)}}),root,keys::create)},{now},
                { at -> if(at=="AFTER_ENCRYPT_BEFORE_JOURNAL" && !once) { once=true;throw IllegalStateException("SYNTHETIC_STOP") } })
            broken.use{s->if(s.setupState()=="EMPTY")s.initializeEmpty();session(s,src,t).use{n->n.cycle(1,1);t.elapsed+=10;n.cycle(1,1)}}
            assertTrue(once);assertEquals(1,rows("SELECT * FROM vault2_pending WHERE completed=0").size)
        }
        fun again(src:Source,t:Time)=store().use{s->session(s,src,t).use{n->repeat(3){n.cycle(1,1);t.elapsed+=10};n.engine.rows().single()}}
        val src=Source().apply{put(modified=now-13*day)};val t=Time()
        cut(src,t);boardMoves()
        assertEquals(Status.STORED,again(src,t).status);assertEquals(1,rows("SELECT * FROM source_versions").size)
        // A second version of it: the recording itself changes meanwhile.
        src.put(sample=3,modified=now-300_000);cut(src,t);boardMoves()
        val held=again(src,t);assertNotNull(held.pending);assertEquals("LOCAL_IO_FAILED",held.error);assertEquals(1,rows("SELECT * FROM source_versions").size)
        fresh()
        val old=Source().apply{put(modified=now-15*day)};val t2=Time()
        cut(old,t2);boardMoves()
        assertNotNull(again(old,t2).pending);assertEquals(0,rows("SELECT * FROM source_versions").size)
    }

    /** Eight old files that fail every time: a new file is stored in the same budgeted pass, second look and all, before any of
     * them is tried; each of them is then tried once a day. */
    @Test fun N42OldFailuresDoNotHoldANewFileAndAreTriedOnceADay()=worker {
        val src=Source();val wide=Config(10,10000,kr.co.ieum.discovery.DiscoveryTypes.Config.RECHECK_MS,25_000_000,50);var wall=now
        for(i in 1..8) { src.put("old$i",modified=now-20*day);src.failOpens+="old$i" }
        val t=object:kr.co.ieum.discovery.DiscoveryTypes.Clock { var elapsed=0L;override fun now()=Moment("host_boot_1",elapsed,wall+elapsed) }
        src.onInventory={ t.elapsed+=50 }
        val order=ArrayList<String>()
        fun pass()=store().use{s->if(s.setupState()=="EMPTY")s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{JSONObject()},t,{wall},true,wide).use{n->src.opens=0;order+=n.cycle(2,4,8000L).localOutcomes;src.opens}}
        repeat(3) { pass() }
        assertEquals("every old one had its try today",0,pass())
        order.clear();src.put("new",modified=now-300_000,name="SYNTHETIC_NEW.wav")
        assertEquals("the new file alone is read",1,pass());assertTrue("$order",order.contains("STORED_LOCAL"))
        wall+=day+1000;order.clear();src.put("newer",sample=2,modified=now-200_000,name="SYNTHETIC_NEWER.wav")
        assertEquals("a day later: the new file and five old ones",6,pass())
        assertEquals("the new file first: $order","STORED_LOCAL",order.first { it!="NO_READY_JOB" })
        assertEquals("the other three",3,pass());assertEquals(0,pass())
    }

    // ---- v5.8: damaged vault files, changes during a resumed intake, and old failures (12/23) ----
    private val vaultDir get()=File(context.noBackupFilesDir,"local-recordings-v2/audio-vault-v2")
    private fun vaultFiles()=vaultDir.listFiles{f->f.name.endsWith(".vault")}!!.toList()
    /** One pass pair over [src] that is cut off at [at]; the intake stays open. */
    private fun cutAt(at:String,src:Source,t:Time) {
        var once=false
        GeneralLocalStore(context,{c->val root=c.noBackupFilesDir.toPath().resolve("audio-vault-v2")
            GeneralLocalStore.VaultAccess(EncryptedAudioVault(root,keys,{p->FileChannel.open(p,StandardOpenOption.READ).use{it.force(true)}}),root,keys::create)},{now},
            { p -> if(p==at && !once) { once=true;throw IllegalStateException("SYNTHETIC_STOP") } })
            .use{s->if(s.setupState()=="EMPTY")s.initializeEmpty();session(s,src,t).use{n->n.cycle(1,1);t.elapsed+=10;n.cycle(1,1)}}
        assertTrue(once);assertEquals(0,rows("SELECT * FROM source_versions").size);assertEquals(1,vaultFiles().size)
    }
    private fun resume(src:Source,t:Time,passes:Int=3)=store().use{s->session(s,src,t).use{n->repeat(passes){n.cycle(1,1);t.elapsed+=10};n.engine.rows().single()}}

    /** An intake to be found again in a vault of more than 1,000 files, some of them broken: found, nothing sealed twice,
     * nothing deleted. When its own file is the broken one, the audio is sealed once more. */
    @Test fun N43AFullVaultOrABrokenFileDoesNotStopTheIntake()=long {
        fun junk(n:Int) { for(i in 1..n) File(vaultDir,"%064x.vault".format(i)).writeBytes(when(i%3) { 0 -> ByteArray(0);1 -> "broken".toByteArray();else -> ByteArray(200) { 7 } }) }
        val src=Source().apply{put(modified=now-300_000)};val t=Time()
        cutAt("AFTER_ENCRYPT_BEFORE_JOURNAL",src,t);val sealed=vaultFiles().single().name;junk(1005)
        val r=resume(src,t);assertEquals("${r.error}",Status.STORED,r.status)
        assertEquals("the file sealed before is used",sealed.removeSuffix(".vault"),rows("SELECT ciphertext_sha256 FROM vault2_refs").single()["ciphertext_sha256"])
        assertEquals(1006,vaultFiles().size)
        store().use{s->assertEquals(1006 to 1005,s.vaultCounts())}
        val beat=kr.callbrief.pipeline.DbStore.vaultHeartbeat(kr.callbrief.pipeline.DbStore.vaultJson(1006,1005,now).toString())!!
        assertEquals("2026-10-12",beat.getString("day"));assertEquals(1006L,beat.getLong("files"));assertEquals(1005L,beat.getLong("loose"))
        fresh();val own=Source().apply{put(modified=now-300_000)};val t2=Time()
        cutAt("AFTER_ENCRYPT_BEFORE_JOURNAL",own,t2)
        val f=vaultFiles().single();val b=f.readBytes();b[b.lastIndex]=(b.last()+1).toByte();f.writeBytes(b)
        assertEquals(Status.STORED,resume(own,t2).status);assertEquals("sealed once more, the broken one stays",2,vaultFiles().size)
        assertNotEquals(f.name.removeSuffix(".vault"),rows("SELECT ciphertext_sha256 FROM vault2_refs").single()["ciphertext_sha256"])
    }

    /** The intake already noted its sealed file, and that file is gone or broken: sealed again and stored. */
    @Test fun N44ANotedFileThatIsGoneOrBrokenIsSealedAgain()=long {
        for((k,harm) in listOf<(File)->Unit>({ it.delete() },{ it.writeBytes(ByteArray(0)) },{ f -> val b=f.readBytes();b[b.size/2]=(b[b.size/2]+1).toByte();f.writeBytes(b) }).withIndex()) {
            if(k>0) fresh()
            val src=Source().apply{put(modified=now-300_000)};val t=Time()
            cutAt("AFTER_REF_JOURNAL_BEFORE_ATTACH",src,t)
            val noted=rows("SELECT ciphertext_sha256 FROM vault2_pending WHERE completed=0").single()["ciphertext_sha256"].toString()
            harm(File(vaultDir,"$noted.vault"))
            val r=resume(src,t);assertEquals("case $k: ${r.error}",Status.STORED,r.status)
            assertNotEquals(noted,rows("SELECT ciphertext_sha256 FROM vault2_refs").single()["ciphertext_sha256"])
            assertEquals(0,rows("SELECT * FROM vault2_pending WHERE completed=0").size)
        }
    }

    /** v6.0: a sealed file that fails again and again is replaced twice at most; after that the intake fails and no file is added.
     * v6.1: a day later it may be sealed twice more. */
    @Test fun N46AnIntakeIsSealedAgainTwiceAtMost()=long {
        val src=Source().apply{put(modified=now-300_000)};val t=Time()
        cutAt("AFTER_REF_JOURNAL_BEFORE_ATTACH",src,t)
        var wall=now
        fun tries()=repeat(12) {
            // Every sealed file is broken before the next try, and the try is cut off right after its own sealing. One try only:
            // a cycle makes two, and the second would find the file just sealed whole.
            vaultFiles().forEach { it.writeBytes(ByteArray(0)) }
            GeneralLocalStore(context,{c->val root=c.noBackupFilesDir.toPath().resolve("audio-vault-v2")
                GeneralLocalStore.VaultAccess(EncryptedAudioVault(root,keys,{p->FileChannel.open(p,StandardOpenOption.READ).use{it.force(true)}}),root,keys::create)},{wall},
                { p -> if(p=="AFTER_REF_JOURNAL_BEFORE_ATTACH") throw IllegalStateException("SYNTHETIC_STOP") })
                .use{s->session(s,src,t).use{n->assertNotEquals("NO_READY_JOB",n.engine.processNext());assertNotEquals(Status.STORED,n.engine.rows().single().status)}}
            t.elapsed+=10
        }
        tries();assertEquals("the first file and two more",3,vaultFiles().size)
        wall+=GeneralLocalStore.RESEAL_SPAN_MS-1;tries();assertEquals("not within the day",3,vaultFiles().size)
        wall+=1;tries();assertEquals("two more the next day",5,vaultFiles().size)
    }

    /** A resumed intake (the board has moved, so it goes on by the rule of v5.7) during which the user excludes the call, the
     * rules change, the folder access goes or the run is stopped: nothing is attached. When it is allowed again it gets in,
     * except while it is excluded. */
    @Test fun N45AChangeDuringAResumedIntakeStopsIt()=long {
        for((k,name) in listOf("excluded","unconfirmed","rules","grant","stopped").withIndex()) {
            if(k>0) fresh()
            val src=Source().apply{put(modified=now-300_000)};val t=Time();val rules=JSONObject()
            cutAt("AFTER_REF_JOURNAL_BEFORE_ATTACH",src,t);boardMoves()
            fun open(s:GeneralLocalStore)=NativeDiscoverySession(s,src,selected(src),{rules},t,{now},true,config,FaultHook {})
            var changed=false
            store().use{s->open(s).use{n->
                // The last step before the attach reads the sealed file once more; the change falls there.
                keys.onDecrypt={ if(!changed) { changed=true
                    when(name) { "excluded" -> src.excluded=true;"unconfirmed" -> src.allowed=false;"rules" -> rules.put("personalAliasDisabled",true);"grant" -> src.grant=false;else -> n.engine.cancelRun() } } }
                try { n.engine.processNext() } finally { keys.onDecrypt={} }
                assertTrue("$name: the change came during the intake",changed)
                for(table in listOf("recordings","source_versions","vault2_refs","vault2_intake_receipts")) assertEquals("$name: $table",0,rows("SELECT * FROM $table").size)
            }}
            if(name=="excluded") { store().use{s->open(s).use{n->repeat(3){n.cycle(1,1);t.elapsed+=10}}};assertEquals("still excluded",0,rows("SELECT * FROM recordings").size) }
            src.excluded=false;src.allowed=true;src.grant=true
            store().use{s->open(s).use{n->repeat(5){n.cycle(1,1);t.elapsed+=10};assertEquals("$name: allowed again",Status.STORED,n.engine.rows().single().status)}}
            assertEquals("$name: once",1,rows("SELECT * FROM source_versions").size)
        }
    }

    /** Old failures and a changed privacy setting: they do not look new, a new file still comes first, and when the cause is
     * gone at most 15 come in a day; one recorded over four weeks ago is tried once a week. */
    @Test fun N46OldFailuresStayOldAfterAPrivacyChangeAndComeInAFewAtATime()=long {
        val src=Source();val wide=Config(10,10000,kr.co.ieum.discovery.DiscoveryTypes.Config.RECHECK_MS,25_000_000,50);var wall=now
        for(i in 1..20) { src.put("old%02d".format(i),modified=now-40*day);src.failOpens+="old%02d".format(i) }
        val t=object:kr.co.ieum.discovery.DiscoveryTypes.Clock { var elapsed=0L;override fun now()=Moment("host_boot_1",elapsed,wall+elapsed) }
        val rules=JSONObject();val order=ArrayList<String>()
        fun pass(jobs:Int=30)=store().use{s->if(s.setupState()=="EMPTY")s.initializeEmpty()
            NativeDiscoverySession(s,src,selected(src),{rules},t,{wall},true,wide).use{n->src.opens=0;order.clear()
                repeat(2) { order+=n.cycle(1,jobs).localOutcomes;t.elapsed+=20 };src.opens}}
        pass();val first=src.opens
        assertEquals("the first try of each",20,first+pass())
        assertEquals("not again the same day",0,pass())
        wall+=2*day;assertEquals("nor two days later: once a week",0,pass())
        // The cause is gone and a privacy setting changes: still old failures, still waiting for their week.
        src.failOpens.clear();rules.put("personalAliasDisabled",true)
        assertEquals(0,pass());assertEquals(0,rows("SELECT * FROM recordings").size)
        src.put("new",sample=2,modified=now-300_000,name="SYNTHETIC_NEW.wav");assertEquals("the new file alone",1,pass())
        wall+=6*day;assertEquals("a week on: a day's share",15,pass());assertEquals(0,pass());assertEquals(16,rows("SELECT * FROM recordings").size)
        wall+=day+1000;assertEquals("the rest the next day",5,pass());assertEquals(21,rows("SELECT * FROM recordings").size)
    }
}
