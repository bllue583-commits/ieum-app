package kr.co.callsummary.core.android

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Design v5.2 P5 (guide 9절 5번): a fixed format-2 plaintext, written by hand to the v5.2 layout, must restore with every
 * row, rowid, type and value. The phone may hold such a file from v5.2 on, so every later build must still read it: if this
 * test breaks, the format-2 reader changed, and that is not allowed (fix the reader, never the fixture). Generated data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProtectedLeanFixtureTest {
    private val fixture="""{"format":2,"objects":[""" +
        """{"type":"table","name":"a","sql":"CREATE TABLE a(id INTEGER PRIMARY KEY,t TEXT,n INTEGER,r REAL,b BLOB)"},""" +
        """{"type":"table","name":"c","sql":"CREATE TABLE c(k TEXT NOT NULL,v)"},""" +
        """{"type":"index","name":"c_k","sql":"CREATE INDEX c_k ON c(k)"},""" +
        """{"type":"trigger","name":"a_guard","sql":"CREATE TRIGGER a_guard BEFORE DELETE ON a BEGIN SELECT RAISE(ABORT,'GUARD');END"}],""" +
        """"tables":[{"name":"a","columns":["__eum_rowid__","id","t","n","r","b"],"rows":[""" +
        """[1,1,"줄 바꿈\n끝",-5,{"f":0.5},null],""" +
        """[7,7,"007",9007199254740993,null,{"b":"AAH/"}],""" +
        """[8,8,"a/b\\c\"d",null,{"f":3.25},null]]},""" +
        """{"name":"c","columns":["__eum_rowid__","k","v"],"rows":[[3,"x",42],[9,"y","42"],[10,"z",{"f":1.5}],[11,"w",null]]}]}"""

    private fun rows(db:android.database.sqlite.SQLiteDatabase,sql:String):List<List<Any?>> = db.rawQuery(sql,null).use { c ->
        val out=mutableListOf<List<Any?>>()
        while(c.moveToNext()) out+=(0 until c.columnCount).map { i -> when(c.getType(i)) {
            android.database.Cursor.FIELD_TYPE_NULL->null
            android.database.Cursor.FIELD_TYPE_INTEGER->c.getLong(i)
            android.database.Cursor.FIELD_TYPE_FLOAT->c.getDouble(i)
            android.database.Cursor.FIELD_TYPE_BLOB->c.getBlob(i).toList()
            else->c.getString(i) } }
        out }

    @Test fun theFormatTwoFixtureRestoresEveryRowTypeAndValue() {
        val db=ProtectedDatabase.restoreCopy(fixture.toByteArray(Charsets.UTF_8))
        try {
            assertEquals(listOf(
                listOf(1L,1L,"줄 바꿈\n끝","text",-5L,"integer",0.5,"real",null,"null"),
                listOf(7L,7L,"007","text",9_007_199_254_740_993L,"integer",null,"null",listOf<Byte>(0,1,-1),"blob"),
                listOf(8L,8L,"a/b\\c\"d","text",null,"null",3.25,"real",null,"null")),
                rows(db,"SELECT rowid,id,t,typeof(t),n,typeof(n),r,typeof(r),b,typeof(b) FROM a ORDER BY rowid"))
            assertEquals(listOf(listOf(3L,"x",42L,"integer"),listOf(9L,"y","42","text"),listOf(10L,"z",1.5,"real"),listOf(11L,"w",null,"null")),
                rows(db,"SELECT rowid,k,v,typeof(v) FROM c ORDER BY rowid"))
            assertEquals(listOf(listOf("trigger","a_guard"),listOf("index","c_k")),
                rows(db,"SELECT type,name FROM sqlite_master WHERE type IN('index','trigger') ORDER BY name"))
            try { db.execSQL("DELETE FROM a");fail("the trigger came back") } catch(_:RuntimeException) {}
            assertTrue("the fixture is a lean file the proof accepts",ProtectedDatabase.roundTrips(leanOf(db)))
        } finally { db.close() }
    }

    /** Design v5.2 10절: extreme values, written by hand the same way (never made by the writer, so a reader change shows).
     * Long's ends, a float near the top and minus zero, an empty blob, text written with \u escapes (and an escaped '/'), an
     * emoji as an escaped surrogate pair and as raw UTF-8, a null, and a table with no rows. */
    private val extremes="""{"format":2,"objects":[""" +
        """{"type":"table","name":"e","sql":"CREATE TABLE e(id INTEGER PRIMARY KEY,v)"},""" +
        """{"type":"table","name":"x","sql":"CREATE TABLE x(k TEXT)"}],""" +
        """"tables":[{"name":"e","columns":["__eum_rowid__","id","v"],"rows":[""" +
        """[1,1,-9223372036854775808],[2,2,9223372036854775807],[3,3,{"f":1.0E300}],[4,4,{"f":-0.0}],[5,5,{"b":""}],""" +
        """[6,6,"\u0041\u00e9\ud55c\/\u005c"],[7,7,"\ud83d\ude00"],[8,8,"😀"],[9,9,null]]},""" +
        """{"name":"x","columns":["__eum_rowid__","k"],"rows":[]}]}"""

    @Test fun theExtremeValuesFixtureRestoresEveryRowTypeAndValue() {
        val db=ProtectedDatabase.restoreCopy(extremes.toByteArray(Charsets.UTF_8))
        try {
            val got=rows(db,"SELECT rowid,v,typeof(v),length(CAST(v AS BLOB)) FROM e ORDER BY rowid")
            assertEquals(listOf(listOf(1L,Long.MIN_VALUE,"integer"),listOf(2L,Long.MAX_VALUE,"integer"),listOf(3L,1.0E300,"real")),got.take(3).map { it.take(3) })
            assertEquals("real",got[3][2]);assertTrue("minus zero is zero: ${got[3][1]}",(got[3][1] as Double)==0.0)
            assertEquals(listOf(
                listOf(5L,listOf<Byte>(),"blob",0L),listOf(6L,"Aé한/\\","text",8L),listOf(7L,"😀","text",4L),listOf(8L,"😀","text",4L),listOf(9L,null,"null",null)),got.drop(4))
            assertEquals(2,(got[6][1] as String).length)
            assertEquals(listOf(listOf("x",0L)),rows(db,"SELECT name,(SELECT count(*) FROM x) FROM sqlite_master WHERE name='x'"))
            assertTrue("the extremes are a lean file the proof accepts",ProtectedDatabase.roundTrips(leanOf(db)))
        } finally { db.close() }
    }

    /** The same fixture's rows through a store's own lean writer (format 2 again), for the proof above. */
    private fun leanOf(db:android.database.sqlite.SQLiteDatabase):ByteArray {
        val m=ProtectedDatabase::class.java.getDeclaredMethod("snapshotLean",android.database.sqlite.SQLiteDatabase::class.java,Int::class.javaPrimitiveType,Long::class.javaPrimitiveType);m.isAccessible=true
        return m.invoke(null,db,ProtectedDatabase.MAX_READ_BYTES,-1L) as ByteArray
    }
}
