package kr.co.callsummary.core.android

import android.content.Context
import kr.callbrief.*
import kr.callbrief.pipeline.StatusLights
import kr.co.callsummary.core.CoreException
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** v5.8 (design v5.7 10절): the store's write line can be raised to 24 or 32 MiB; every build reads up to 32 MiB; a lowered
 * line or lost settings never stop a store that is already over it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProtectedLimitTest : ProtectedTextHostTestBase() {
    private lateinit var context:Context
    private val executor=Executors.newSingleThreadExecutor()
    private val name="limit-canary.db"
    private val mib=1024*1024
    private val st get()=ProtectedDatabase.leanStats(name)
    @Before fun prepare() { context=RuntimeEnvironment.getApplication();ShadowTextAtomicFile.failNext=false;ProtectedDatabase.leanWrites(emptySet(),"host") }
    @After fun stop() { ProtectedDatabase.plainLimit(name,16*mib);ProtectedDatabase.plainLimit(GeneralLocalStore.DATABASE,16*mib)
        ProtectedDatabase.leanWrites(emptySet(),"host");executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS)) }
    private fun <T> io(f:()->T):T=try{executor.submit<T>{f()}.get(180,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw e.cause!!}
    private fun port()=AndroidSqlPort(context,name,"CREATE TABLE v(id INTEGER PRIMARY KEY,t TEXT)".byteInputStream())
    /** One row is about 1 MB in format 2 and 2 MB in format 1. */
    private val slashes="/".repeat(1_000_000)
    private fun big(p:AndroidSqlPort,from:Int,n:Int)=p.transaction { repeat(n) { i -> p.execute("INSERT INTO v(id,t) VALUES(?,?)",from+i,slashes) } }
    private fun refused(f:()->Unit) { try { f();fail("over the line was written") } catch(e:CoreException) { assertEquals(ProtectedDatabase.CAPACITY_CODE,e.code) } }
    private fun ids(p:AndroidSqlPort)=p.query("SELECT id FROM v ORDER BY id").map { (it["id"] as Number).toInt() }

    @Test fun theLineIsNeverBelowTheStepTheStoreIsOn() {
        assertEquals(16*mib,ProtectedDatabase.lineFor(16*mib,-1));assertEquals(16*mib,ProtectedDatabase.lineFor(16*mib,16L*mib))
        assertEquals(24*mib,ProtectedDatabase.lineFor(16*mib,16L*mib+1));assertEquals(24*mib,ProtectedDatabase.lineFor(16*mib,24L*mib))
        assertEquals(32*mib,ProtectedDatabase.lineFor(16*mib,24L*mib+1));assertEquals(24*mib,ProtectedDatabase.lineFor(24*mib,5L))
        assertEquals(32*mib,ProtectedDatabase.lineFor(32*mib,20L*mib))
        for(bad in listOf(0,8*mib,20*mib,33*mib)) try { ProtectedDatabase.plainLimit(name,bad);fail("$bad") } catch(_:CoreException) {}
    }

    @Test fun aRaisedLineTakesMoreAndALoweredOneStopsNothing()=io {
        port().use { p -> refused { big(p,1,9) };assertTrue(ids(p).isEmpty())
            ProtectedDatabase.plainLimit(name,24*mib);big(p,1,9);assertTrue("${st.plainBytes}",st.plainBytes>16L*mib)
            refused { big(p,100,4) };assertEquals((1..9).toList(),ids(p)) }
        // Lowered (or the settings lost): the store opens, goes on being written, and is refused only at the end of its step.
        ProtectedDatabase.plainLimit(name,16*mib)
        port().use { p -> assertEquals((1..9).toList(),ids(p));p.execute("INSERT INTO v(id,t) VALUES(50,'after')")
            refused { big(p,100,4) }
            // Once it is under the lowered line again, that line holds.
            p.execute("DELETE FROM v WHERE id<=5");assertTrue(st.plainBytes<16L*mib)
            refused { big(p,100,5) };assertEquals(listOf(6,7,8,9,50),ids(p)) }
        port().use { p -> assertEquals(listOf(6,7,8,9,50),ids(p)) }
    }

    /** The last state is remembered by its hash: the same content is not written again, changed content is, and a file changed
     * from outside still holds the store. */
    @Test fun theLastStateIsKnownByItsHash()=io {
        val file=ProtectedDatabase.file(context,name)
        port().use { p -> p.execute("INSERT INTO v VALUES(1,'a')");val first=file.readBytes()
            p.execute("UPDATE v SET t='a' WHERE id=1");assertArrayEquals("same content, same file",first,file.readBytes())
            p.execute("UPDATE v SET t='b' WHERE id=1");assertFalse(first.contentEquals(file.readBytes()))
            file.writeBytes(first)
            try { p.execute("UPDATE v SET t='c' WHERE id=1");fail("changed from outside") } catch(e:CoreException) { assertEquals("TEXT_STORE_EXTERNAL_CHANGE_REQUIRES_REVIEW",e.code) }
        }
        port().use { p -> assertEquals("a",p.query("SELECT t FROM v").single()["t"]) }
    }

    @Test fun onlyAnExplicitLimitChangesItAndTheShareFollows() {
        val s=SecureSettings(context)
        DbLimit.load(s.snapshot());assertEquals(16,DbLimit.mib());assertEquals(75,StatusLights.dbPercent(12L*mib,null))
        DbLimit.apply(s,"""{"db":{"format":1,"limitMiB":24}}""");assertEquals(24,DbLimit.mib());assertEquals(50,StatusLights.dbPercent(12L*mib,null))
        for(text in listOf(null,"","{}","""{"db":{"format":1}}""","""{"db":{"limitMiB":20}}""","""{"db":{"limitMiB":"32"}}""","""{"db":{"limitMiB":32.0}}"""))
            { DbLimit.apply(s,text);assertEquals("kept for $text",24,DbLimit.mib()) }
        // A new process: the store's one opening place puts the stored line in force.
        ProtectedDatabase.plainLimit(GeneralLocalStore.DATABASE,16*mib);DbFormat.loadFrom(context);assertEquals(24,DbLimit.mib())
        assertEquals(24,DbFormat.heartbeat().getInt("limitMiB"))
        DbLimit.apply(s,"""{"db":{"limitMiB":16}}""");assertEquals(16,DbLimit.mib())
        assertEquals("rows still count",40,StatusLights.dbPercent(1L*mib,40_000))
    }
}
