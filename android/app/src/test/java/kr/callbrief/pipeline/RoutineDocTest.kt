package kr.callbrief.pipeline

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** docs/routines/hourly.md is the routine's prompt (design C1, C2): its [결과 형식] must be the app's
 * SCHEMA and its version the app's PROMPT_VERSION. The rules live only there (v6.1). IEUM_WRITE_ROUTINE_DOC=1 rewrites the format from the code. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class RoutineDocTest {
    private fun doc():File = hourly()
    private fun replaceBlock(text:String,name:String,fence:String,body:String):String {
        val start=text.indexOf("<!-- $name:BEGIN -->");val end=text.indexOf("<!-- $name:END -->")
        return text.substring(0,start)+"<!-- $name:BEGIN -->\n```$fence\n"+body+"\n```\n"+text.substring(end)
    }

    @Test fun hourlyDocCarriesTheCodeRulesAndFormat() {
        val f=doc()
        if(System.getenv("IEUM_WRITE_ROUTINE_DOC")=="1" && codeAtDocVersion)
            f.writeText(replaceBlock(f.readText(),"SCHEMA","json",ClaudeCallAnalyzer.SCHEMA.toString(2)))
        val text=f.readText()
        if(codeAtDocVersion) {
            assertTrue(block(text,"SYSTEM","text").startsWith("당신은 업무 통화를 정리해 주는 비서입니다."))
            assertEquals("[결과 형식] must be ClaudeCallAnalyzer.SCHEMA",ClaudeCallAnalyzer.SCHEMA.toString(),JSONObject(block(text,"SCHEMA","json")).toString())
        } else {
            // v7 hand-over (r13-2 wrote the doc; ClaudeCallAnalyzer is r13-1's): the doc's format is the code's plus "corrected".
            // The orchestrator copies [분석 규칙] and [결과 형식] into SYSTEM and SCHEMA with PROMPT_VERSION=7; then the strict check above holds.
            assertEquals("the code is one version behind the doc",DOC_VERSION-1,ClaudeCallAnalyzer.PROMPT_VERSION)
            val docSchema=JSONObject(block(text,"SCHEMA","json"))
            docSchema.getJSONObject("properties").remove("corrected")
            val required=docSchema.getJSONArray("required")
            docSchema.put("required",org.json.JSONArray((0 until required.length()).map { required.getString(it) }.filter { it!="corrected" }))
            assertEquals("[결과 형식] is the code's plus corrected",ClaudeCallAnalyzer.SCHEMA.toString(),docSchema.toString())
        }
        assertTrue("version in the doc",text.contains("지시문 버전 $DOC_VERSION."))
        assertTrue(text.contains("\"promptVersion\":\"$DOC_VERSION\""))
        // The routine's steps that must not get lost when the prompt is replaced.
        listOf("\"새 기록 없음\"","ledger/edits","b- 파일을 이름순으로 최대 2개","Read 도구","스크립트로 일괄 생성하지 않는다","\"format\": 3이 있으면(새 형식) 이 문서의 [분석 규칙]을 따르고",
            "promptMismatch","rev를 1 올리고","pull --rebase","bad/","status/last-run.json","처리 건수만").forEach { assertTrue(it,text.contains(it)) }
        // The CI end-to-end job (inbox-e2e.yml, InboxSelfTest) names its file selftest-…: answered, never put into the ledger.
        assertTrue(text.contains("이름이 selftest-로 시작하는 파일"));assertTrue(text.contains("장부(현장 메모, 업체, 사람, issues"))
        // v5: the memos and the trade left the result; the task still keeps them in the ledger, and phones not yet updated still send 4.
        listOf("siteMemo","companyMemo","companyTrade").forEach { assertFalse(it,ClaudeCallAnalyzer.SCHEMA.getJSONObject("properties").has(it)) }
        listOf("- siteMemo: 현장의 지금 상황","memo는 그 업체의 지금 상태","[공종 목록] 중 하나로","옛 형식","\"system\"을 규칙으로").forEach { assertTrue(it,text.contains(it)) }
        assertTrue(text.contains(REPO))
        // v6.2 (design v6.5 4-1): the memos are the morning tidy's; this task writes them only when the tidy has not for 36 hours, and says so.
        listOf("memoMs(새벽 정리가 메모를 마지막으로 쓴 시각, ms)가 있고 지금보다 36시간 안이면 siteMemo, 업체 memo, trade는 고치지 않고","그때도 memoMs와 memoSrc, tidyStateMs는 건드리지 않는다","충돌로 새로 받은 장부의 memoMs가 지금보다 36시간 안이면","옛 형식 요청은 장부의 사람을 고치지 않는다",
            "\"memoAgeH\":0,\"memoFallback\":false","`memoFallback`: 이번 실행이 4번의 대체 규칙으로").forEach { assertTrue(it,text.contains(it)) }
        // v2.9 (r10-3): the routine runs every 30 minutes; the line sits above "---", so it is not part of the prompt.
        val head=text.substringBefore("\n---\n")
        // 11/5: the task was made again at minute 34, 07:34 to 22:34 (a schedule cannot run more often than hourly); v3.7 r17-2
        // (DESIGN_V7 3.2 M1): 03:34 and 04:34 too, 40 items a run at night.
        assertTrue("routine time",head.contains("루틴 시간: 매시간 34분") && head.contains("`CRON_TZ=Asia/Seoul ${ResultChain.DEFAULT_CRON.removePrefix("CRON_TZ=Asia/Seoul ")}`"))
        assertEquals("CRON_TZ=Asia/Seoul 34 3-4,7-22 * * *",ResultChain.DEFAULT_CRON)
        assertFalse("the old cron string is gone from the prompt",text.substringAfter("\n---\n").contains("34 7-22 *"))
        listOf("한 실행 처리 상한이 40건이다","03시와 04시에 시작한 실행(03:34, 04:34)은 40건까지다","20건, 03:34와 04:34 실행은 40건","+25분").forEach { assertTrue(it,text.contains(it)) }
        // Same v5 round: the open items' request fields (design C5) are named next to rule 12, the rules unchanged.
        listOf("askedOn(요청한 날)","owner(그때 정한 맡는 쪽)","person(요청한 통화 상대 이름)","quote(그때 근거 원문의 앞 40자)").forEach { assertTrue(it,block(text,"SYSTEM","text").contains(it)) }
        // v6: the ledger gets a people entry for every counterpartId (the repository ledger had rev 3 with no people and no companies).
        val people="- 사람: 요청에 counterpartId가 있고 business가 true이면, 장부 people에 그 id가 없을 때 {\"id\": counterpartId, \"name\": 결과 counterpart.personName(null이면 \"\"), "+
            "\"company\": counterpart.companyName(직원이면 \"\"), \"role\": counterpart.role, \"isStaff\": counterpart.isStaff, \"aliases\": [], \"locked\": []}를 더한다."
        assertTrue("rule 4: people",text.contains(people))
        listOf("있으면 locked에 없는 칸만 결과 counterpart로 고치고","aliases에 들린 표기를 더한다","결과 analysis의 counterpart 이름은 장부의 name과 같게 쓴다",
            "- 업체: counterpart.companyName과 tasks의 company 중 장부 companies에 없는 이름은 {\"name\", \"trade\": \"\", \"memo\": \"\"}로 더한다",
            "같은 업체의 다른 표기로 보이면 더하지 말고 원래 표기를 쓴다").forEach { assertTrue(it,text.contains(it)) }
        // The ledger entry is built from the result's own keys: they must be in the result format.
        val props=ClaudeCallAnalyzer.SCHEMA.getJSONObject("properties")
        val cp=props.getJSONObject("counterpart").getJSONObject("properties")
        listOf("personName","companyName","role","isStaff").forEach { assertTrue(it,cp.has(it));assertTrue(it,people.contains("counterpart.$it")) }
        listOf("business","tasks").forEach { assertTrue(it,props.has(it)) }
        assertTrue(props.getJSONObject("tasks").getJSONObject("items").getJSONObject("properties").has("company"))
        // v6 rule wording (data review 4.3), in the code's rules and so in the doc.
        val rules=block(text,"SYSTEM","text")
        listOf("(5) 상대가 '부장님', '김 부장님'처럼 [사용자]의 직책으로 부르는 문장은 상대가 한 말",
            "(6) 받은 전화의 첫 인사('네, ○○현장입니다')는 사용자, 건 전화의 첫 인사('네, △△철강입니다')는 상대",
            "'내일'은 통화일 다음 날","'모레'는 이틀 뒤","'글피'는 사흘 뒤","'이번 주 안'은 그 주 금요일","'주말'은 그 주 토요일","'다음 달 초'는 다음 달 첫 평일",
            "'이번 주/다음 주'가 없으면 앞으로 처음 오는 그 요일","[달력]이 없거나 통화 시각이 '시각 미상'이면 due는 모두 null",
            "'확인해 보고 연락드릴게요'","update는 대상이 같고 '날짜', '시각', '수량', '방법' 중 하나가 바뀌었을 때만",
            "성과 직책만 들리고","personName은 '김'이 아니라 null로 두고 role만 '과장'으로",
            "명절 인사, 경조사 안내는 업무 관계이므로 business true").forEach { assertTrue(it,rules.contains(it)) }
        // The time label rule 8 names is the one the message uses.
        assertEquals("시각 미상",CallRecordStore.kstTime(null))
        // v7 (DESIGN_V4 3.2-3): no names or titles in check item titles (the screen shows the person); numbers that may be
        // misheard stay as heard and tentative; names misheard are written as in [이름 목록] and listed in corrected, never a number.
        assertFalse(rules.contains("김민수 과장 견적서 회신 확인"));assertFalse(rules.contains("김민수 과장 수정 견적서"))
        listOf("title에 사람 이름이나 호칭(김민수 과장, 소장님)을 넣지 마세요","들린 대로 적되 그 일의 certainty를 \"tentative\"로",
            "숫자를 짐작해 바꾸지 마세요","corrected에 {\"heard\": 자막에 들린 표기, \"written\": 고쳐 쓴 표기}",
            "숫자, 날짜, 시각, 금액, 규격(철근 규격, 강도, 수량)은 비슷하게 들려도 절대 고치지 말고 corrected에도 넣지 마세요",
            "quote는 고치지 말고 자막 그대로").forEach { assertTrue(it,rules.contains(it)) }
        val corrected=JSONObject(block(text,"SCHEMA","json")).getJSONObject("properties").getJSONObject("corrected")
        assertEquals(listOf("heard","written"),corrected.getJSONObject("items").getJSONObject("properties").keys().asSequence().toList())
        assertTrue(corrected.getString("description").contains("숫자, 날짜, 규격은 고치지 않음"))
        // v6.5 (v13): jobs that end the same day are marked, never left out by the routine.
        listOf("바로 보내 드릴게요","dueTime이 있는 일, op가 update나 done_suggested인 것은 무조건 \"later\"","nature가 \"now\"여도 그 일을 빼지 말고","이 때문에 일을 더하거나 빼거나 다른 칸을 바꾸지 마세요").forEach { assertTrue(it,rules.contains(it)) }
        // The routine never logs a transcript.
        assertTrue(text.contains("\"loggedTranscript\":false"));assertTrue(text.contains("`loggedTranscript`: 자막이나 문자 원문을 출력하거나 로그에 남기지 않았으므로 항상 `false`"))
        // v8 (DESIGN_V4 4.3-1, 4.3-2, 4.3-7): the failure path, 20 items a run, its own self-report with repoOk and pushed, the
        // watchdog as the last step through gh api, the company rename edit; request version 7 is a hand-over one.
        val prompt=text.substringAfter("\n---\n")
        listOf("\"확인 필요: 저장소 접근\"","`git pull`이 실패하면","결과를 만드는 항목은 20건까지","status/last-run-hourly.json","\"repoOk\":true","\"pushed\":true",
            "python3 tools/watchdog.py --root . --apply bllue583-commits/ieum-inbox","\"확인 필요: 감시 이슈 n건\"","renameCompany({\"from\",\"to\"}").forEach { assertTrue(it,prompt.contains(it)) }
        // v9 (DESIGN_V7 3.3): mail is gone from the rules, the result format, the reply line and the self-report; the mask of an
        // address inside a text stays (rule 17), and an old mail request from a phone not yet updated is answered and counted as sms.
        assertFalse(rules.contains("[문자와 메일]"));assertFalse(rules.contains("보낸 사람"));assertFalse(rules.contains("첨부"))
        assertTrue(rules.contains("[문자]"));assertTrue(rules.contains("[메일 주소]는 가려 둔 주소"))
        assertFalse(block(text,"SCHEMA","json").contains("메일"))
        assertTrue(prompt.contains("처리 N건 (통화 a, 문자 b, 처음 정리 d)"));assertTrue(prompt.contains("\"kinds\":{\"call\":0,\"sms\":0,\"selftest\":0}"))
        assertFalse(prompt.contains("\"mail\":0"));assertTrue(prompt.contains("\"종류\"가 메일인 요청은 문자와 같은 규칙으로 처리해 sms로 센다"))
        // Hand-over versions, in rule 4 and in the self-report: the two just before (v6.2, v6.3 and v6.5 go out close together).
        val handOver="${DOC_VERSION-2}와 ${DOC_VERSION-1}은"
        assertTrue(prompt.contains("\"promptVersion\": $handOver 폰이 업데이트되기 전의 과도기 요청"));assertTrue(prompt.contains("(과도기 버전 $handOver 제외)"))
        // v6.3 (v12): the agreed time, only when said, and an update that changes the time alone.
        listOf("\"오전 중\", \"퇴근 전\", \"점심때\", \"두세 시쯤\", \"1~2시\"","07:00~16:59 안의 시각","5시와 6시는 새벽인지 저녁인지 알 수 없으니 null","null이 아니라 \"none\"입니다","op \"done_suggested\"로 제안하고 quote에 취소한 말","dueTime을 쓰는 일의 quote에는 그 시각을 말한 부분","시각만 바뀌면 due는 null로 두고 dueTime만",
            "taskId, title, due, dueTime, status, company").forEach { assertTrue(it,rules.contains(it)) }
        assertFalse(prompt.contains("과도기 버전 4"));assertTrue(prompt.contains("이 지시문 버전($DOC_VERSION)과 다르면"))
        assertFalse("hourly no longer writes the shared file",prompt.contains("`status/last-run.json`을 새로 써서"))
        // v3.3's rules for the merge edits stay.
        listOf("mergePeople({\"from\",\"into\"}","unmergePeople({\"from\",\"into\"}","keepApart").forEach { assertTrue(it,prompt.contains(it)) }
    }

    /** v6.6: both routines take the lock before they open anything, only "busy" stops them (without a self-report: the first run
     * writes it), and the lock is dropped once the results are pushed or when the run ends early. */
    @Test fun oneRunAtATime() {
        fun prompt(name:String)=File(doc().parentFile,name).readText().substringAfter("\n---\n")
        for((name,text) in mapOf("hourly" to prompt("hourly.md"),"tidy" to prompt("tidy.md"))) {
            listOf("python3 tools/run_lock.py take $name","python3 tools/run_lock.py drop $name","`lock: busy`","자가 보고와 워치독도 하지 않는다","\"다른 실행이 처리 중\"",
                "`lock: none`이거나 파일이 없거나 명령이 실패하면: 잠금 없이","끝내기 전에 한 번 실행한다","`status/$name.lock` 파일은 직접").forEach { assertTrue("$name: $it",text.contains(it)) }
            assertEquals("only its own lock",0,Regex("run_lock.py \\w+ (?!$name)").findAll(text).count())
        }
        assertTrue("an empty run takes none",prompt("hourly.md").contains(".json 파일이 하나라도 있으면 다른 파일을 열기 전에"))
    }

    /** v6.2: a changed rule or format goes out under a new version (before v6.1 the rules were in the code too, so a change of one
     * alone was seen). Changed on purpose: raise [DOC_VERSION] and add its line; never change the line of a version that went out. */
    @Test fun changedRulesNeedANewVersion() {
        fun sha(t:String)=java.security.MessageDigest.getInstance("SHA-256").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)
        val text=doc().readText()
        assertEquals("[분석 규칙] or [결과 형식] changed: raise the version",TEXTS[DOC_VERSION],sha(block(text,"SYSTEM","text"))+" "+sha(block(text,"SCHEMA","json")))
    }

    /** Tidy v6 on (DESIGN_V4 4.3): the tidy routine's own self-report, the failure path, the number rule for rewrites and the watchdog. */
    @Test fun tidyKeepsItsOwnReportAndTheNumbers() {
        val text=File(doc().parentFile,"tidy.md").readText()
        val prompt=text.substringAfter("\n---\n")
        listOf("status/last-run-tidy.json","\"repoOk\":true","\"pushed\":true","\"확인 필요: 저장소 접근\"","renameCompany({\"from\",\"to\"}",
            "원래 제목의 숫자(금액, 수량, 규격, 회차, 날짜)를 하나도 바꾸거나 빼거나 더하지 않고","폰은 제목의 숫자가 달라진 다시 쓰기를 거부한다",
            "python3 tools/watchdog.py --root . --apply bllue583-commits/ieum-inbox",
            "mergePeople({\"from\",\"into\"}","unmergePeople({\"from\",\"into\"}","keepApart","한 쌍은 [남겨 둔 체크할 일 id, 비슷한 일을 냈다가 빠진 기록 key]이다").forEach { assertTrue(it,prompt.contains(it)) }
        // v6.2: the memos, once a day, with where they came from and when.
        listOf("메모는 이 작업이 쓴다: siteMemo(600자 안)","memoMs를 지금 시각(ms)으로, tidyStateMs를 이번에 읽은 state의 generatedMs로 쓴다","doneMs가 장부의 tidyStateMs","locked에 적힌 칸만","memoSrc를 {\"site\"").forEach { assertTrue(it,prompt.contains(it)) }
        assertFalse("tidy no longer writes the shared file",prompt.contains("`status/last-run.json`을 새로 써서"))
        assertTrue(text.contains("지시문 버전 $TIDY_VERSION\n"))
    }

    /** v3.5 (DESIGN_V5 1절, 2.2절, r15-2): prompt 7 writes the morning report after step 9 (section 9-1), checks it with
     * tools/report_check.py, keeps 30 days, reports reportWritten. v3.7 r17-2 (DESIGN_V7 3.2, prompt 8): it starts at 05:05,
     * after the 03:34 and 04:34 analysis runs, and the report says what it leaves out (head.pendingCalls) and the calls summed
     * up late (late[]). */
    @Test fun tidyV8WritesTheMorningReport() {
        val text=File(doc().parentFile,"tidy.md").readText()
        val head=text.substringBefore("\n---\n");val prompt=text.substringAfter("\n---\n")
        assertTrue(head.contains("지시문 버전 $TIDY_VERSION\n"))
        assertTrue("05:05",head.contains("`CRON_TZ=Asia/Seoul 5 5 * * *`") && prompt.contains("05:05"))
        assertFalse("the old times are gone from the prompt",prompt.contains("05:16") || prompt.contains("04:46"))
        val nine=prompt.indexOf("\n9. 기억 파일을 쓴다.");val nineOne=prompt.indexOf("\n9-1. 아침 보고서.");val ten=prompt.indexOf("\n10. 장부의 rev를 1 올리고")
        assertTrue("9-1 sits between 9 and 10",nine in 0 until nineOne && nineOne<ten)
        val section=prompt.substring(nineOne,ten)
        // The format of DESIGN_V5 1절: every key the phone reads (r15-1 KakaoReport.compose).
        val format=JSONObject(section.substringAfter("```json\n").substringBefore("\n```"))
        assertEquals(listOf("day","generatedMs","tidyRev","head","yesterday","today","inProgress","check","late","calls","waiting","week","changed"),format.keys().asSequence().toList())
        assertEquals(listOf("calls","newChecks","todayChecks","issues","pendingCalls","failedCalls"),format.getJSONObject("head").keys().asSequence().toList())
        assertEquals(listOf("who","what","n"),format.getJSONArray("late").getJSONObject(0).keys().asSequence().toList())
        assertEquals(listOf("who","what"),format.getJSONArray("yesterday").getJSONObject(0).keys().asSequence().toList())
        assertEquals(listOf("id","what","who","since","status","check","tag"),format.getJSONArray("today").getJSONObject(0).keys().asSequence().toList())
        assertEquals(listOf("what","who"),format.getJSONArray("check").getJSONObject(0).keys().asSequence().toList())
        listOf("`report/YYYY-MM-DD.json`","한국 시각 오늘","state의 records","매시간 결과 요약","업체(업체가 없으면 사람) 단위로 묶어",
            "약속, 금액, 날짜가 있는 줄을 먼저 두고 최대 8줄","개인 통화(business가 false)는 넣지 않는다","빈 배열 `[]`",
            "오늘과 어제 요청한 것(createdMs)을 먼저","최대 10줄","\"오늘 요청\", \"어제 요청\", \"3일 전 요청\"",
            "흔적이 없으면 빈 문자열 `\"\"`","완료 처리는 하지 않는다","어제 움직임이 있던 것 먼저 최대 20줄(4번의 issues 상한)","한 줄 60자",
            "가운데 점, 말줄임표, 영어 상태값","\"기한\", \"지남\"","\"까지\"로 끝나는 기한 표현","전화번호는 절대 넣지 않는다",
            "python3 tools/report_check.py report/YYYY-MM-DD.json --state tidy/state.json","30일 넘게 지난 report 파일은 `git rm` 한다",
            "10번의 \"tidy\" 커밋에 함께 넣는다").forEach { assertTrue(it,section.contains(it)) }
        assertTrue(prompt.contains("아침 보고서(9-1번), 지운 파일을 한 커밋 \"tidy\"로 push한다"))
        assertTrue(prompt.contains("\" | 확인 필요: 아침 보고서\""))
        // The self-report: reportWritten, and prompt 7 in the line the watchdog compares with version.json's tidyVersion.
        assertTrue(prompt.contains("\"promptVersion\":\"$TIDY_VERSION\""));assertTrue(prompt.contains("\"reportWritten\":true,\"staleToday\":0}"))
        // v8: what the phone puts in the state for it (CallRecordStore.tidyState) and what the report takes from it.
        listOf("pending{yesterdayCalls, yesterdayMin, yesterdayFailed}","keyPoints, doneMs}","`pendingCalls`는 state의 `pending.yesterdayCalls`",
            "`late`: 뒤늦게 정리된 통화","어제 00:00(한국 시각) 전","doneMs(null이면 atMs)가 기준 시각보다 뒤인","최대 5줄","\"뒤늦게 정리된 통화\"",
            "`yesterday`와 `late`는 \"who: what\"").forEach { assertTrue(it,prompt.contains(it)) }
        assertTrue(prompt.contains("- `reportWritten`:"))
        // v21 (v7.1.2): the days the tidy or the analysis missed. The time late calls count from is noted before step 7 writes over it.
        listOf("7번이 이 값을 덮어쓰고","가운데 **이른 것**","둘 다 없으면 지금부터 24시간 전","업체(업체가 없으면 사람) 단위로 묶어** 한 줄씩, 최대 5줄","`n`은 그 줄에 묶인 통화와 문자 수",
            "**순서에서만** 어제 요청으로 본다","--late-since","`late` 때문에 보고서를 지우지 않는다","\"lateDue: n\"","\"lateDue\":0,\"lateTold\":0,","(12/24 통화)").forEach { assertTrue(it,prompt.contains(it)) }
        assertTrue("noted first",prompt.indexOf("장부의 `tidyStateMs`(지난 정리가 읽은") in 0 until prompt.indexOf("\n7. 장부 정리"))
        assertTrue("the phone's own number",prompt.contains("`n`의 합이 ${kr.callbrief.pipeline.report.KakaoReport.LATE_TEXT_MIN} 이상인 아침에만"))
        listOf("lateDue","lateTold").forEach { assertTrue(it,File(doc().parentFile,"self-report.md").readText().contains(it)) }
        // v11 (r21-1): the calls whose text could not be made, from the state (CallRecordStore.tidyState) to the report's head.
        listOf("`failedCalls`는 state의 `pending.yesterdayFailed`","\"글자로 못 바꾼 통화가 n건 있어요\"").forEach { assertTrue(it,prompt.contains(it)) }
        // v16 (v6.3): the agreed time in the words of today's items, in time order within a tag; no new key.
        listOf("tasks[{id, title, due, dueTime, status","\"14:00 3층 타설 일정 확인\"","같은 tag 안에서 맨 앞에 시각이 이른 것부터","tag 순서는 바꾸지 않는다").forEach { assertTrue(it,prompt.contains(it)) }
        // v9 (r18, user 11/13): the to-dos carry one of five tags (the KakaoTalk list's thumbnails), in the tag order first.
        val tags=listOf("important","confirm","request","regular","optional")
        assertEquals("request",format.getJSONArray("today").getJSONObject(0).getString("tag"))
        tags.forEach { assertTrue(it,section.contains("`$it`(")) }
        assertEquals("the same order as the phone's",tags,kr.callbrief.pipeline.report.KakaoReport.TAGS)
        listOf("tag` 순서(important, confirm, request, regular, optional)","근거가 없으면 이것(기본값)","기한(due)이 오늘이거나 지난 일",
            "숫자나 대상이 애매해 되물어야 하는 일","매주, 매월 반복되는","하면 좋지만 안 해도 당장 문제없는 일","이 다섯 부호 말고는 쓰지 않는다").forEach { assertTrue(it,section.contains(it)) }
        assertFalse("8 lines no more",section.contains("최근인 것부터 최대 8줄"))
        // v12: `waiting` is a section key now; as a tag it would be written "`waiting`(".
        listOf("urgent","waiting").forEach { assertFalse("no $it tag",section.contains("`$it`(")) }
        assertTrue(File(doc().parentFile,"self-report.md").readText().contains("reportWritten"))
        // v12 (r25-1): the briefing's sections as structure, taken from the same choice as briefing.md (one judgment, not two).
        assertEquals(listOf("what","status","days"),format.getJSONArray("inProgress").getJSONObject(0).keys().asSequence().toList())
        assertEquals(listOf("who","company","what","since"),format.getJSONArray("calls").getJSONObject(0).keys().asSequence().toList())
        assertEquals(listOf("who","company","what","since","days"),format.getJSONArray("waiting").getJSONObject(0).keys().asSequence().toList())
        assertEquals(listOf("date","items"),format.getJSONArray("week").getJSONObject(0).keys().asSequence().toList())
        // v18 (v6.7): no line asks whether something is finished; what looks finished is "optional" and last.
        assertFalse(section.contains("doneCheck"));assertFalse(prompt.contains("`doneCheck`"))
        listOf("끝난 것으로 보이는 일(status가 needs_confirmation)은 모두 맨 뒤에 두고","status가 needs_confirmation인 일은 언제나 optional이다","끝났는지 묻는 말은 쓰지 않는다","끝났는지 묻는 줄은 넣지 않는다","\"staleToday: n\"이 나온다").forEach { assertTrue(it,section.contains(it)) }
        assertEquals("",format.getJSONArray("changed").getString(0))
        listOf("briefing.md의 같은 절을 쓸 때 정한 항목을 같은 순서로 구조로 옮긴다","따로 다시 고르거나 판단하지 않는다","최대 10줄","최대 20줄, 오래된 것부터",
            "오늘부터 7일 안의 날만","하루 최대 6줄","최대 6줄","`\"unsure\":true`","\"(숫자 확인 필요)\" 같은 꼬리를 붙이지 않고",
            "`calls`와 `waiting`은 \"company who: what (since)\"").forEach { assertTrue(it,section.contains(it)) }
        assertTrue(head.contains("옛 폰(v4.3)은 모르는 키를 건너뛰고"))
        // r25 review: a v12 key that keeps failing the check is left out; the report is never deleted for it.
        listOf("틀린 그 키만 빼고","새 키 때문에 보고서를 지우지 않는다","모르면 빈 문자열 `\"\"`(그 줄을 빼지 않는다)","약속한 날이 아직 오지 않은 것은 넣지 않는다(`week`에 간다)",
            "같은 날이면 0","검사기가 `week`에는 금지어를 보지 않는다","개인 통화와 개인 기록(business가 false)은 넣지 않는다","꼬리는 떼고").forEach { assertTrue(it,section.contains(it)) }
        // v20 (v7.1): the draft for the client's meeting, a key of its own that never takes the report with it.
        val client=JSONObject("{"+section.substringAfter("한 열쇠를 더한다: `").substringBefore("`\n")+"}").getJSONObject("client")
        assertEquals(listOf("at","lines"),client.keys().asSequence().toList());assertEquals(listOf("text","src"),client.getJSONArray("lines").getJSONObject(0).keys().asSequence().toList())
        listOf("state 맨 위에 `clientDraft`가 `true`이고","최대 6줄","70자 이내","--ledger ledger/ledger.json","\"client만 실패\"","--drop-client","`client` 때문에 보고서를 지우지 않는다",
            "\"정해지면 말씀드리겠습니다\"").forEach { assertTrue(it,section.contains(it)) }
        assertTrue(prompt.contains("\"## 답을 기다리는 중\" — 상대가 하기로 하고 아직 소식 없는 것, 오래된 것부터"))
    }

    /** v3.1: the watchdog compares the routine's self-reported promptVersion with version.json's tidyVersion (the head line), so the
     * number written in the pasted text must be the head's. */
    @Test fun tidySelfReportCarriesTheHeadVersion() {
        val text=File(doc().parentFile,"tidy.md").readText()
        val head=Regex("""^지시문 버전\s*(\d+)\s*$""",RegexOption.MULTILINE).find(text.substringBefore("\n---"))!!.groupValues[1]
        assertTrue(text.substringAfter("\n---").contains("`promptVersion`은 \"$head\""))
        assertTrue(text.contains("personCandidates"))
    }
    @Test fun tidyDocEndsWithTheSelfReport() {
        val text=File(doc().parentFile,"tidy.md").readText()
        assertTrue(text.contains("\"routine\":\"tidy\""));assertTrue(text.contains("status/last-run.json"))
        listOf("firstPassDone","tidiedOnce","mergedInto","tidy/proposal.json","\"정리할 것 없음","중복 방지","\"이미 정리됨\"").forEach { assertTrue(it,text.contains(it)) }
        // v2.6: proposals hand back the state's rev (the phone skips an item changed since), merges only mark mergedInto.
        listOf("locked, rev}","mergeCandidates[]","{\"op\":\"rewrite\",\"id\",\"rev\",","{\"op\":\"merge\",\"id\",\"rev\",","{\"op\":\"done_suggested\",\"id\",\"rev\"}",
            "각 제안 항목에는 state의 rev를 그대로 적는다","create에는 rev가 없다","state에 mergeCandidates가 있으면",
            "없어지는 쪽 업체와 사람 항목은 지우지 말고 mergedInto만 적어 둔다").forEach { assertTrue(it,text.contains(it)) }
        // v3.3 (review r3 D9): a pair is what the phone sends, [kept item id, record key] (PipelineSettingsKeys.MERGE_CANDIDATES).
        assertTrue(text.contains("한 쌍은 [남겨 둔 체크할 일 id, 비슷한 일을 냈다가 빠진 기록 key]이다"));assertFalse(text.contains("체크할 일의 id 쌍 목록"))
        assertTrue(text.contains(REPO))
        // v3.1 (r12-3, DESIGN_V4 2.3-1): the first pass no longer stops the tidy; until it ends only the last 14 days, no tidiedOnce.
        assertFalse("firstPassDone no longer stops step 1",text.contains("firstPassDone이 false이거나"))
        listOf("firstPassDone이 false여도 멈추지 않는다","state의 records(최근 14일)를 날짜순으로 전부 읽고","이때는 7번의 tidiedOnce를 쓰지 않는다",
            "firstPassDone이 true이고 장부의 tidiedOnce가 true가 아니면 10월 1일부터","firstPassDone이 false인 날(3번)에는 tidiedOnce를 쓰지 않고").forEach { assertTrue(it,text.contains(it)) }
        // 2.3-3: the hourly self-report carries the cron and the real start and end.
        assertTrue(doc().readText().contains("\"cron\":\"${ResultChain.DEFAULT_CRON}\""))
    }

    internal companion object {
        private fun hourly():File = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it,"docs/routines/hourly.md") }.first { it.isFile }
        private fun block(text:String,name:String,fence:String):String {
            val start=text.indexOf("<!-- $name:BEGIN -->");val end=text.indexOf("<!-- $name:END -->")
            assertTrue("$name block missing",start>=0 && end>start)
            val inner=text.substring(start,end)
            val open=inner.indexOf("```$fence\n")+fence.length+4;val close=inner.lastIndexOf("\n```")
            return inner.substring(open,close)
        }
        /** The analysis rules as the routine has them. */
        fun rules()=block(hourly().readText(),"SYSTEM","text")
        /** The version docs/routines/hourly.md is at (v7: DESIGN_V4 3.2-3, r13-2; v8: DESIGN_V4 4.3, r14-3, same rules and format;
         * v9: DESIGN_V7 3.3, r17-0, mail removed, same result keys; v10: r23-7, rule 12 on jobs finished more than 3 days ago;
         * v11: v6.2, the memos to the morning tidy, 36-hour fallback; v12: v6.3, tasks[].dueTime; v13: v6.5, tasks[].nature;
         * v14: v6.6, the lock, same rules and format). */
        const val DOC_VERSION=14
        /** The version docs/routines/tidy.md is at (v7: DESIGN_V5 2.2, r15-2, the morning report; v8: DESIGN_V7 3.2, r17-2; v9: r18, today[].tag and 10 lines;
         * v10: r20, wrong[]; v11: r21-1, pending.yesterdayFailed and head.failedCalls; v12: r25-1, the briefing's sections in the report; v13: 확인 요청 count in the report line; v14: v6.0, quiet[]; its 확인 요청 lines went in v6.1; v15: v6.2, the memos written once a day with memoSrc and memoMs;
         * v16: v6.3, the agreed time of today's items; v17: v6.6, the lock; v18: v6.7, no doneCheck[], what looks finished last, staleToday; v19: v6.8, demotePast; v20: v7.1, client;
         * v21: v7.1.2, late[].n and what counts as late, lateDue and lateTold). */
        const val TIDY_VERSION=21
        /** Version to the fingerprints of [분석 규칙] and [결과 형식]. */
        val TEXTS=mapOf(10 to "942c201b30c4 43f760c9ec33",11 to "942c201b30c4 43f760c9ec33",12 to "4c66c1e8ac78 6b666ead9d0f",13 to "b5a261c34e24 9c10a2d63f00",
            14 to "b5a261c34e24 9c10a2d63f00")
        /** True once ClaudeCallAnalyzer (r13-1's file) carries the doc's version (the orchestrator's integration step). */
        val codeAtDocVersion get()=ClaudeCallAnalyzer.PROMPT_VERSION>=DOC_VERSION
        /** Both routines find the inbox repository the same way. */
        const val REPO="저장소는 bllue583-commits/ieum-inbox 이다. 작업 폴더에 없으면 ls /home/claude 로 찾고, 그래도 없으면 gh repo clone bllue583-commits/ieum-inbox 로 받는다."
    }
}
