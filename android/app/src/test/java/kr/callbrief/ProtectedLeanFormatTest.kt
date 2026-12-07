package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.CoreException
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.callsummary.core.android.ProtectedDatabase
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** v5.2 (DESIGN_V8 13): the lean sealed format keeps every value and its SQLite type, opens a format-1 file, is smaller,
 * and its first write of a store state is proved by a round trip. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProtectedLeanFormatTest : ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val executor=Executors.newSingleThreadExecutor()
    private val name="lean-format-canary.db"
    private val schema="CREATE TABLE v(id INTEGER PRIMARY KEY,t TEXT,n INTEGER,r REAL,b BLOB,any_col);\n-- statement-break\nCREATE TRIGGER v_guard BEFORE DELETE ON v BEGIN SELECT RAISE(ABORT,'GUARD');END"
    private fun lean(on:Boolean,build:String="host1")=ProtectedDatabase.leanWrites(if(on) setOf(name) else emptySet(),build)
    private val st get()=ProtectedDatabase.leanStats(name)
    @Before fun prepare(){context=RuntimeEnvironment.getApplication();ShadowTextAtomicFile.failNext=false;ShadowTextAtomicFile.failedStage=null;lean(true)}
    @After fun stop(){lean(false);executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS))}
    private fun <T> io(f:()->T):T=try{executor.submit<T>{f()}.get(60,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw e.cause!!}
    private fun port()=AndroidSqlPort(context,name,schema.byteInputStream())
    private val sealed get()=ProtectedDatabase.file(context,name)
    private val texts=listOf("","007","123","-5","1e3","null","{\"s\":\"x\"}","a/b\\c\"d","content://x/tree/primary%3ARecordings","줄 바꿈 끝","탭\t개행\n","😀","[1,2]")
    private fun fill(p:AndroidSqlPort){
        texts.forEachIndexed { i,t -> p.execute("INSERT INTO v VALUES(?,?,?,?,?,?)",i+1,t,null,null,null,t) }
        val longs=listOf(0L,-1L,Long.MAX_VALUE,Long.MIN_VALUE,9_007_199_254_740_993L,2147483648L)
        longs.forEachIndexed { i,n -> p.execute("INSERT INTO v VALUES(?,?,?,?,?,?)",100+i,null,n,null,null,n) }
        listOf(0.0,-0.5,1.0,3.141592653589793,1e300).forEachIndexed { i,r -> p.execute("INSERT INTO v VALUES(?,?,?,?,?,?)",200+i,null,null,r,null,r) }
        p.execute("INSERT INTO v VALUES(?,?,?,?,?,?)",300,null,null,null,byteArrayOf(0,1,-1,47,92,34),byteArrayOf())
    }
    private fun dump(p:AndroidSqlPort)=p.query("SELECT id,t,typeof(t) AS tt,n,typeof(n) AS tn,r,typeof(r) AS tr,b,typeof(b) AS tb,any_col,typeof(any_col) AS ta FROM v ORDER BY id")
        .map { row -> row.mapValues { (_,v) -> if(v is ByteArray) v.toList() else v } }

    @Test fun L1EveryValueAndTypeComesBackFromTheLeanFile()=io{
        val before=port().use { fill(it);dump(it) }
        assertEquals(2,st.last)
        val after=port().use { dump(it) }
        assertEquals(before,after)
        port().use { p -> try{p.execute("DELETE FROM v");fail("trigger restored")}catch(_:RuntimeException){} }
    }

    @Test fun L2AFormatOneFileOpensAndTheNextWriteIsLeanAndSmaller()=io{
        lean(false)
        val before=port().use { fill(it);repeat(200){ i -> it.execute("INSERT INTO v VALUES(?,?,?,?,?,?)",1000+i,"content://ieum/tree/doc/$i",i,null,null,"x$i") };dump(it) }
        assertEquals(1,st.last);val oneBytes=sealed.length()
        lean(true)
        val proved=st.proved
        port().use { assertEquals(before,dump(it));it.execute("UPDATE v SET n=n WHERE id=1000") ;it.execute("INSERT INTO v(id,t) VALUES(5000,'new')") }
        assertEquals(2,st.last);assertEquals(proved+1,st.proved);assertTrue(File(sealed.path+".lean-proved").isFile);assertFalse(File(sealed.path+".lean-proof").exists())
        assertTrue("lean ${sealed.length()} < format 1 $oneBytes",sealed.length()<oneBytes*0.9)
        port().use { p -> assertEquals(before.size+1,dump(p).size);assertEquals("new",p.query("SELECT t FROM v WHERE id=5000").single()["t"]) }
        // And back: a store written lean still writes and reads format 1 when told to.
        lean(false)
        port().use { it.execute("INSERT INTO v(id,t) VALUES(5001,'one')") };assertEquals(1,st.last)
        lean(true)
        port().use { p -> assertEquals(before.size+2,dump(p).size) }
    }

    @Test fun L3TheProofRunsOncePerBuildAndNotForOtherStores()=io{
        val m=st.mismatches;val e=st.errors
        port().use { fill(it) };val proved=st.proved
        port().use { it.execute("INSERT INTO v(id,t) VALUES(9999,'x')") };assertEquals("same build: no second proof",proved,st.proved);assertEquals(2,st.last)
        lean(true,"host2");port().use { it.execute("INSERT INTO v(id,t) VALUES(9998,'y')") };assertEquals("new build: proved again",proved+1,st.proved)
        assertEquals(m,st.mismatches);assertEquals(e,st.errors)
        ProtectedDatabase.leanWrites(setOf("some-other.db"),"host2");port().use { it.execute("INSERT INTO v(id,t) VALUES(9997,'z')") };assertEquals(1,st.last)
    }

    /** Design v5.2 P1: a process of this build that died in the proof leaves "build:1"; the next process tries once more. */
    @Test fun L4AProofLeftHalfWayIsTriedOnceMoreInTheSameBuild()=io{
        lean(false);port().use { fill(it) }
        val marker=File(sealed.path+".lean-proof");marker.writeText("host3:1")
        lean(true,"host3");val proved=st.proved;val e=st.errors
        val before=port().use { it.execute("INSERT INTO v(id,t) VALUES(9996,'w')");dump(it) }
        assertEquals(2,st.last);assertEquals(proved+1,st.proved);assertEquals(e,st.errors);assertFalse(marker.exists())
        assertEquals(before,port().use { dump(it) })
    }

    /** Two tries in this build: that build writes format 1 (and keeps the marker); another build proves afresh. */
    @Test fun L5TwoFailedTriesKeepThisBuildOnFormatOneAndANewBuildProvesAgain()=io{
        lean(false);port().use { fill(it) }
        val marker=File(sealed.path+".lean-proof");marker.writeText("host5:2")
        lean(true,"host5");val e=st.errors;val proved=st.proved
        val before=port().use { it.execute("INSERT INTO v(id,t) VALUES(9995,'w')");dump(it) }
        assertEquals(1,st.last);assertEquals(e+1,st.errors);assertEquals(proved,st.proved);assertEquals("host5:2",marker.readText())
        assertEquals(before,port().use { dump(it) })
        lean(true,"host6")
        port().use { it.execute("INSERT INTO v(id,t) VALUES(9994,'v')") }
        assertEquals(2,st.last);assertEquals(proved+1,st.proved);assertFalse(marker.exists())
    }

    /** A marker without a build (the first v5.2 draft) counts as no try. */
    @Test fun L6AMarkerWithoutABuildIsNoTry()=io{
        lean(false);port().use { fill(it) }
        File(sealed.path+".lean-proof").writeText("")
        lean(true,"host7");val proved=st.proved
        port().use { it.execute("INSERT INTO v(id,t) VALUES(9993,'u')") }
        assertEquals(2,st.last);assertEquals(proved+1,st.proved)
        assertEquals(0,ProtectedDatabase.proofTries("","host7"));assertEquals(0,ProtectedDatabase.proofTries("host6:2","host7"))
        assertEquals(1,ProtectedDatabase.proofTries("host7:1","host7"));assertEquals(0,ProtectedDatabase.proofTries("host7:x","host7"))
    }

    /** Design v5.2 P4: the plain bytes of the last seal and the open, the format read, and the format-1 size counted on demand. */
    @Test fun L7TheNumbersForTheJudgement()=io{
        port().use { fill(it);assertEquals(2,st.last);val lean=st.plainBytes;assertTrue(lean>0)
            val one=ProtectedDatabase.formatOneBytes(name);assertTrue("format 1 $one > lean $lean",one>lean)
            assertEquals("nothing written",lean,st.plainBytes) }
        assertEquals("not open: none",-1L,ProtectedDatabase.formatOneBytes(name))
        port().use { assertEquals(2,st.opened);assertTrue(st.plainBytes>0) }
        lean(false);port().use { it.execute("INSERT INTO v(id,t) VALUES(9992,'t')");assertEquals(1,st.last) }
        port().use { assertEquals(1,st.opened) }
    }

    /** Real data over the line (no test seam): 9 rows of 1,000,000 '/' are about 9 MB in format 2 and 18 MB in format 1,
     * which writes each '/' as "\/" (13-1). Over the 16 MiB line in format 1 only. One transaction: one seal. */
    private val slashes="/".repeat(1_000_000)
    private fun overTheLine(p:AndroidSqlPort)=p.transaction { repeat(9) { i -> p.execute("INSERT INTO v(id,t) VALUES(?,?)",20_000+i,slashes) } }
    private fun refused(f:()->Unit) { try { f();fail("over the line in format 1 was written") } catch(e:CoreException) { assertEquals(ProtectedDatabase.CAPACITY_CODE,e.code) } }
    private fun withoutId(rows:List<Map<String,Any?>>,id:Long)=rows.filter { (it["id"] as Number).toLong()!=id }

    /** Design v5.2 P6: past the line, a fall-back to format 1 of a store read as (or last written as) format 2 writes format 2. */
    @Test fun L8OverTheLineInFormatOneAStoreReadAsFormatTwoWritesFormatTwo()=io{
        lean(true,"host8");port().use { fill(it);overTheLine(it) };assertEquals(2,st.last)
        val before=port().use { dump(it) };assertEquals(9,before.count { it["t"]==slashes })
        // The next process is told to write format 1 (explicit format 1; a dead proof, a lean error or no settings go the same way).
        lean(false,"host8");val forced=st.forced
        port().use { p -> assertEquals(2,st.opened);st.last=0
            p.execute("INSERT INTO v(id,t) VALUES(30000,'after')");assertEquals(2,st.last);assertEquals(forced+1,st.forced)
            // The same process after its own format-2 write (last 2), with the open format not known: format 2 again.
            st.opened=0;p.execute("INSERT INTO v(id,t) VALUES(30001,'again')");assertEquals(2,st.last);assertEquals(forced+2,st.forced) }
        port().use { p -> assertEquals(2,st.opened);val after=dump(p)
            assertEquals(before,withoutId(withoutId(after,30000L),30001L));assertEquals(before.size+2,after.size)
            assertEquals("after",p.query("SELECT t FROM v WHERE id=30000").single()["t"]) }
    }

    /** P6 and its marker: a round trip that did not match is kept as "<build>:mismatch"; a later process of that build reads it as
     * all tries used and refuses a write over the line (better stopped than changed values); another build proves afresh. */
    @Test fun L9AMismatchOfThisBuildRefusesOverTheLineAndANewBuildProvesAgain()=io{
        assertEquals(2,ProtectedDatabase.proofTries("host9:mismatch","host9"));assertEquals(0,ProtectedDatabase.proofTries("host9:mismatch","host10"))
        lean(true,"host9");port().use { fill(it);overTheLine(it) };assertEquals(2,st.last)
        val before=port().use { dump(it) }
        val marker=File(sealed.path+".lean-proof");marker.writeText("host10:mismatch")
        val forced=st.forced;val e=st.errors;val m=st.mismatches;val proved=st.proved
        lean(true,"host10")
        port().use { p -> assertEquals(2,st.opened);refused { p.execute("INSERT INTO v(id,t) VALUES(30002,'x')") } }
        assertEquals(e+1,st.errors);assertEquals(m,st.mismatches);assertEquals(forced,st.forced);assertEquals("host10:mismatch",marker.readText())
        lean(false,"host10")
        port().use { p -> st.last=0;refused { p.execute("INSERT INTO v(id,t) VALUES(30003,'x')") } }
        assertEquals(forced,st.forced);assertEquals(before,port().use { dump(it) })
        // Another build: the marker is not its own. Format 1 asked: forced to format 2; format 2 asked: proved afresh.
        lean(false,"host11");port().use { p -> st.last=0;p.execute("INSERT INTO v(id,t) VALUES(30004,'y')") };assertEquals(forced+1,st.forced);assertEquals(2,st.last)
        lean(true,"host11");port().use { it.execute("INSERT INTO v(id,t) VALUES(30005,'z')") }
        assertEquals(proved+1,st.proved);assertEquals(2,st.last);assertFalse(marker.exists())
        assertEquals(before.size+2,port().use { dump(it) }.size)
    }

    /** P6 leaves a store never format 2 in this process as it was: format 1 over the line is refused. */
    @Test fun L10AStoreNotFormatTwoInThisProcessIsRefusedAsBefore()=io{
        lean(false,"host12");port().use { fill(it) }
        val before=port().use { dump(it) };val forced=st.forced
        port().use { p -> assertEquals(1,st.opened);assertEquals(1,st.last);refused { overTheLine(p) } }
        assertEquals(forced,st.forced);assertEquals(before,port().use { dump(it) })
    }
}
