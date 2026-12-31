package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.CoreException
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.callsummary.core.android.ProtectedDatabase
import kr.co.callsummary.vault.*
import kr.co.ieum.discovery.DiscoveryTypes.*
import kr.callbrief.pipeline.DbStore
import kr.callbrief.pipeline.PhoneStatus
import kr.callbrief.pipeline.VaultPruneWork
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
        val docs=linkedMapOf<String,SourceDocument>();val bytes=hashMapOf<String,ByteArray>();var opens=0;val opened=mutableListOf<String>()
        /** Run once at the first folder check after a listing (the scan's grant check, before its page transaction). */
        var afterListing:(()->Unit)?=null;private var listed=false
        override fun checkSelected(){ if(listed) { listed=false;afterListing?.let { afterListing=null;it() } } }
        override fun inventory():SourceInventory { listed=true;return SourceInventory(docs.values.toList(),docs.keys.toSet(),true) }
        override fun stat(document:SourceDocument):SourceDocument {if(!bytes.containsKey(document.documentId))throw FileNotFoundException("SYNTHETIC_MISSING");return docs.getValue(document.documentId)}
        override fun excluded(document:SourceDocument)=false
        override fun checkReadable(document:SourceDocument){}
        override fun open(document:SourceDocument):InputStream {opens++;opened+=document.documentId;return ByteArrayInputStream(bytes.getValue(document.documentId))}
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
    /** A look at the folder on a store of its own, as the discovery work has (closing the session closes its store), so the
     * test's [s] (the prune's store, as VaultPruneWork's) stays open across several looks. [s] must be initialized. */
    @Suppress("UNUSED_PARAMETER")
    private fun session(s:GeneralLocalStore,source:Source,t:Time,fault:FaultHook=FaultHook {},revision:Long=1)=NativeDiscoverySession(store(),source,selected(source,revision),{JSONObject()},t,{now},true,config,fault)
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
            assertEquals(30,c.getInt("days"));assertEquals("counted from the newest recording (v5.7)",LedgerRetire.cutoffFor(now-2*day,30),c.getLong("cutoffMs"))
            assertEquals(4,c.getJSONObject("bySelection").getInt("current"));assertEquals(4,c.getJSONObject("bySelection").getInt("old"))
            assertEquals("three old files of the selection in force",3,c.getInt("eligible"));assertEquals(0,c.getInt("held"))
            assertEquals(3,c.getJSONObject("byAge").getInt("d30"));assertEquals(3,c.getJSONObject("byAge").getInt("d90"))
            assertEquals(2,c.getInt("scopes"));assertEquals(1,c.getInt("oldRoots"))
            assertEquals("the folder's three old files (the old selection shares the folder)",3,c.getInt("docs"))
            assertTrue(c.getLong("chars")>0);assertEquals(0,c.getInt("unreadable"))
            // C: the switches as they are, the rest of the selection in force, and what the prune adds.
            assertEquals(0,c.getInt("retireDays"));assertEquals(14,c.getInt("keepDays"));assertEquals(1,c.getInt("recent"));assertEquals(0,c.getInt("noMeta"))
            assertEquals(c.getJSONObject("bySelection").getInt("current"),c.getInt("eligible")+c.getInt("held")+c.getInt("recent")+c.getInt("noMeta"))
            assertEquals(kr.callbrief.pipeline.FirstPass.FROM_MS,c.getLong("storedCutoffMs"));assertTrue(c.isNull("copyWaitMs"));assertTrue(c.isNull("charsAfterRetire"))
            assertTrue(c.getLong("ms")>=0)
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

    private fun ledger()=listOf("source_versions","recordings").associateWith { count(it) }
    /** Three old files and one of two days ago, all stored; a row of an older selection of the same folder. */
    private fun oldFolder(s:GeneralLocalStore,src:Source,t:Time){
        src.put("a");src.put("b");src.put("c");src.put("new",sample=2,modified=now-2*day)
        session(s,src,t).use{n->stored(n,t)}
        session(s,src,t,revision=2).use{n->stored(n,t)}
    }

    /** R3-R6: switched on (30 days), one run copies the file first (copy_v57), raises the cutoff and deletes by key the
     * finished old rows of the selection in force, every row, header and policy row of the older selection and the old
     * document rows; the ledger (receipts, versions, recordings) stays. A second run changes nothing. */
    @Test fun R07SwitchedOnTheOldRowsGoAfterACopy()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            val kept=ledger();val bytesBefore=sealed.readBytes()
            val r=s.pruneLedger(now,null,retire(src,days=30,revision=2))
            assertNull(r.skipped)
            assertEquals("three old rows of the selection in force and four of the older one",7,r.deleted[LedgerPrune.QUEUE_ROWS])
            assertEquals(3,r.deleted[LedgerPrune.DOCUMENTS])
            assertEquals(LedgerPrune.COPY_MADE,r.copy);assertArrayEquals("the copy is the file before the retirement",bytesBefore,copy.readBytes())
            assertTrue(r.charsAfter<r.charsBefore)
            assertEquals("counted from the newest recording (v5.7)",LedgerRetire.cutoffFor(now-2*day,30),s.retireCutoffMs())
            assertEquals(listOf("new"),rows("SELECT document_id FROM discovery_queue_rows").map { it["document_id"] })
            assertEquals(listOf("new"),rows("SELECT document_id FROM discovery_documents").map { it["document_id"] })
            assertEquals(1,count("discovery_queue_roots"));assertEquals(1,count("discovery_policy_revisions"))
            assertEquals(kept,ledger())
            val again=s.pruneLedger(now,null,retire(src,days=30,revision=2))
            assertEquals(0,again.deleted[LedgerPrune.QUEUE_ROWS]);assertEquals(0,again.deleted[LedgerPrune.DOCUMENTS])
            assertEquals(LedgerPrune.COPY_KEPT,again.copy)
            // The heartbeat keeps the two new counts.
            val beat=DbStore.pruneHeartbeat(DbStore.pruneJson(r,now))!!.getJSONObject("deleted")
            assertEquals(7,beat.getInt(LedgerPrune.QUEUE_ROWS));assertEquals(3,beat.getInt(LedgerPrune.DOCUMENTS))
            // A row with open work stays, and so does everything after the cutoff.
            session(s,src,t,revision=2).use{n->recheck(n,t);assertEquals(listOf("new"),n.engine.rows().map { it.metadata.documentId })}
        }
    }

    /** R6: no copy can be made (storage full): the retirement waits (no cutoff, no deletion), the rest of the prune goes on;
     * three days on it runs without one. */
    @Test fun R08WithoutACopyTheRetirementWaits()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            s.pruneLedger(now) // the state table, as on the phone
            copy.delete();copy.parentFile!!.deleteRecursively();copy.parentFile!!.parentFile!!.mkdirs();copy.parentFile!!.writeText("blocked")
            val rowsBefore=count("discovery_queue_rows")
            for(at in listOf(now,now+3*day,now+10*day)) {
                val r=s.pruneLedger(at,null,retire(src,days=30,revision=2))
                assertEquals(0,r.deleted[LedgerPrune.QUEUE_ROWS] ?: 0);assertEquals(rowsBefore,count("discovery_queue_rows"));assertEquals(0L,s.retireCutoffMs())
                assertEquals("waiting since the first failure",now,r.copyWaitMs);assertEquals(now,checkNotNull(r.retire).getLong("copyWaitMs"))
            }
            assertTrue(copy.parentFile!!.delete())
            val r=s.pruneLedger(now+11*day,null,retire(src,days=30,revision=2))
            assertEquals(7,r.deleted[LedgerPrune.QUEUE_ROWS]);assertEquals(LedgerPrune.COPY_MADE,r.copy);assertNull(r.copyWaitMs)
            assertTrue(checkNotNull(r.retire).isNull("copyWaitMs"));assertTrue(r.retire!!.getLong("charsAfterRetire")>0)
        }
    }

    /** B: each switch has its copy. The 3-day keep first, the retirement days later: the retirement's first deletion still
     * comes after a copy of its own, made in that run. */
    @Test fun R12EachSwitchMakesItsOwnCopy()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            assertEquals(LedgerPrune.COPY_MADE,s.pruneLedger(now,null,retire(src,keep=3,revision=2)).copy)
            assertEquals(0L,s.retireCutoffMs())
            val second=s.pruneLedger(now+day,null,retire(src,keep=3,revision=2))
            assertNotEquals(LedgerPrune.COPY_MADE,second.copy)
            assertTrue(copy.delete())
            val bytesBefore=sealed.readBytes()
            val r=s.pruneLedger(now+2*day,null,retire(src,days=30,keep=3,revision=2))
            assertEquals(LedgerPrune.COPY_MADE,r.copy);assertArrayEquals(bytesBefore,copy.readBytes());assertEquals(7,r.deleted[LedgerPrune.QUEUE_ROWS])
        }
    }

    /** D: the switch moved from 30 to 60 days: the stored 30-day cutoff stays, and the counts use it as the deletion does. */
    @Test fun R13AWiderSwitchKeepsTheCutoffAndCountsByIt()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            s.pruneLedger(now,null,retire(src,days=30,revision=2))
            val cut=s.retireCutoffMs()
            val r=s.pruneLedger(now+day,null,retire(src,days=60,revision=2))
            val c=checkNotNull(r.retire)
            assertEquals(cut,c.getLong("cutoffMs"));assertEquals(cut,s.retireCutoffMs());assertEquals(cut,c.getLong("storedCutoffMs"))
            assertEquals(60,c.getInt("retireDays"));assertEquals(60,c.getInt("days"))
        }
    }

    /** E (R2): the prune runs after the look listed the folder (with the old cutoff) and before its page transaction: the
     * transaction reads the raised cutoff, and no retired row or document is made again. */
    @Test fun R14ARetirementBetweenTheListingAndThePageIsNotUndone()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            val kept=ledger();var ran=false
            src.afterListing={ ran=true;assertEquals(7,s.pruneLedger(now,null,retire(src,days=30,revision=2)).deleted[LedgerPrune.QUEUE_ROWS]) }
            session(s,src,t,revision=2).use{n->n.cycle(1,4)
                assertTrue(ran)
                assertEquals(listOf("new"),rows("SELECT document_id FROM discovery_queue_rows").map { it["document_id"] })
                assertEquals(listOf("new"),rows("SELECT document_id FROM discovery_documents").map { it["document_id"] })
                t.elapsed+=10;n.cycle(1,4)}
            assertEquals(listOf("new"),rows("SELECT document_id FROM discovery_queue_rows").map { it["document_id"] })
            assertEquals(kept,ledger())
        }
    }

    /** F: during a call nothing is counted either; the put-off mark does not replace a count of the same day. */
    @Test fun R15DuringACallTheCountWaits()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            val busy=s.pruneLedger(now,LedgerPrune.SKIP_IN_CALL,retire(src,days=30,revision=2))
            assertEquals(LedgerPrune.SKIP_IN_CALL,checkNotNull(busy.retire).getString("skipped"));assertEquals(8,count("discovery_queue_rows"))
            val real=DbStore.retireJson(checkNotNull(s.pruneLedger(now,null,retire(src,revision=2)).retire),now)
            val off=DbStore.retireJson(busy.retire!!,now+60_000)
            assertFalse(DbStore.takesRetire(real.toString(),off));assertTrue(DbStore.takesRetire(null,off))
            assertTrue(DbStore.takesRetire(off.toString(),real));assertTrue(DbStore.takesRetire(real.toString(),DbStore.retireJson(busy.retire!!,now+day)))
            assertEquals(LedgerPrune.SKIP_IN_CALL,DbStore.retireHeartbeat(off)!!.getString("skipped"))
        }
    }

    /** 9-3: the request of a stored version goes after 3 days with the switch at 3 (behind the same copy), after 14 without. */
    @Test fun R09TheThreeDayRequestKeep()=worker {
        val src=Source().apply{put()};val t=Time()
        store().use{s->s.initializeEmpty();session(s,src,t).use{n->stored(n,t)}
            assertEquals(0,s.pruneLedger(now+4*day).deleted[LedgerPrune.VERSIONS])
            val r=s.pruneLedger(now+4*day,null,retire(src,keep=3))
            assertEquals(1,r.deleted[LedgerPrune.VERSIONS]);assertFalse("no retirement keys with the retirement off",r.deleted.containsKey(LedgerPrune.QUEUE_ROWS))
            assertEquals(0L,s.retireCutoffMs());assertEquals(1,count("source_versions"))
        }
    }

    /** R8 ①-③: a retired file that is still in the folder, whose modified time alone changed, or that was renamed (a name
     * without a time) makes no new recording or version. ② is read again (its time is new) and stops at the same-content
     * receipt. */
    @Test fun R10ARetiredFileThatComesBackMakesNothingNew()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            s.pruneLedger(now,null,retire(src,days=30,revision=2))
            val kept=ledger();src.opened.clear()
            val old=setOf("a","b","c")
            // ① as it was
            session(s,src,t,revision=2).use{n->stored(n,t);recheck(n,t)}
            assertTrue(src.opened.none { it in old });assertEquals(listOf("new"),rows("SELECT document_id FROM discovery_queue_rows").map { it["document_id"] })
            // ③ renamed, a name without a time, the old modified time
            src.docs["a"]=src.docs.getValue("a").copy(name="renamed.wav")
            session(s,src,t,revision=2).use{n->stored(n,t)}
            assertTrue(src.opened.none { it in old });assertEquals(kept,ledger())
            // ② only its modified time changed (now new): read again, the same content, no new version
            src.docs["b"]=src.docs.getValue("b").copy(modified=now-day)
            session(s,src,t,revision=2).use{n->stored(n,t);stored(n,t)}
            assertTrue("read again: its time is new",src.opened.contains("b"));assertEquals(kept,ledger())
        }
    }

    /** R8 ④ (R2): the retirement runs while a look at the folder is under way (its listing taken before the cutoff rose):
     * the retired rows and documents are not made again, in this cycle or the next, and nothing new is stored. */
    @Test fun R11ARetirementDuringALookIsNotUndone()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            val kept=ledger()
            var ran=false
            src.put("newer",sample=5,modified=now-day)
            session(s,src,t,FaultHook { at -> if(at=="AFTER_SOURCE_READ" && !ran) { ran=true;s.pruneLedger(now,null,retire(src,days=30,revision=2)) } },revision=2).use{n->
                stored(n,t);stored(n,t);recheck(n,t)
            }
            assertTrue(ran)
            assertEquals(listOf("new","newer"),rows("SELECT document_id FROM discovery_queue_rows ORDER BY document_id").map { it["document_id"] })
            assertEquals(listOf("new","newer"),rows("SELECT document_id FROM discovery_documents ORDER BY document_id").map { it["document_id"] })
            assertEquals("only the newer file was added",kept.getValue("source_versions")+1,count("source_versions"))
        }
    }

    /** v5.7: the phone clock 60 days ahead when the prune runs: the cutoff stops at the newest recording less the days, and a
     * call recorded after the clock is right again is still collected. */
    @Test fun R16AClockThatRanAheadDoesNotRaiseTheCutoffPastTheNewestRecording()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            val r=s.pruneLedger(now+60*day,null,retire(src,days=30,revision=2))
            assertNull(r.skipped);assertEquals(7,r.deleted[LedgerPrune.QUEUE_ROWS])
            assertEquals(LedgerRetire.cutoffFor(now-2*day,30),s.retireCutoffMs())
            assertEquals("the counts use the line the deletion uses",s.retireCutoffMs(),checkNotNull(r.retire).getLong("cutoffMs"))
            src.put("next",sample=7,modified=now-day)
            session(s,src,t,revision=2).use{n->stored(n,t);stored(n,t)}
            assertEquals(listOf("new","next"),rows("SELECT document_id FROM discovery_queue_rows ORDER BY document_id").map { it["document_id"] })
        }
    }

    /** v7.1.1: the days are counted from the fifth newest recording, so up to four calls recorded while the clock ran ahead
     * do not raise the cutoff past the calls to come; with fewer than five recordings, from the newest. */
    @Test fun R21FourRecordingsOfAClockThatRanAheadDoNotCount()=worker {
        val src=Source();val t=Time()
        fun newest(source:Source)=port().use { p -> p.requireProtectedPersistence();LedgerRetire.newestMs(LedgerRetire.queue(p,setOf(LedgerRetire.ROWS)),retire(source)) }
        store().use{s->s.initializeEmpty()
            for(i in 1..4) src.put("ahead$i",sample=i,modified=now-i*day)
            session(s,src,t).use{n->repeat(3){stored(n,t)}};assertEquals(4,count("discovery_queue_rows"));assertEquals(now-day,newest(src))
            src.put("right",sample=9,modified=now-40*day)
            session(s,src,t).use{n->repeat(3){stored(n,t)}};assertEquals(5,count("discovery_queue_rows"));assertEquals(now-40*day,newest(src))
        }
    }

    /** v5.7: no recording time in the selection in force (its folder was never read): the cutoff is not raised. */
    @Test fun R17WithoutARecordingTimeTheCutoffIsNotRaised()=worker {
        val src=Source();val t=Time()
        store().use{s->s.initializeEmpty();oldFolder(s,src,t)
            s.pruneLedger(now,null,retire(src,days=30,revision=3))
            assertEquals(0L,s.retireCutoffMs())
        }
    }

    /** v5.7: why a recording stays in RETRY. The intake is cut off after the audio is sealed, the board moves on (a result is
     * applied), and from then on every try ends in the same conflict. The counts tell it: never stored, its intake open, the
     * code the queue keeps, and the board past the intake's. */
    @Test fun R18AnIntakeCutOffBeforeTheBoardMovedStaysInRetryAndIsCounted()=worker {
        val src=Source().apply{put("old");put("new",sample=2,modified=now-2*day)};val t=Time()
        store().use{s->s.initializeEmpty()
            var cut=0
            val broken=store { at -> if(at=="AFTER_ENCRYPT_BEFORE_JOURNAL" && cut++==0) throw IllegalStateException("SYNTHETIC_STOP") }
            // One file only at the first look, so the cut falls on the old one.
            val later=src.docs.remove("new")!!
            NativeDiscoverySession(broken,src,selected(src),{JSONObject()},t,{now},true,config,FaultHook {}).use{n->
                n.cycle(1,1);t.elapsed+=10;n.cycle(1,1)}
            assertTrue(cut>0);assertEquals(0,count("source_versions"))
            port().use{p->p.requireProtectedPersistence();p.transaction{p.execute("UPDATE board_state SET revision=revision+1");null}}
            src.docs["new"]=later
            session(s,src,t).use{n->repeat(3){stored(n,t)}
                val old=n.engine.rows().single { it.metadata.documentId=="old" }
                assertEquals(Status.RETRY,old.status);assertEquals("LOCAL_IO_FAILED",old.error);assertNotNull(old.pending);assertNull(old.current())}
            assertEquals("the other file is stored",1,count("source_versions"))
            val c=checkNotNull(s.pruneLedger(now,null,retire(src)).retire)
            for(k in listOf("held","heldNew","heldPending","retryNew","retryPending","retryVault","retryStale")) assertEquals(k,1,c.getInt(k))
            assertEquals("{\"LOCAL_IO_FAILED\":1}",c.getJSONObject("heldErr").toString());assertEquals("{\"LOCAL_IO_FAILED\":1}",c.getJSONObject("retryErr").toString())
            // How old it is: one over 60 days (its time is the file's, 2023-11-14).
            val age=DbStore.retireHeartbeat(DbStore.retireJson(c,now))!!
            assertEquals(1,age.getJSONObject("retryAge").getInt("d60"));assertEquals(1,LedgerRetire.RETRY_AGES.sumOf { age.getJSONObject("retryAge").getInt(it) })
            val days=(now-1_700_000_000_000L)/day;assertEquals(days,age.getLong("retryOldestDays"));assertEquals(days,age.getLong("retryNewestDays"))
        }
    }

    /** v5.7: the error counts hold fixed codes only, the eight most frequent and the rest as `other`; the heartbeat drops any
     * other key. */
    @Test fun R19TheErrorCountsAreCodesOnly() {
        fun row(e:String?)=Row().apply{error=e}
        val rows=(1..9).flatMap { n -> List(n) { row("CODE_$n") } }+row("통화 홍길동.m4a")+row("TEL_01012345678")+row(null)+row(null)
        val c=LedgerRetire.errCounts(rows)
        assertEquals(9,c.length());assertEquals(9,c.getInt("CODE_9"));assertEquals(2,c.getInt("CODE_2"))
        assertEquals("CODE_1, the two rows without an error and the two that are no codes",5,c.getInt("other"))
        assertEquals(rows.size,c.keys().asSequence().toList().sumOf { c.getInt(it) })
        val stored=JSONObject().put("retryNew",3).put("홍길동",1).put("retryErr",JSONObject(c.toString()).put("홍길동",1).put("TEL_01012345678",2).put("call 1.m4a",1)).put("heldErr","x")
        val beat=DbStore.retireHeartbeat(DbStore.retireJson(stored,now))!!
        assertEquals(c.toString(),JSONObject(beat.getJSONObject("retryErr").toString()).toString());assertEquals(0,beat.getJSONObject("heldErr").length())
        assertEquals(3,beat.getInt("retryNew"));assertTrue(beat.isNull("heldNew"));assertFalse(beat.has("홍길동"))
    }

    /** v5.7: a prune that ends in an exception (the queue's table cannot be read) leaves a code and is tried again an hour on;
     * nothing of it stays in the store. */
    @Test fun R20APruneThatThrowsLeavesACodeAndIsTriedAgain()=worker {
        val src=Source()
        store().use{s->s.initializeEmpty()
            port().use{p->p.requireProtectedPersistence();p.transaction{
                p.execute("DROP TABLE IF EXISTS discovery_queue_rows");p.execute("CREATE TABLE discovery_queue_rows(scope TEXT,document_id TEXT)");null}}
            for((n,days) in listOf(0,30).withIndex()) {
                val r=VaultPruneWork.guarded { s.pruneLedger(now,null,retire(src,days=days)) }
                assertTrue("${r.skipped}",r.skipped.orEmpty().startsWith(LedgerPrune.SKIP_ERROR+":"))
                assertTrue("one more run an hour on",VaultPruneWork.note(context,r,now))
                val set=SecureSettings(context).snapshot()
                assertEquals(r.skipped,DbStore.pruneHeartbeat(set.opt(DbStore.PRUNE))!!.getString("skipped"))
                assertFalse("not this build's first prune",set.has(DbStore.PRUNED_VERSION))
                assertEquals(n+1,JSONObject(set.getString(VaultPruneWork.RETRY_KEY)).getInt("n"))
                assertEquals("rolled back",0L,s.retireCutoffMs())
            }
        }
    }
}
