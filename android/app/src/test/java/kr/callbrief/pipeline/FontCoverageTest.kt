package kr.callbrief.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/** The bundled typeface must hold 한글 itself. From 10/30 to v6.x the app shipped "Pretendard Std", which is Latin only:
 *  digits were Pretendard and every Korean letter was the phone's own font, and nothing failed. */
class FontCoverageTest {
    @Test fun every_weight_holds_every_hangul_syllable_and_the_digits() {
        val dir=listOf(File("src/main/res/font"),File("android/app/src/main/res/font")).first { it.isDirectory }
        val fonts=dir.listFiles { f -> f.extension in setOf("otf","ttf") }!!.sortedBy { it.name }
        assertEquals(CallUi.Weight.values().map { "pretendard_${it.name.lowercase()}.otf" }.sorted(),fonts.map { it.name })
        for(f in fonts) {
            val has=codePoints(f.readBytes())
            val missing=(('가'..'힣').toList()+('0'..'9')+('A'..'Z')+('a'..'z')).filter { c -> has.none { c.code in it } }
            assertEquals("${f.name} lacks ${missing.take(10)}",0,missing.size)
        }
    }

    /** Ranges of the format 12 cmap (OpenType spec, "cmap"), without glyph 0, the missing-glyph box. */
    private fun codePoints(bytes:ByteArray):List<IntRange> {
        val b=ByteBuffer.wrap(bytes)
        val cmap=(0 until b.getShort(4).toInt()).map { 12+16*it }
            .first { String(bytes,it,4,Charsets.US_ASCII)=="cmap" }.let { b.getInt(it+8) }
        val table=(0 until b.getShort(cmap+2).toInt()).map { cmap+b.getInt(cmap+4+8*it+4) }.first { b.getShort(it).toInt()==12 }
        return (0 until b.getInt(table+12)).map { table+16+12*it }.filter { b.getInt(it+8)!=0 }.map { b.getInt(it)..b.getInt(it+4) }
    }
}
