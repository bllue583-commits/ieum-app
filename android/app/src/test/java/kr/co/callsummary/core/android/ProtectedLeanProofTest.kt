package kr.co.callsummary.core.android

import android.content.Context
import kr.callbrief.DbFormat
import kr.callbrief.GeneralLocalStore
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.SecureSettings
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import kr.co.callsummary.core.CoreException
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

/** v5.2 review of P6·P7: the real mismatch flow (through the test-only round trip seam, [ProtectedDatabase.roundTripForTest]),
 * the proof before a forced format-2 write (L1), a forced write that fails otherwise (M2) and a process whose settings cannot
 * be read (M1). In this package for the package-visible seam and [ProtectedDatabase.leanBuild]. Generated data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProtectedLeanProofTest : ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val executor=Executors.newSingleThreadExecutor()
    private val name="lean-proof-canary.db"
    private val schema="CREATE TABLE v(id INTEGER PRIMARY KEY,t TEXT)"
    private fun lean(on:Boolean,build:String)=ProtectedDatabase.leanWrites(if(on) setOf(name) else emptySet(),build)
    private val st get()=ProtectedDatabase.leanStats(name)
    @Before fun prepare(){context=RuntimeEnvironment.getApplication();ShadowTextAtomicFile.failNext=false;ShadowTextAtomicFile.failedStage=null;ProtectedDatabase.roundTripForTest=null}
    @After fun stop(){ProtectedDatabase.roundTripForTest=null;ProtectedDatabase.leanWrites(emptySet(),"host");executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS))}
    private fun <T> io(f:()->T):T=try{executor.submit<T>{f()}.get(120,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw e.cause!!}
    private fun port()=AndroidSqlPort(context,name,schema.byteInputStream())
    private val sealed get()=ProtectedDatabase.file(context,name)
    private val marker get()=File(sealed.path+".lean-proof")
    private val provedTag get()=File(sealed.path+".lean-proved")
    private fun dump(p:AndroidSqlPort)=p.query("SELECT id,t FROM v ORDER BY id")
    private fun insert(p:AndroidSqlPort,id:Int)=p.execute("INSERT INTO v(id,t) VALUES(?,?)",id,"r$id")
    /** About 9 MB in format 2 and 18 MB in format 1 (each '/' is "\/" there): over the 16 MiB line in format 1 only. */
    private val slashes="/".repeat(1_000_000)
    private fun overTheLine(p:AndroidSqlPort)=p.transaction { repeat(9) { i -> p.execute("INSERT INTO v(id,t) VALUES(?,?)",20_000+i,slashes) } }
    private fun refused(f:()->Unit) { try { f();fail("over the line in format 1 was written") } catch(e:CoreException) { assertEquals(ProtectedDatabase.CAPACITY_CODE,e.code) } }
    private fun full()=ProtectedDatabase.capacityFailures(ProtectedDatabase.CAPACITY_TOTAL,name)

    /** L3: a round trip that does not match sends that write to format 1, is kept as "<build>:mismatch", refuses a write over
     * the line in the same build after the state is opened again (and with no build known), and another build proves afresh. */
    @Test fun aRoundTripThatDiffersIsKeptAndRefusesOverTheLineInThatBuildOnly()=io{
        lean(true,"seam0");port().use { insert(it,1) };assertEquals(2,st.last);assertEquals("seam0",provedTag.readText())
        ProtectedDatabase.roundTripForTest="";lean(true,"seamA");val m=st.mismatches;val proved=st.proved
        port().use { insert(it,2) }
        assertEquals("that write is format 1",1,st.last);assertEquals(m+1,st.mismatches);assertEquals(proved,st.proved)
        assertEquals("seamA:mismatch",marker.readText())
        ProtectedDatabase.roundTripForTest=null
        // seam0 is proved: the big rows go format 2 without a proof, and the marker of seamA stays.
        lean(true,"seam0");port().use { overTheLine(it) };assertEquals(2,st.last);assertEquals("seamA:mismatch",marker.readText())
        val before=port().use { dump(it) };val forced=st.forced
        lean(true,"seamA");port().use { p -> assertEquals(2,st.opened);refused { insert(p,3) } }
        lean(false,"seamA");port().use { p -> refused { insert(p,4) } }
        lean(false,"seamA");ProtectedDatabase.leanBuild="";port().use { p -> refused { insert(p,5) } }
        assertEquals(forced,st.forced);assertEquals(m+1,st.mismatches);assertEquals(before,port().use { dump(it) })
        lean(true,"seamB");port().use { insert(it,6) }
        assertEquals(proved+1,st.proved);assertEquals(2,st.last);assertFalse(marker.exists());assertEquals("seamB",provedTag.readText())
        assertEquals(before.size+1,port().use { dump(it) }.size)
    }

    /** L1: a forced format-2 write of a build not proved yet proves first (a mismatch refuses and is kept); a build whose proof
     * died twice writes without one. */
    @Test fun aForcedWriteIsProvedForThisBuildFirst()=io{
        lean(true,"f0");port().use { insert(it,1);overTheLine(it) };assertEquals(2,st.last)
        val before=port().use { dump(it) };val forced=st.forced;val proved=st.proved;val m=st.mismatches;val e=st.errors
        lean(false,"f1");port().use { insert(it,40_000) }
        assertEquals(2,st.last);assertEquals(forced+1,st.forced);assertEquals(proved+1,st.proved);assertEquals("f1",provedTag.readText());assertFalse(marker.exists())
        port().use { insert(it,40_001) };assertEquals("proved once per build",proved+1,st.proved);assertEquals(forced+2,st.forced)
        ProtectedDatabase.roundTripForTest="";lean(false,"f2")
        port().use { p -> refused { insert(p,40_002) } }
        assertEquals(m+1,st.mismatches);assertEquals(e,st.errors);assertEquals(forced+2,st.forced);assertEquals("f2:mismatch",marker.readText());assertEquals("f1",provedTag.readText())
        port().use { p -> refused { insert(p,40_003) } };assertEquals("no second proof",m+1,st.mismatches)
        marker.writeText("f3:2");lean(false,"f3")
        port().use { insert(it,40_004) }
        assertEquals(2,st.last);assertEquals(forced+3,st.forced);assertEquals(m+1,st.mismatches);assertEquals(proved+1,st.proved);assertEquals("f3:2",marker.readText())
        assertEquals("written without a proof: forced and errors both",e+1,st.errors)
        ProtectedDatabase.roundTripForTest=null
        assertEquals(before.size+3,port().use { dump(it) }.size)
    }

    /** M2: a forced write whose proof throws (an Exception) is refused as the full store it is (counted as before), counted as
     * an error and kept as "<build>:mismatch": the next write of that build is refused without a proof; another build proves
     * afresh. A size refusal inside is that refusal. */
    @Test fun aForcedWriteThatFailsOtherwiseIsCountedAndRefusedAsFull()=io{
        lean(true,"g0");port().use { insert(it,1);overTheLine(it) };assertEquals(2,st.last)
        val before=port().use { dump(it) };val forced=st.forced;val e=st.errors;val m=st.mismatches;val full=full()
        val row=ProtectedDatabase.capacityFailures(ProtectedDatabase.CAPACITY_ROW,name)
        ProtectedDatabase.roundTripForTest="TEXT_STORE_SNAPSHOT_FAILED";lean(false,"g1")
        port().use { p -> refused { insert(p,50_000) } }
        assertEquals(e+1,st.errors);assertEquals(full+1,full());assertEquals("g1:mismatch",marker.readText());assertEquals(forced,st.forced)
        assertEquals("not a proved mismatch",m,st.mismatches)
        port().use { p -> refused { insert(p,50_001) } }
        assertEquals("no proof again",e+1,st.errors);assertEquals(full+2,full());assertEquals("g1:mismatch",marker.readText());assertEquals(forced,st.forced)
        ProtectedDatabase.roundTripForTest=ProtectedDatabase.CAPACITY_CODE;lean(false,"g2")
        port().use { p -> refused { insert(p,50_002) } };assertEquals(e+1,st.errors);assertEquals(full+3,full())
        assertEquals(row,ProtectedDatabase.capacityFailures(ProtectedDatabase.CAPACITY_ROW,name))
        ProtectedDatabase.roundTripForTest=null;val proved=st.proved;lean(false,"g3")
        port().use { insert(it,50_003) }
        assertEquals(proved+1,st.proved);assertEquals("g3",provedTag.readText());assertEquals(forced+1,st.forced);assertEquals(2,st.last)
        assertEquals(before.size+1,port().use { dump(it) }.size)
    }

    /** M-a: on the normal path, a proof that throws sends that write to format 1; over the line the forced write in the same
     * write does not prove again ("<build>:1" goes straight to "<build>:mismatch", one error) and is refused. */
    @Test fun aProofThatThrowsOnTheNormalPathIsNotTriedAgainInTheSameWrite()=io{
        lean(true,"k0");port().use { insert(it,1);overTheLine(it) };assertEquals(2,st.last)
        val before=port().use { dump(it) };val forced=st.forced;val e=st.errors;val m=st.mismatches;val full=full()
        ProtectedDatabase.roundTripForTest="TEXT_STORE_SNAPSHOT_FAILED";lean(true,"k1")
        port().use { p -> refused { insert(p,60_000) } }
        assertEquals("one proof, one error",e+1,st.errors);assertEquals("k1:mismatch",marker.readText());assertEquals(m,st.mismatches)
        assertEquals(forced,st.forced);assertEquals(full+1,full());assertEquals("k0",provedTag.readText())
        ProtectedDatabase.roundTripForTest=null
        assertEquals(before,port().use { dump(it) })
    }

    /** M1: a process whose settings cannot be read still names its build where the call store opens, so a store read as
     * format 2 over the line in format 1 writes format 2 (no build known would refuse it). */
    @Test fun aProcessWhoseSettingsCannotBeReadStillWritesFormatTwoOverTheLine()=io{
        val gs=ProtectedDatabase.leanStats(GeneralLocalStore.DATABASE);val saved=intArrayOf(gs.last,gs.opened,gs.forced)
        val prefs=context.getSharedPreferences("private_settings",Context.MODE_PRIVATE)
        try {
            SecureSettings(context).update { it.put(DbFormat.KEY,2) }
            GeneralLocalStore.openPort(context).use { p -> p.execute("CREATE TABLE IF NOT EXISTS m1_probe(id INTEGER PRIMARY KEY,t TEXT)")
                p.transaction { repeat(9) { i -> p.execute("INSERT INTO m1_probe(id,t) VALUES(?,?)",i,slashes) } } }
            assertEquals(2,gs.last)
            assertTrue(prefs.edit().putString("state","unreadable").commit())
            assertTrue("settings cannot be read",runCatching { SecureSettings(context).snapshot() }.isFailure)
            // A new process: no format and no build put in force yet.
            ProtectedDatabase.leanWrites(emptySet(),"m1");ProtectedDatabase.leanBuild="";val forced=gs.forced
            GeneralLocalStore.openPort(context).use { p -> assertEquals(2,gs.opened);p.execute("INSERT INTO m1_probe(id,t) VALUES(100,'after')") }
            assertEquals(2,gs.last);assertEquals(forced+1,gs.forced)
            GeneralLocalStore.openPort(context).use { p -> assertEquals(10,(p.query("SELECT count(*) AS n FROM m1_probe").single()["n"] as Number).toInt()) }
        } finally { prefs.edit().remove("state").commit();gs.last=saved[0];gs.opened=saved[1];gs.forced=saved[2] }
    }

    /** 12/8 review: under the line too, a proof that throws an Exception is kept as "<build>:mismatch", not as one more try.
     * Before, a marker left by a process that died in its proof ("<build>:1") plus one throwing proof made "<build>:2", and a
     * later write over the line in the same open store (read as format 2) was written in format 2 without any proof. */
    @Test fun aProofThatThrowsUnderTheLineIsAMismatchNotATry()=io{
        lean(true,"n0");port().use { insert(it,1) };assertEquals(2,st.last)
        marker.writeText("n1:1")
        ProtectedDatabase.roundTripForTest="TEXT_STORE_SNAPSHOT_FAILED";lean(true,"n1")
        val e=st.errors;val m=st.mismatches;val forced=st.forced;val proved=st.proved
        port().use { p ->
            assertEquals(2,st.opened)
            insert(p,2)
            assertEquals("that write is format 1",1,st.last);assertEquals(e+1,st.errors);assertEquals(m,st.mismatches)
            assertEquals("n1:mismatch",marker.readText())
            ProtectedDatabase.roundTripForTest=null
            refused { overTheLine(p) }
        }
        assertEquals(forced,st.forced);assertEquals(proved,st.proved);assertEquals("n1:mismatch",marker.readText());assertEquals("n0",provedTag.readText())
        assertEquals("the refused rows are not there",listOf(1,2),port().use { dump(it) }.map { (it["id"] as Number).toInt() })
    }
}
