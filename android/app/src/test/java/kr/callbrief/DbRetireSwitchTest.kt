package kr.callbrief

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** v5.6 (design v5.7 R5, 9-2 #7, 9-3): the retirement switches. Nothing stored = as before (off, 14 days); only an
 * explicit allowed value changes them; a missing file, block or key keeps what is stored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
class DbRetireSwitchTest : ProtectedTextHostTestBase() {
    @Test fun onlyAnExplicitValueChangesTheStoredOne() {
        val s=SecureSettings(RuntimeEnvironment.getApplication())
        DbRetire.apply(s,null);assertFalse(s.snapshot().has(DbRetire.DAYS_KEY));assertFalse(s.snapshot().has(DbRetire.KEEP_KEY))
        DbRetire.apply(s,"""{"db":{"retireDays":30,"requestKeepDays":3}}""")
        assertEquals(30,DbRetire.days(s.snapshot()));assertEquals(3,DbRetire.keepDays(s.snapshot()))
        for(text in listOf(null,"","not json","{}","""{"db":{}}""","""{"db":{"format":2}}""","""{"db":{"retireDays":31}}""","""{"db":null}"""))
            { DbRetire.apply(s,text);assertEquals("kept for $text",30,DbRetire.days(s.snapshot()));assertEquals("kept for $text",3,DbRetire.keepDays(s.snapshot())) }
        // One key alone changes only itself; 0 turns the retirement off.
        DbRetire.apply(s,"""{"db":{"retireDays":0}}""");assertEquals(0,DbRetire.days(s.snapshot()));assertEquals(3,DbRetire.keepDays(s.snapshot()))
        DbRetire.apply(s,"""{"db":{"requestKeepDays":14}}""");assertEquals(0,DbRetire.days(s.snapshot()));assertEquals(14,DbRetire.keepDays(s.snapshot()))
    }

    @Test fun nothingSaysAsBefore() {
        assertEquals(0,DbRetire.days(null));assertEquals(14,DbRetire.keepDays(null))
        assertEquals(0,DbRetire.days(JSONObject()));assertEquals(14,DbRetire.keepDays(JSONObject()))
        for(text in listOf(null,"","{","{}","""{"db":2}""","""{"db":{}}""","""{"db":{"format":2}}"""))
            assertEquals(text,null to null,DbRetire.of(text))
    }
    @Test fun onlyTheListedWholeNumbersCount() {
        assertEquals(30 to 3,DbRetire.of("""{"db":{"retireDays":30,"requestKeepDays":3}}"""))
        for(d in listOf(0,30,45,60,90)) assertEquals(d,DbRetire.of("""{"db":{"retireDays":$d}}""").first)
        for(bad in listOf("1","29","31","120","-30","\"30\"","true","30.0","null")) assertNull(bad,DbRetire.of("""{"db":{"retireDays":$bad}}""").first)
        for(bad in listOf("0","2","7","15","\"3\"","false","3.0")) assertNull(bad,DbRetire.of("""{"db":{"requestKeepDays":$bad}}""").second)
        // Stored values outside the sets read as the default.
        assertEquals(0,DbRetire.days(JSONObject().put(DbRetire.DAYS_KEY,31)));assertEquals(14,DbRetire.keepDays(JSONObject().put(DbRetire.KEEP_KEY,7)))
        assertEquals(45,DbRetire.days(JSONObject().put(DbRetire.DAYS_KEY,45)));assertEquals(3,DbRetire.keepDays(JSONObject().put(DbRetire.KEEP_KEY,3)))
    }
    @Test fun theSetsAreTheDesignsAndTheCheckersOwn() {
        assertEquals(setOf(0,30,45,60,90),DbRetire.DAYS);assertEquals(setOf(3,14),DbRetire.KEEPS)
    }
}
