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

/** Design v5.2 P2 and P4: only an explicit db.format changes the stored format; the heartbeat's totals add up over processes
 * without counting twice, and the format-1 size is counted at most once a day while the store writes format 2. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
class DbFormatTest : ProtectedTextHostTestBase() {
    private val app get()=RuntimeEnvironment.getApplication()
    private val st get()=ProtectedDatabase.leanStats(GeneralLocalStore.DATABASE)
    private var saved=IntArray(5)
    @Before fun keep() { saved=intArrayOf(st.last,st.opened,st.proved,st.mismatches,st.errors);DbFormat.resetForHost() }
    @After fun back() { st.last=saved[0];st.opened=saved[1];st.proved=saved[2];st.mismatches=saved[3];st.errors=saved[4]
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
        st.last=2;st.proved=1;st.errors=0;st.mismatches=0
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
}
