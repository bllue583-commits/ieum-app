package kr.callbrief.pipeline

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The normalized character error rate: the same numbers as tools/eval/ko_cer.py. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class KoCerTest {
    @Test fun koCerGivesThePythonNumbersOfTheParityFile() {
        val f=generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it,"tools/eval/ko_cer_parity.json") }.first { it.isFile }
        val cases=JSONObject(f.readText()).getJSONArray("cases")
        assertTrue(cases.length()>=15)
        for(i in 0 until cases.length()) { val c=cases.getJSONObject(i)
            assertEquals(c.getString("ref"),c.getString("refNorm"),KoCer.normalize(c.getString("ref")))
            assertEquals(c.getString("hyp"),c.getString("hypNorm"),KoCer.normalize(c.getString("hyp")))
            assertEquals(c.getString("ref"),c.getInt("edits"),KoCer.edits(c.getString("refNorm"),c.getString("hypNorm"))) }
    }
    @Test fun numbersNamesAndHallucinations() {
        val r=KoCer.normalize("철근 삼십만 원, 레미콘 두 대. 대한철강 김민수");val h=KoCer.normalize("철근 30만원 레미콘 3대 대한철강")
        assertEquals(1 to 2,KoCer.numberHits(r,h))
        assertEquals(1 to 2,KoCer.nameHits(r,h,listOf("대한철강","김민수","없는업체").map(KoCer::normalize)))
        assertTrue(KoCer.hallucination(800,"그."));assertFalse(KoCer.hallucination(1500,"그."));assertFalse(KoCer.hallucination(800,"네 알겠습니다"))
    }

    /** Pattern syntax the JVM takes and Android's regex engine (ICU) does not: these tests run on the JVM, so such a pattern
     * passes here and throws on the phone. (?U) in KoCer did exactly that on 11/14. The device test t0 runs the real thing. */
    @Test fun noPatternInTheAppUsesSyntaxOnlyTheJvmTakes() {
        val root=listOf(java.io.File("src/main/java"),java.io.File("android/app/src/main/java")).first { it.isDirectory }
        val bad=listOf("(?U)","\\p{Is","\\p{java","\\p{In")
        val hits=root.walkTopDown().filter { it.isFile && it.extension=="kt" }.flatMap { f ->
            f.readLines().withIndex().filter { (_,line) -> val code=line.substringBefore("//").trimStart();!code.startsWith("*") && !code.startsWith("/*") && bad.any { it in code } }
                .map { (i,_) -> "${f.name}:${i+1}" } }.toList()
        assertEquals("patterns Android cannot compile",emptyList<String>(),hits)
    }
}
