package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.callsummary.core.android.ProtectedDatabase
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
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
    @Before fun prepare(){context=RuntimeEnvironment.getApplication();ShadowTextAtomicFile.failNext=false;ShadowTextAtomicFile.failedStage=null;ProtectedDatabase.writeFormat(2)}
    @After fun stop(){ProtectedDatabase.writeFormat(2);executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS))}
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
        assertEquals(2,ProtectedDatabase.lastWrittenFormat())
        val after=port().use { dump(it) }
        assertEquals(before,after)
        port().use { p -> try{p.execute("DELETE FROM v");fail("trigger restored")}catch(_:RuntimeException){} }
    }

    @Test fun L2AFormatOneFileOpensAndTheNextWriteIsLeanAndSmaller()=io{
        ProtectedDatabase.writeFormat(1)
        val before=port().use { fill(it);repeat(200){ i -> it.execute("INSERT INTO v VALUES(?,?,?,?,?,?)",1000+i,"content://ieum/tree/doc/$i",i,null,null,"x$i") };dump(it) }
        assertEquals(1,ProtectedDatabase.lastWrittenFormat());val oneBytes=sealed.length()
        ProtectedDatabase.writeFormat(2)
        val proved=ProtectedDatabase.leanProved()
        port().use { assertEquals(before,dump(it));it.execute("UPDATE v SET n=n WHERE id=1000") ;it.execute("INSERT INTO v(id,t) VALUES(5000,'new')") }
        assertEquals(2,ProtectedDatabase.lastWrittenFormat());assertTrue(ProtectedDatabase.leanProved()>proved)
        assertTrue("lean ${sealed.length()} < format 1 $oneBytes",sealed.length()<oneBytes*0.9)
        port().use { p -> assertEquals(before.size+1,dump(p).size);assertEquals("new",p.query("SELECT t FROM v WHERE id=5000").single()["t"]) }
        // And back: a store written lean still writes and reads format 1 when told to.
        ProtectedDatabase.writeFormat(1)
        port().use { it.execute("INSERT INTO v(id,t) VALUES(5001,'one')") };assertEquals(1,ProtectedDatabase.lastWrittenFormat())
        ProtectedDatabase.writeFormat(2)
        port().use { p -> assertEquals(before.size+2,dump(p).size) }
    }

    @Test fun L3NoFallbackOnOrdinaryData()=io{
        val fallbacks=ProtectedDatabase.leanFallbacks()
        port().use { fill(it) };port().use { it.execute("INSERT INTO v(id,t) VALUES(9999,'x')") }
        assertEquals(fallbacks,ProtectedDatabase.leanFallbacks())
    }
}
