package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.callsummary.vault.*
import kr.co.ieum.discovery.DiscoveryTypes.*
import kr.callbrief.pipeline.DbStore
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
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Old recordings given up ([OldIntakes]) on the real protected SQL, host JCE vault and production discovery sink: which are
 * given up, that none comes back, and that only their own sealed copies go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class OldIntakesTest {
    private val now=Instant.parse("2026-11-13T02:00:00Z").toEpochMilli()
    private val day=86_400_000L
    private lateinit var context:Context
    private val io=Executors.newSingleThreadExecutor()
    private fun <T> worker(action:()->T):T=try{io.submit<T>{action()}.get(180,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw e.cause!!}
    private lateinit var keys:NativeAutomaticDiscoveryTest.Keys
    private class Time(var wall:Long):Clock {var elapsed=0L;override fun now()=Moment("host_boot_1",elapsed,wall+elapsed)}
    private class Source:SelectedRecordingSource {
        override val explicitlySyntheticScope=true
        override val rootUri="content://ieum.synthetic/tree/chosen"
        val docs=linkedMapOf<String,SourceDocument>();val bytes=hashMapOf<String,ByteArray>();var opens=0
        var grant=true;val excluded=mutableSetOf<String>();var onOpen:()->Unit={}
        override fun checkSelected(){check(grant){"SELECTED_FOLDER_READ_GRANT_REQUIRED"}}
        override fun inventory()=SourceInventory(docs.values.toList(),docs.keys.toSet(),true)
        override fun stat(document:SourceDocument):SourceDocument {checkSelected();return docs[document.documentId] ?: throw FileNotFoundException("SYNTHETIC_MISSING")}
        override fun excluded(document:SourceDocument)=document.documentId in excluded
        override fun checkReadable(document:SourceDocument){checkSelected();check(document.documentId !in excluded){"EXCLUDED_BEFORE_READ"}}
        override fun open(document:SourceDocument):InputStream {checkReadable(document);opens++;onOpen();return ByteArrayInputStream(bytes.getValue(document.documentId))}
        /** A recording made at [at], named as the phone's recorder does. */
        fun put(id:String,at:Long,sample:Int=id.hashCode() and 0xfff,modified:Long=at) {
            val b=ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN).apply{put("RIFF".toByteArray());putInt(44);put("WAVEfmt ".toByteArray());putInt(16);putShort(1);putShort(1);putInt(8000);putInt(16000);putShort(2);putShort(16);put("data".toByteArray());putInt(8);repeat(4){putShort(sample.toShort())}}.array()
            bytes[id]=b;docs[id]=SourceDocument(id,"$rootUri/document/$id","SYNTHETIC_${NAME.format(Instant.ofEpochMilli(at))}.wav",b.size.toLong(),"audio/wav",modified,false)
        }
        companion object { val NAME:DateTimeFormatter=DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneId.of("Asia/Seoul")) }
    }
    private val config=Config(10,10000,kr.co.ieum.discovery.DiscoveryTypes.Config.RECHECK_MS,25_000_000,50)
    @Before fun fresh(){context=RuntimeEnvironment.getApplication();IeumApplication.shutdown()
        listOf("protected-databases-v1","local-recordings-v2","protected-databases-prune-copy-v1").forEach { File(context.noBackupFilesDir,it).deleteRecursively() }
        ShadowTextKeys.KEYS.clear();ShadowTextKeys.CREATES.set(0);ShadowTextKeys.deny=false;ShadowTextAtomicFile.failNext=false;keys=NativeAutomaticDiscoveryTest.Keys()}
    @After fun done(){io.shutdown();assertTrue(io.awaitTermination(5,TimeUnit.SECONDS))}

    private fun store(wall:Long=now,fault:(String)->Unit={})=GeneralLocalStore(context,{c->
        val root=c.noBackupFilesDir.toPath().resolve("audio-vault-v2")
        GeneralLocalStore.VaultAccess(EncryptedAudioVault(root,keys,{p->FileChannel.open(p,StandardOpenOption.READ).use{it.force(true)}}),root,keys::create)
    },{wall},fault)
    private fun selected(src:Source,revision:Long=1)=Selection(GeneralLocalStore.OWNER+"_synthetic",src.rootUri,revision)
    /** Two looks at the folder; the queue's rows by document id afterwards. */
    private fun look(src:Source,t:Time,rules:JSONObject=JSONObject(),revision:Long=1,fault:(String)->Unit={}):Map<String,Row> {
        val s=store(t.wall,fault);if(s.setupState()=="EMPTY")s.initializeEmpty()
        return NativeDiscoverySession(s,src,selected(src,revision),{rules},t,{t.wall},true,config).use { n->repeat(2){n.cycle(1,32);t.elapsed+=20};n.engine.rows().associateBy { it.metadata.documentId } }
    }
    private fun rows(sql:String)=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql")).use{it.requireProtectedPersistence();it.query(sql)}
    private fun count(table:String)=rows("SELECT * FROM $table").size
    private fun port()=AndroidSqlPort(context,GeneralLocalStore.DATABASE,context.assets.open("call_core_schema.sql"))
    private fun sql(text:String) { port().use { p -> p.requireProtectedPersistence();p.transaction { p.execute(text);null } } }
    private fun boardMoves()=sql("UPDATE board_state SET revision=revision+1")
    private val vaultDir get()=File(context.noBackupFilesDir,"local-recordings-v2/audio-vault-v2")
    private fun files()=vaultDir.list()!!.filter { it.endsWith(".vault") }.toSet()
    private fun end(src:Source,wall:Long=now)=store(wall).use { it.endOldIntakes(src,wall) }
    /** The files of [src] are sealed and noted but never attached, the board moves on, and a call of yesterday is stored. */
    private fun stuck(src:Source,t:Time) {
        look(src,t) { at -> if(at=="AFTER_REF_JOURNAL_BEFORE_ATTACH") throw IllegalStateException("SYNTHETIC_STOP") }
        assertEquals(0,count("recordings"));assertEquals(src.docs.size,files().size);boardMoves()
        src.put("yesterday",now-day);assertEquals(Status.STORED,look(src,t).getValue("yesterday").status)
    }

    /** The whole way: given up in the first run, let go by the discovery, sealed copies and ledger lines gone in the next. The
     * folder, the stored call's sealed file and a file nobody noted stay. */
    @Test fun O01OldOnesAreGivenUpAndTheirSealedCopiesGo()=worker {
        val src=Source().apply{put("a",now-20*day);put("b",now-40*day)};val t=Time(now)
        stuck(src,t);val folder=src.bytes.mapValues { it.value.copyOf() };val docs=src.docs.toMap()
        assertEquals("still to be tried",Status.RETRY,look(src,t).getValue("a").status)
        val junk=File(vaultDir,"%064x.vault".format(7)).apply { writeText("broken") }
        val first=end(src)
        assertEquals(OldIntakes.Result(givenUp=2,fresh=2,fuse=0,dropped=0,failed=0,held=0,waiting=2,open=0,other=1),first)
        assertEquals(4,files().size)
        src.opens=0;val q=look(src,t);assertEquals("not read again",0,src.opens)
        for(id in listOf("a","b")) { assertEquals(Status.HELD_EXCLUDED,q.getValue(id).status);assertNull(q.getValue(id).pending) }
        val second=end(src)
        assertEquals(OldIntakes.Result(givenUp=2,fresh=0,fuse=0,dropped=2,failed=0,held=0,waiting=0,open=0,other=1),second)
        assertEquals(setOf(junk.name,rows("SELECT ciphertext_sha256 FROM vault2_refs").single()["ciphertext_sha256"].toString()+".vault"),files())
        assertEquals(0,rows("SELECT * FROM vault2_pending WHERE completed=0").size)
        store().use { s -> assertEquals("their requests go with the prune",2,s.pruneLedger(now).deleted[LedgerPrune.REQUESTS]) }
        assertEquals(1,count("discovery_intake_requests"))
        store().use { s -> val r=rows("SELECT recording_id FROM vault2_refs").single()["recording_id"].toString();s.encrypted.verify(s.encrypted.reference(r,1)) }
        val third=end(src);assertEquals(0,third.fresh+third.dropped+third.failed)
        assertEquals(docs,src.docs);folder.forEach { (id,b) -> assertArrayEquals(b,src.bytes[id]) }
    }

    /** Every way a file comes to be looked at again: none brings a recording given up back. */
    @Test fun O02NothingBringsOneBack()=worker {
        val at=now-20*day;val src=Source().apply{put("a",at)};val t=Time(now);val rules=JSONObject()
        stuck(src,t);assertEquals(1,end(src).fresh);src.opens=0
        fun held(why:String,revision:Long=1) { repeat(2) { look(src,t,rules,revision) }
            assertEquals(why,0,src.opens);assertEquals(why,1,count("recordings"));assertEquals(why,1,count("vault2_refs")) }
        held("as it is")
        rules.put("personalAliasDisabled",true);held("a privacy setting")
        src.put("a",at,sample=9,modified=now-day);held("a changed file")
        val doc=src.docs.remove("a")!!;assertEquals(Status.MISSING_ALIAS,look(src,t,rules).getValue("a").status)
        src.docs["a"]=doc;held("gone and back")
        t.wall=now-10*day;held("a clock set back");t.wall=now
        // A new selection of the same folder: only the stored call is known to it.
        look(src,t,rules,revision=2);look(src,t,rules,revision=2)
        assertEquals(1,count("recordings"));assertEquals("no row is even made",setOf("yesterday"),look(src,t,rules,revision=2).keys)
    }

    /** Before it is given up, a changed privacy setting drops the queue's own note of the intake; it is found all the same. */
    @Test fun O03OneWhoseQueueRowForgotItsIntakeIsFound()=worker {
        val src=Source().apply{put("a",now-20*day)};val t=Time(now);stuck(src,t)
        store().use { s -> NativeDiscoverySession(s,src,selected(src),{JSONObject().put("personalAliasDisabled",true)},t,{now},true,config).use { n ->
            n.engine.scanPage();assertNull(n.engine.rows().single { it.metadata.documentId=="a" }.pending) } }
        assertEquals(1,end(src).fresh)
        look(src,t,JSONObject().put("personalAliasDisabled",true));assertEquals(1,count("recordings"))
    }

    /** One new file sealed and noted, then cut off, and not tried again in the same pass. */
    private fun cut(src:Source,t:Time,rules:JSONObject=JSONObject()) {
        var ran=0
        NativeDiscoverySession(store(t.wall) { at -> if(at=="AFTER_REF_JOURNAL_BEFORE_ATTACH") { ran++;throw IllegalStateException("SYNTHETIC_STOP") } },
            src,selected(src),{rules},t,{t.wall},true,config).use { n -> repeat(2) { n.cycle(1,1);t.elapsed+=20 } }
        assertEquals(1,ran)
    }
    /** Kept: under 14 days (also while the phone's clock runs ahead, or a call was recorded under such a clock), and a board
     * that did not move. */
    @Test fun O04WhatCanStillGetInIsNotGivenUp()=worker {
        val src=Source().apply{put("yesterday",now-day);put("future",now+30*day,modified=now-day)};val t=Time(now)
        look(src,t);assertEquals(2,count("recordings"))
        src.put("young",now-13*day);cut(src,t);boardMoves()
        val r=end(src);assertEquals("under 14 days",0,r.fresh);assertEquals(1,r.open)
        assertEquals("a clock a year ahead",0,end(src,now+365*day).fresh)
        assertEquals(Status.STORED,look(src,t).getValue("young").status)
        src.put("old",now-20*day);cut(src,t)
        val o=end(src);assertEquals("the board did not move",0,o.fresh);assertEquals(1,o.open)
        t.wall+=2*day;assertEquals("its next try",Status.STORED,look(src,t).getValue("old").status)
    }

    /** A file with a refused intake and a newer one that can still be attached is not given up until that one is refused too. */
    @Test fun O09ANewerIntakeOfTheSameFileCounts()=worker {
        val src=Source().apply{put("a",now-20*day)};val t=Time(now);stuck(src,t)
        val rules=JSONObject().put("personalAliasDisabled",true)
        assertNull("the changed setting drops the first intake",look(src,t,rules).getValue("a").pending)
        t.wall+=day+1000;cut(src,t,rules)
        assertEquals(2,rows("SELECT * FROM vault2_pending WHERE completed=0").size)
        assertEquals(0,end(src,t.wall).fresh)
        boardMoves();assertEquals(1,end(src,t.wall).fresh)
        look(src,t,rules);assertEquals("both sealed copies",2,end(src,t.wall).dropped);assertEquals(1,count("recordings"));assertEquals(1,files().size)
    }

    /** A sealed copy that may be the only one stays: the original gone, the folder not readable, another file of the same name
     * and place (other size, or the same size and other sound), a contact excluded, no folder at all. With the original back,
     * it goes. */
    @Test fun O05ACopyWhoseOriginalIsNotConfirmedStays()=worker {
        val at=now-20*day;val src=Source().apply{put("a",at)};val t=Time(now);stuck(src,t);assertEquals(1,end(src).fresh)
        val doc=src.docs.getValue("a");val bytes=src.bytes.getValue("a")
        fun stays(why:String) { val r=end(src);assertEquals(why,0,r.dropped);assertEquals(why,1,r.held);assertEquals(why,1,r.waiting);assertEquals(why,2,files().size) }
        look(src,t);src.docs.remove("a");stays("gone, though the last look saw it");look(src,t);stays("gone");src.docs["a"]=doc
        src.grant=false;stays("no folder access");src.grant=true
        src.docs["a"]=doc.copy(size=doc.size+2);stays("another size");src.docs["a"]=doc.copy(size=-1);stays("size not known");src.docs["a"]=doc
        src.bytes["a"]=bytes.copyOf().also { it[it.lastIndex]=(it.last()+1).toByte() };stays("other sound");src.bytes["a"]=bytes.copyOf(48);stays("cut short");src.bytes["a"]=bytes
        src.excluded+="a";src.opens=0;stays("an excluded contact");assertEquals("nor is it read",0,src.opens);src.excluded.clear()
        assertEquals("no folder",0,store().use { it.endOldIntakes(null,now) }.dropped)
        assertEquals(1,end(src).dropped);assertEquals(1,files().size)
    }

    /** A contact excluded before the give-up: the run that gives the file up never deletes its copy, and later ones neither while
     * it is excluded. */
    @Test fun O10OneExcludedBeforeItIsGivenUp()=worker {
        val src=Source().apply{put("a",now-20*day)};val t=Time(now);stuck(src,t)
        src.excluded+="a";assertEquals(Status.HELD_EXCLUDED,look(src,t).getValue("a").status)
        val first=end(src);assertEquals(1,first.fresh);assertEquals(0,first.dropped+first.held);assertEquals(2,files().size)
        val next=end(src);assertEquals(0,next.dropped);assertEquals(1,next.held);assertEquals(2,files().size)
    }

    /** A noted file that a reference names is never deleted, whatever else says it may go. */
    @Test fun O11AReferencedFileStays()=worker {
        val src=Source().apply{put("a",now-20*day)};val t=Time(now);stuck(src,t);assertEquals(1,end(src).fresh)
        val stored=rows("SELECT ciphertext_sha256 FROM vault2_refs").single()["ciphertext_sha256"].toString()
        sql("UPDATE vault2_pending SET ciphertext_sha256='$stored' WHERE completed=0")
        assertEquals(0,end(src).dropped);assertTrue("$stored.vault" in files());assertEquals(2,files().size)
        val recording=rows("SELECT recording_id FROM ${OldIntakes.TABLE}").single()["recording_id"].toString()
        store().use { s -> try { s.encrypted.dropGivenUp(recording,stored);fail("a referenced file") } catch(e:VaultException) { assertEquals("IMMUTABLE_VAULT_REFERENCE",e.code) } }
        assertTrue("$stored.vault" in files())
    }

    /** 201 at once: nothing is given up and the count is shown; 200 are. */
    @Test fun O12TooManyAtOnceGiveNothingUp()=worker {
        val src=Source().apply{put("a",now-20*day)};val t=Time(now);stuck(src,t)
        val pending=rows("SELECT * FROM vault2_pending WHERE completed=0").single();val request=rows("SELECT * FROM discovery_intake_requests WHERE document_id='a'").single()
        port().use { p -> p.requireProtectedPersistence();p.transaction { for(i in 1..OldIntakes.FUSE) for((table,row) in listOf("vault2_pending" to pending+("event_id" to "copy$i"),
            "discovery_intake_requests" to request+("operation_id" to "copy$i")+("document_id" to "copy$i")))
            p.execute("INSERT INTO $table(${row.keys.joinToString(",")}) VALUES(${row.keys.joinToString(",") { "?" }})",*row.values.toTypedArray());null } }
        val r=end(src);assertEquals(0,r.fresh);assertEquals(0,r.givenUp);assertEquals(OldIntakes.FUSE+1,r.fuse);assertEquals(0,r.dropped)
        sql("DELETE FROM vault2_pending WHERE event_id='copy1'")
        val s=end(src);assertEquals(OldIntakes.FUSE,s.fresh);assertEquals(0,s.fuse)
    }

    /** While the original is read, the store is free: another thread writes to it and the vault answers. */
    @Test fun O13NothingIsLockedWhileTheOriginalIsRead()=worker {
        val src=Source().apply{put("a",now-20*day)};val t=Time(now);stuck(src,t);end(src)
        val other=Executors.newSingleThreadExecutor();var ran=0
        src.onOpen={ ran++;other.submit { boardMoves();store().use { it.vaultCounts();it.encrypted.initializationInspection() } }.get(20,TimeUnit.SECONDS) }
        try { assertEquals(1,end(src).dropped) } finally { src.onOpen={};other.shutdownNow() }
        assertEquals(1,ran)
    }

    /** Given up while its intake runs, right before the attach: nothing is attached, and nothing refers to a deleted file. */
    @Test fun O06GivenUpDuringItsIntake()=worker {
        val src=Source().apply{put("yesterday",now-day)};val t=Time(now);look(src,t);src.put("a",now-20*day)
        var ran=0
        look(src,t) { at -> if(at=="AFTER_REF_JOURNAL_BEFORE_ATTACH" && ran++==0) { boardMoves();assertEquals(1,end(src).fresh) } }
        assertTrue(ran>0);assertEquals(1,count("recordings"));assertEquals(1,count("vault2_refs"))
        look(src,t);assertEquals(1,end(src).dropped);assertEquals(1,files().size)
        assertEquals(rows("SELECT ciphertext_sha256 FROM vault2_refs").single()["ciphertext_sha256"].toString()+".vault",files().single())
    }

    /** At most [OldIntakes.DROP_A_RUN] sealed copies a run; a copy already gone (a run cut off) only ends its ledger line. */
    @Test fun O07AFewARunAndAgainAfterACut()=worker {
        val src=Source();for(i in 1..32) src.put("old%02d".format(i),now-(20+i)*day);val t=Time(now)
        look(src,t) { at -> if(at=="AFTER_REF_JOURNAL_BEFORE_ATTACH") throw IllegalStateException("SYNTHETIC_STOP") }
        while(files().size<32) look(src,t) { at -> if(at=="AFTER_REF_JOURNAL_BEFORE_ATTACH") throw IllegalStateException("SYNTHETIC_STOP") }
        boardMoves();src.put("yesterday",now-day);look(src,t)
        assertEquals(32,end(src).fresh);look(src,t)
        val noted=rows("SELECT ciphertext_sha256 FROM vault2_pending WHERE completed=0 ORDER BY event_id").first()["ciphertext_sha256"].toString()
        assertTrue(File(vaultDir,"$noted.vault").delete())
        assertEquals("one was gone",29,end(src).dropped)
        val r=end(src);assertEquals(2,r.dropped);assertEquals(0,r.waiting);assertEquals(1,files().size)
    }

    /** The heartbeat's numbers: as counted, and null when the step did not run. */
    @Test fun O08TheHeartbeatHoldsNumbersOnly() {
        val r=OldIntakes.Result(givenUp=88,fresh=3,fuse=0,dropped=30,failed=1,held=5,waiting=57,open=2,other=4)
        val beat=DbStore.vaultHeartbeat(DbStore.vaultJson(500,63,now,r).put("홍길동",1).toString())!!
        assertEquals(listOf(88L,3L,0L,30L,1L,5L,57L,2L,4L),listOf("givenUp","givenUpNew","fuse","dropped","dropFailed","dropHeld","looseGivenUp","looseOpen","looseOther").map { beat.getLong(it) })
        assertFalse(beat.has("홍길동"))
        val without=DbStore.vaultHeartbeat(DbStore.vaultJson(500,63,now).toString())!!
        assertTrue(without.isNull("givenUp"));assertEquals(63L,without.getLong("loose"))
    }
}
