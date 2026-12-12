package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.CoreException
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.callsummary.core.android.ProtectedDatabase
import kr.co.callsummary.vault.*
import kr.co.ieum.discovery.DiscoveryTypes.*
import kr.callbrief.pipeline.DbStore
import kr.callbrief.pipeline.PhoneStatus
import kr.callbrief.pipeline.StatusLights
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

/** v5.6 (design v5.7, 9절): the old-record retirement on the real protected SQL, host JCE vault and production discovery
 * sink: the counts (dbRetire), the switch off changes nothing on disk, the cutoff and the deletion (R1-R3, R8). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LedgerRetireTest {
    private val now=Instant.parse("2026-11-13T02:00:00Z").toEpochMilli()
    private val day=86_400_000L
    private lateinit var context:Context
    private val io=Executors.newSingleThreadExecutor()
    private fun <T> worker(action:()->T):T=try{io.submit<T>{action()}.get(120,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw e.cause!!}
    class Keys:VaultKeys {
        var key:SecretKey?=null
        override fun state(alias:String)=if(key==null)VaultKeys.State.MISSING else VaultKeys.State.AVAILABLE
        fun create(alias:String){check(key==null);key=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey()}
        override fun encrypt(alias:String)=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.ENCRYPT_MODE,checkNotNull(key))}
        override fun decrypt(alias:String,iv:ByteArray):Cipher=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.DECRYPT_MODE,checkNotNull(key),GCMParameterSpec(128,iv))}
    }
    private lateinit var keys:Keys
    private class Time:Clock {var elapsed=0L;val boot="host_boot_1";val wallBase=1_000_000_000L
        override fun now()=Moment(boot,elapsed,wallBase+elapsed)}
    private class Source:SelectedRecordingSource {
        override val explicitlySyntheticScope=true
        override val rootUri="content://ieum.synthetic/tree/chosen"
        val docs=linkedMapOf<String,SourceDocument>();val bytes=hashMapOf<String,ByteArray>();var opens=0
        override fun checkSelected(){}
        override fun inventory()=SourceInventory(docs.values.toList(),docs.keys.toSet(),true)
        override fun stat(document:SourceDocument):SourceDocument {if(!bytes.containsKey(document.documentId))throw FileNotFoundException("SYNTHETIC_MISSING");return docs.getValue(document.documentId)}
        override fun excluded(document:SourceDocument)=false
        override fun checkReadable(document:SourceDocument){}
        override fun open(document:SourceDocument):InputStream {opens++;return ByteArrayInputStream(bytes.getValue(document.documentId))}
        fun put(id:String="one",sample:Int=0,name:String="SYNTHETIC_LEDGER_$id.wav",samples:Int=4,modified:Long=1_700_000_000_000L) {
            val b=ByteBuffer.allocate(44+2*samples).order(ByteOrder.LITTLE_ENDIAN).apply{put("RIFF".toByteArray());putInt(36+2*samples);put("WAVEfmt ".toByteArray());putInt(16);putShort(1);putShort(1);putInt(8000);putInt(16000);putShort(2);putShort(16);put("data".toByteArray());putInt(2*samples);repeat(samples){putShort(sample.toShort())}}.array()
            bytes[id]=b;docs[id]=SourceDocument(id,"$rootUri/document/$id",name,b.size.toLong(),"audio/wav",modified,false)
        }
    }
    /** Quiet 10 ms, lease 10 s, a stored file is read again after 1 s (the daily look of the phone, made short). */
    private val config=Config(10,10000,1000,25000000,4)
    @Before fun fresh(){context=RuntimeEnvironment.getApplication();IeumApplication.shutdown()
        listOf("protected-databases-v1","local-recordings-v2","protected-databases-prune-copy-v1").forEach { File(context.noBackupFilesDir,it).let { f -> f.deleteRecursively();f.delete() } }
        ShadowTextKeys.KEYS.clear();ShadowTextKeys.CREATES.set(0);ShadowTextKeys.deny=false;ShadowTextAtomicFile.failNext=false;keys=Keys()}
    @After fun done(){io.shutdown();assertTrue(io.awaitTermination(5,TimeUnit.SECONDS))}
    private fun store(fault:(String)->Unit={})=GeneralLocalStore(context,{c->
        val root=c.noBackupFilesDir.toPath().resolve("audio-vault-v2")
        GeneralLocalStore.VaultAccess(EncryptedAudioVault(root,keys,{p->FileChannel.open(p,StandardOpenOption.READ).use{it.force(true)}}),root,keys::create)
    },{now},fault)
    private fun selected(source:Source,revision:Long=1)=Selection(GeneralLocalStore.OWNER+"_synthetic",source.rootUri,revision)
    private fun session(s:GeneralLocalStore,source:Source,t:Time,fault:FaultHook=FaultHook {},revision:Long=1)=NativeDiscoverySession(s,source,selected(source,revision),{JSONObject()},t,{now},true,config,fault)
    private fun retire(source:Source,days:Int=0,keep:Int=14,revision:Long=1)=LedgerRetire.Retire(days,keep,ProtectedDiscoveryQueue.scopeOf(selected(source,revision)),source.rootUri)
    private fun port()=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql"))
    private fun rows(sql:String,vararg args:Any?)=port().use{it.requireProtectedPersistence();it.query(sql,*args)}
    private fun count(table:String)=(rows("SELECT count(*) AS n FROM $table").single()["n"] as Number).toInt()
    private fun stored(n:NativeDiscoverySession,t:Time){n.cycle(1,4);t.elapsed+=10;n.cycle(1,4)}
    /** One look at the stored files again (their hash did not change): a same-content request, receipt and vault receipt each. */
    private fun recheck(n:NativeDiscoverySession,t:Time){t.elapsed+=1001;n.cycle(1,4)}
    private val sealed get()=ProtectedDatabase.file(context,GeneralLocalStore.DATABASE)
    private val copy get()=LedgerPrune.copyFile(context)


    /** 9-2 #2, #3: the counts, with the switch off, of a folder with three old files and one of two days ago, and of a row
     * left by an older selection. Nothing is deleted. */
    @Test fun R01TheCountsAreMadeWithTheSwitchOffAndDeleteNothing()=worker {
        val src=Source().apply{put("a");put("b");put("c");put("new",sample=2,modified=now-2*day)};val t=Time()
        store().use{s->s.initializeEmpty()
            session(s,src,t).use{n->stored(n,t)}
            // The folder chosen again: a new selection revision; the old one's rows stay unread.
            session(s,src,t,revision=2).use{n->stored(n,t)}
            val rowsBefore=count("discovery_queue_rows");val docsBefore=count("discovery_documents")
            val r=s.pruneLedger(now,null,retire(src,revision=2))
            val c=checkNotNull(r.retire)
            assertEquals(30,c.getInt("days"));assertEquals(LedgerRetire.cutoffFor(now,30),c.getLong("cutoffMs"))
            assertEquals(4,c.getJSONObject("bySelection").getInt("current"));assertEquals(4,c.getJSONObject("bySelection").getInt("old"))
            assertEquals("three old files of the selection in force",3,c.getInt("eligible"));assertEquals(0,c.getInt("held"))
            assertEquals(3,c.getJSONObject("byAge").getInt("d30"));assertEquals(3,c.getJSONObject("byAge").getInt("d90"))
            assertEquals(2,c.getInt("scopes"));assertEquals(1,c.getInt("oldRoots"))
            assertEquals("the folder's three old files (the old selection shares the folder)",3,c.getInt("docs"))
            assertTrue(c.getLong("chars")>0);assertEquals(0,c.getInt("unreadable"))
            assertEquals(rowsBefore,count("discovery_queue_rows"));assertEquals(docsBefore,count("discovery_documents"))
            // The heartbeat keeps numbers and state names only.
            val beat=DbStore.retireHeartbeat(DbStore.retireJson(c.put("note","홍길동 010-1234-5678"),now))!!
            assertFalse(beat.has("note"));assertEquals(3,beat.getInt("eligible"));assertEquals("2026-11-13",beat.getString("day"))
            assertTrue(beat.getJSONObject("byStatus").keys().asSequence().all { it.matches(Regex("[A-Z_]+")) })
            val hb=PhoneStatus.build(PhoneStatus.Input(now,"5.6",1L,0,null,0L,0L,"READY","","",1,v37=PhoneStatus.V37(dbRetire=DbStore.retireJson(c,now).toString()))).getJSONObject("dbRetire")
            assertEquals(4,hb.getJSONObject("bySelection").getInt("old"))
        }
    }

    /** 9-2 #1: with the switch off, a run that has nothing of its own to delete leaves the sealed file as it was, byte for
     * byte, although it counts. */
    @Test fun R02WithTheSwitchOffTheSealedFileIsNotWritten()=worker {
        val src=Source().apply{put("a");put("b")};val t=Time()
        store().use{s->s.initializeEmpty();session(s,src,t).use{n->stored(n,t)}
            s.pruneLedger(now)  // the prune's own state table, as every build since r18 makes it on its first run
            val bytes=sealed.readBytes()
            val r=s.pruneLedger(now,null,retire(src))
            assertEquals(2,checkNotNull(r.retire).getInt("eligible"))
            assertEquals(mapOf(LedgerPrune.REQUESTS to 0,LedgerPrune.PENDING to 0,LedgerPrune.VERSIONS to 0),r.deleted)
            assertArrayEquals(bytes,sealed.readBytes())
        }
    }

    /** No selection (no folder chosen) or no queue table: nothing counted, the prune as before. */
    @Test fun R03WithoutASelectionNothingIsCounted()=worker {
        store().use{s->s.initializeEmpty()
            assertNull(s.pruneLedger(now).retire)
            assertNull(s.pruneLedger(now,null,LedgerRetire.Retire(30,3,"x","content://t")).retire)
        }
    }

    @Test fun R04TheCutoffIsMidnightKstLessTheDaysNeverBeforeTheFirstPass() {
        val at=java.time.ZonedDateTime.of(2026,12,22,21,0,0,0,java.time.ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli()
        assertEquals(java.time.ZonedDateTime.of(2026,11,22,0,0,0,0,java.time.ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli(),LedgerRetire.cutoffFor(at,30))
        assertEquals(kr.callbrief.pipeline.FirstPass.FROM_MS,LedgerRetire.cutoffFor(at,90))
    }

    /** R1, R2 (9-2 #6): a cutoff stored in the store makes a new look at the folder leave the files before it alone (no queue
     * row, no remembered document), while a newer file is collected as before. */
    @Test fun R05AStoredCutoffKeepsOldFilesOutOfANewLook()=worker {
        val src=Source().apply{put("old1");put("old2");put("new",sample=2,modified=now-2*day)};val t=Time()
        store().use{s->s.initializeEmpty()
            s.pruneLedger(now)  // the prune's state table
            assertEquals(0L,s.retireCutoffMs())
            assertEquals(now-10*day,s.raiseRetireCutoff(now-10*day))
            session(s,src,t).use{n->stored(n,t)}
            val ids=rows("SELECT document_id FROM discovery_queue_rows").map { it["document_id"] }
            assertEquals(listOf("new"),ids)
            assertEquals(listOf("new"),rows("SELECT document_id FROM discovery_documents").map { it["document_id"] })
        }
    }

    /** R5: the cutoff is never lowered, and none at all reads as 0 (no table yet). */
    @Test fun R06TheCutoffIsNeverLowered()=worker {
        store().use{s->s.initializeEmpty()
            assertEquals(0L,s.retireCutoffMs())
            s.pruneLedger(now)
            s.raiseRetireCutoff(now-30*day)
            assertEquals(now-30*day,s.raiseRetireCutoff(now-60*day))
            assertEquals(now-30*day,s.retireCutoffMs())
            assertEquals(now-20*day,s.raiseRetireCutoff(now-20*day))
            assertEquals(now-20*day,s.retireCutoffMs())
        }
    }
}
