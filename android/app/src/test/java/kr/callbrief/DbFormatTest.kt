package kr.callbrief

import kr.co.callsummary.core.android.ProtectedDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Design v5.2 P2 and P4: only an explicit db.format changes the stored format; the heartbeat's totals add up over processes
 * without counting twice, and the format-1 size is counted at most once a day while the store writes format 2. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DbFormatTest : ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val st get()=ProtectedDatabase.leanStats(GeneralLocalStore.DATABASE)
    private var saved=IntArray(6);private var savedBytes=-1L
    @Before fun keep() { saved=intArrayOf(st.last,st.opened,st.proved,st.mismatches,st.errors,st.forced);savedBytes=st.plainBytes;DbFormat.resetForHost() }
    @After fun back() { st.last=saved[0];st.opened=saved[1];st.proved=saved[2];st.mismatches=saved[3];st.errors=saved[4];st.forced=saved[5];st.plainBytes=savedBytes
        DbFormat.resetForHost();ProtectedDatabase.leanWrites(emptySet(),"host") }

    @Test fun onlyAnExplicitFormatChangesIt() {
        val s=SecureSettings(app)
        DbFormat.apply(s,"""{"db":{"format":2}}""");assertEquals(2,s.snapshot().optInt(DbFormat.KEY))
        for(text in listOf(null,"","not json","{}","""{"db":{}}""","""{"db":{"format":3}}""","""{"db":{"format":"1"}}""","""{"db":{"format":1.5}}""","""{"db":null}"""))
            { DbFormat.apply(s,text);assertEquals("kept for $text",2,s.snapshot().optInt(DbFormat.KEY)) }
        DbFormat.apply(s,"""{"db":{"format":1}}""");assertEquals(1,s.snapshot().optInt(DbFormat.KEY))
        assertEquals("the heartbeat shows what was just applied",1,DbFormat.heartbeat().getInt("want"))
        DbFormat.apply(s,null);assertEquals(1,s.snapshot().optInt(DbFormat.KEY))
    }

    @Test fun totalsAddUpOverProcessesAndTheFormatOneSizeIsOnceADay() {
        val day=DbFormat.DAY_MS;val t0=1_800_000_000_000L;var counted=0
        val one:(String)->Long={ counted++;123_456L }
        st.last=2;st.proved=1;st.errors=0;st.mismatches=0;st.forced=0;st.plainBytes=100_000L
        DbFormat.note(app,t0,one)
        var h=DbFormat.heartbeat()
        assertEquals(1L,h.getLong("proved"));assertEquals(123_456L,h.getLong("oneBytes"));assertEquals(t0,h.getLong("oneAtMs"));assertEquals(1,counted)
        DbFormat.note(app,t0+3_600_000L,one);h=DbFormat.heartbeat()
        assertEquals("not twice",1L,h.getLong("proved"));assertEquals("once a day",1,counted)
        // A new process: its counts start again from 0 and add to the stored totals.
        DbFormat.resetForHost();st.proved=0;st.errors=1
        DbFormat.note(app,t0+day,one);h=DbFormat.heartbeat()
        assertEquals(1L,h.getLong("proved"));assertEquals(1L,h.getLong("errors"));assertEquals(2,counted)
        // Writing format 1: no format-1 count is made (the plain bytes already are format 1).
        st.last=1;DbFormat.note(app,t0+3*day,one);assertEquals(2,counted)
        // Over the line in format 1 comes back as 16 MiB + 1 and is shown; a failed count is not tried again the same day;
        // a store not open in this process is tried at the next heartbeat.
        st.last=2;DbFormat.note(app,t0+4*day) { ProtectedDatabase.MAX_PLAIN_BYTES+1L }
        assertEquals(ProtectedDatabase.MAX_PLAIN_BYTES+1L,DbFormat.heartbeat().getLong("oneBytes"))
        DbFormat.note(app,t0+5*day) { -1L };assertEquals(t0+4*day,DbFormat.heartbeat().getLong("oneAtMs"))
        DbFormat.note(app,t0+5*day+1) { -2L };assertEquals(t0+5*day+1,DbFormat.heartbeat().getLong("oneAtMs"))
        assertEquals("kept",ProtectedDatabase.MAX_PLAIN_BYTES+1L,DbFormat.heartbeat().getLong("oneBytes"))
    }

    /** Design v5.2 P7: the format-1 size and the format-2 size of the same moment are noted by the same call, and not before
     * this process knows the format-2 bytes (then the day's count waits for the next heartbeat). P6's forced writes add up. */
    @Test fun theFormatOneSizeComesWithTheFormatTwoSizeOfTheSameMoment() {
        val t0=1_800_000_000_000L;var counted=0
        st.last=2;st.opened=0;st.proved=0;st.errors=0;st.mismatches=0;st.forced=0;st.plainBytes=-1L
        DbFormat.note(app,t0) { counted++;500L }
        var h=DbFormat.heartbeat()
        assertEquals("not counted without the format-2 bytes",0,counted)
        assertTrue(h.isNull("oneBytes"));assertTrue(h.isNull("oneLeanBytes"));assertTrue("waits",h.isNull("oneAtMs"))
        st.plainBytes=400L;st.forced=2
        DbFormat.note(app,t0+60_000L) { counted++;500L };h=DbFormat.heartbeat()
        assertEquals(1,counted);assertEquals(500L,h.getLong("oneBytes"));assertEquals(400L,h.getLong("oneLeanBytes"));assertEquals(t0+60_000L,h.getLong("oneAtMs"))
        assertEquals(2L,h.getLong("forced"))
        // Later seals move plainBytes; the noted pair stays the pair of its moment until the next day's count.
        st.plainBytes=450L;DbFormat.note(app,t0+120_000L) { counted++;999L };h=DbFormat.heartbeat()
        assertEquals(1,counted);assertEquals(500L,h.getLong("oneBytes"));assertEquals(400L,h.getLong("oneLeanBytes"));assertEquals(450L,h.getLong("plainBytes"))
        // A new process adds its forced writes to the total.
        DbFormat.resetForHost();st.forced=1;DbFormat.note(app,t0+180_000L) { 0L }
        assertEquals(3L,DbFormat.heartbeat().getLong("forced"))
    }

    /** Design v5.2 P3: the call store's one opening place puts the stored format in force before the first write. */
    @Test fun openPortPutsTheStoredFormatInForce() {
        SecureSettings(app).update { it.put(DbFormat.KEY,2) }
        ProtectedDatabase.leanWrites(emptySet(),"host");st.last=0
        GeneralLocalStore.openPort(app).use { it.execute("CREATE TABLE IF NOT EXISTS p3_probe(x)");it.execute("INSERT INTO p3_probe VALUES(1)") }
        assertEquals("written in format 2",2,st.last)
        GeneralLocalStore.openPort(app).use { assertEquals(2,st.opened);assertEquals(1,it.query("SELECT count(*) AS n FROM p3_probe").single()["n"].let { n -> (n as Number).toInt() }) }
        SecureSettings(app).update { it.put(DbFormat.KEY,1) }
        GeneralLocalStore.openPort(app).use { it.execute("INSERT INTO p3_probe VALUES(2)") }
        assertEquals("and format 1 when that is stored",1,st.last)
    }
}
