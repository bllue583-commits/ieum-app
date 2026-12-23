package kr.callbrief.pipeline.call

import kr.callbrief.pipeline.ContactCard
import kr.callbrief.pipeline.call.CallCardView.Content
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/** v3.4 r14-2 (DESIGN_V4 4.2-3): the card's words for three seconds. The first line is picked in a fixed order (due from yesterday to 7 days ahead >
 * "확인 필요" > the last call's summary within 14 days > work under way > the thin line), those due soon by the earlier date, the rest by the
 * latest request; two lines of about 18 letters cut at a space, never an ellipsis; phone numbers out, amounts in.
 * The notice and the strip say the same in the same order. Generated cards only; "now" is a Wednesday noon in KST. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class R14TwoCardTextTest {
    private val kst=ZoneId.of("Asia/Seoul")
    /** Wednesday 2026-11-04, 12:00 KST. */
    private val now=ZonedDateTime.of(2026,11,4,12,0,0,0,kst).toInstant().toEpochMilli()
    private val day=86_400_000L
    private fun midnight(plusDays:Long)=ZonedDateTime.of(2026,11,4,0,0,0,0,kst).plusDays(plusDays).toInstant().toEpochMilli()
    private fun task(id:String,title:String,requested:Long=now-day,due:Long?=null,check:String?=null)=
        ContactCard.Task(id,title,requested,"open",null,tentative=check!=null,dueMs=due,checkReason=check)
    private fun card(tasks:List<ContactCard.Task> =emptyList(),summaryAt:Long?=now-2*day,summary:String="단가는 지난번과 같게 하기로 했어요.",
                     issues:List<ContactCard.IssueLine> =emptyList(),last:Long?=now-3*day,calls30:Int=5)=
        ContactCard("k",listOf(ContactCard.Person("pe_1","김민수","대표",false)),ContactCard.Company("co_1","탄탄이엔씨","철근"),last,"in",
            listOfNotNull(summaryAt?.let { ContactCard.Recent(it,"통화",summary) }),tasks,issues,emptyList(),now,calls30d=calls30)
    private fun of(c:ContactCard)=Content.of(c,now)

    // ---- the eight fixed cases of the first line ----
    @Test fun anItemDueYesterdayComesFirst() {
        val c=of(card(listOf(task("a","도면 받기",check="unsure"),task("b","견적서 보내기",due=midnight(-1)))))
        // v3.5 r15-0 (user 11/6): no deadline words on the card; the day it was asked for instead.
        assertEquals("견적서 보내기, 어제 요청",c.first);assertEquals(Content.RANK_DUE,c.rank);assertFalse(c.firstUnsure)
        assertFalse(c.first.contains("지났") || c.first.contains("까지"))
    }
    /** v6.7: an item due before yesterday, or one that looks finished, is named last and never on the first line. */
    @Test fun anOldDueItemAndAFinishedLookingOneNeverLead() {
        val old=task("a","옛 견적서",due=midnight(-2));val done=task("b","끝난 듯한 일",due=midnight(1)).copy(status="needs_confirmation")
        val summary=of(card(listOf(old,done)))
        assertEquals(Content.RANK_SUMMARY,summary.rank);assertEquals("옛 견적서",summary.task);assertEquals(1,summary.moreTasks);assertNull("nor on the locked screen",summary.publicTask)
        val issue=of(card(listOf(old,done),summaryAt=null,issues=listOf(ContactCard.IssueLine("2층 골조 공사","진행 중"))))
        assertEquals("2층 골조 공사, 진행 중",issue.first)
        assertEquals(Content.RANK_THIN,of(card(listOf(old,done),summaryAt=null)).rank)
        // The whole order: due soon, to check, no date or a later one, past, finished; the latest request first within a place.
        val all=listOf(done,old,task("c","더 옛 기한, 새 요청",requested=now-60_000,due=midnight(-9)),task("d","먼 일",due=midnight(8)),task("e","날짜 없는 일",requested=now-3*day),
            task("f","숫자 확인",check="unsure"),task("g","이레 뒤",due=midnight(7)),task("h","어제까지",due=midnight(-1)))
        assertEquals(listOf("h","g","f","d","e","c","a","b"),Content.ordered(all,now).map { it.id })
        // A doubtful number stays a check item however old its date.
        assertEquals("f",Content.ordered(listOf(task("e","날짜 없는 일"),task("f","숫자 확인",due=midnight(-9),check="unsure")),now).first().id)
    }
    /** v6.7: counted, how often an item more than 8 days past its day is what the caller's card says first. */
    @Test fun anItemLongPastDueOnTheFirstLineIsMarkedForTheCount() {
        assertTrue(of(card(listOf(task("a","도면 받기",due=midnight(-9),check="unsure")))).staleFirst)
        assertFalse(of(card(listOf(task("a","도면 받기",due=midnight(-8),check="unsure")))).staleFirst)
        assertFalse("not first",of(card(listOf(task("a","도면 받기",due=midnight(-9)),task("b","견적서 보내기",due=midnight(1))))).staleFirst)
        assertFalse("no day",of(card(listOf(task("a","도면 받기",check="unsure")))).staleFirst)
    }

    @Test fun anItemDueWithinSevenDaysBeatsACheckAndTheSummary() {
        val c=of(card(listOf(task("a","도면 받기",check="unsure"),task("b","견적서 보내기",due=midnight(2)))))
        assertEquals("견적서 보내기, 어제 요청",c.first);assertEquals(Content.RANK_DUE,c.rank)
        assertEquals("오늘 요청",Content.requestedWords(now-60_000,now));assertEquals("3일 전 요청",Content.requestedWords(now-3*day,now))
        assertEquals("요청한 일",Content.requestedWords(0,now))
    }
    @Test fun anItemToCheckBeatsTheSummaryWithTheBadgeInFront() {
        val c=of(card(listOf(task("a","철근 30톤 반입 확인",check="confusable"),task("b","견적서 보내기",due=midnight(10)))))
        assertEquals("철근 30톤 반입 확인, 어제 요청",c.first);assertEquals(Content.RANK_CHECK,c.rank);assertTrue(c.firstUnsure)
        assertTrue(c.noticeLines().first().endsWith(", 확인 필요"))
    }
    @Test fun aRecentSummaryBeatsWorkUnderWay() {
        val c=of(card(listOf(task("a","견적서 보내기",due=midnight(10))),issues=listOf(ContactCard.IssueLine("2층 골조 공사","진행 중"))))
        assertEquals("단가는 지난번과 같게 하기로 했어요",c.first);assertEquals(Content.RANK_SUMMARY,c.rank)
        assertEquals("견적서 보내기",c.task)
    }
    @Test fun aSummaryOlderThanFourteenDaysGivesWayToWorkUnderWay() {
        val c=of(card(listOf(task("a","견적서 보내기")),summaryAt=now-15*day,last=now-15*day))
        assertEquals("견적서 보내기, 어제 요청",c.first);assertEquals(Content.RANK_ONGOING,c.rank)
    }
    @Test fun anOngoingIssueWhenThereIsNoItem() {
        val c=of(card(summaryAt=null,issues=listOf(ContactCard.IssueLine("2층 골조 공사","다음 주 화요일 타설 예정이에요"))))
        assertEquals("2층 골조 공사, 다음 주 화요일 타설 예정이에요",c.first);assertEquals(Content.RANK_ONGOING,c.rank);assertNull(c.issue)
    }
    @Test fun nothingElseGivesTheThinLine() {
        val c=of(card(summaryAt=null))
        assertEquals("3일 전 통화, 30일간 5번",c.first);assertEquals(Content.RANK_THIN,c.rank);assertFalse(c.hasBody)
        val thin=Content.of(ContactCard("k",emptyList(),null,now-day,"in",emptyList(),emptyList(),emptyList(),emptyList(),now,ContactCard.Thin("현장",2)),now)
        assertEquals("어제 통화, 30일간 2번",thin.first);assertEquals("현장",thin.name)
    }
    @Test fun withinARankTheEarlierDueThenTheLatestRequest() {
        val c=of(card(listOf(task("a","나중 일",due=midnight(5)),task("b","먼저 일",due=midnight(3)))))
        assertEquals("먼저 일, 어제 요청",c.first);assertEquals("나중 일",c.task)
        val same=of(card(listOf(task("a","옛 요청",requested=now-5*day,due=midnight(3)),task("b","새 요청",requested=now-day,due=midnight(3)))))
        assertEquals("새 요청, 어제 요청",same.first)
        val ongoing=of(card(listOf(task("a","옛 요청",requested=now-5*day),task("b","새 요청",requested=now-day)),summaryAt=null))
        assertEquals("새 요청, 어제 요청",ongoing.first);assertEquals("옛 요청",ongoing.task)
    }

    // ---- the words ----
    @Test fun theFirstLineIsTwoLinesCutAtASpaceWithoutAnEllipsis() {
        val long="탄탄이엔씨와 삼층 타설 일정을 금요일로 정하고 철근 반입도 같은 날 오전으로 맞추기로 했어요."
        val c=of(card(summary=long))
        assertTrue(c.first,c.first.length<=Content.FIRST_CHARS)
        assertTrue(c.first,long.startsWith(c.first+" "))
        assertFalse(c.first.contains("…") || c.first.contains("..."))
        assertTrue(c.task==null || c.task!!.length<=Content.ROW_CHARS)
    }
    @Test fun phoneNumbersGoAmountsDatesAndCountsStay() {
        val c=of(card(listOf(task("a","010-2222-3333로 철근 대금 50만원 입금 확인, 3톤",due=midnight(1)))))
        assertFalse(c.first,c.first.contains("2222") || c.first.contains("3333"))
        assertTrue(c.first,c.first.contains("50만원") && c.first.contains("요청"))
        assertFalse(c.noticeLines().joinToString().contains("3333"))
    }
    @Test fun theSecondLineSaysWhoAndTheCompany() {
        assertEquals("김민수 대표, 탄탄이엔씨",of(card()).who)
    }
    @Test fun theNoticeAndTheStripFollowTheCardsOrder() {
        val c=of(card(listOf(task("a","견적서 보내기",due=midnight(2)),task("b","도면 받기"),task("c","단가표 받기")),issues=listOf(ContactCard.IssueLine("골조","진행"))))
        assertEquals(listOf("견적서 보내기, 어제 요청","탄탄이엔씨","체크할 일: 도면 받기 외 1개","진행 중인 일: 골조, 진행"),c.noticeLines())
        assertEquals("김민수 대표, 견적서 보내기, 어제 요청",c.strip())
        assertTrue(c.strip().length<=c.name.length+2+Content.STRIP_CHARS)
        val summary=of(card())
        assertEquals("단가는 지난번과 같게 하기로 했어요",summary.noticeLines().first())
        assertTrue(summary.strip(),summary.strip().startsWith("김민수 대표, 단가는 지난번과"))
    }

    // ---- v3.5 r15-0: the first line says where the item stands, never a deadline ----
    @Test fun theFirstLineSaysWhatTextsAndMailsLeftOnTheItemElseTheDayItWasAskedFor() {
        val mailed=ContactCard.Task("m","안전 점검 서류 보내기",now-3*day,"open","11/3 메일: 끝난 것으로 보여요",dueMs=midnight(-1))
        assertEquals("안전 점검 서류 보내기, 메일에서 끝난 것으로 보여요",of(card(listOf(mailed))).first)
        assertEquals("메일에서 끝난 것으로 보여요",Content.statusWords(mailed,now))
        assertEquals("문자에서 내용이 바뀐 것 같아요",Content.noteWords("11/4 문자: 내용이 바뀐 것 같아요, 견적서 다시 보내기"))
        assertNull(Content.noteWords("아무 형식 없는 메모"))
        assertEquals("메일에서 끝난 것으로 보여요",Content.statusWords(mailed.copy(status="needs_confirmation"),now))
        assertEquals("v6.7: the card does not ask","3일 전 요청",Content.statusWords(mailed.copy(status="needs_confirmation",aiNote=null),now))
        // A note that marks the item "확인 필요" (a confusable number) is not a status: the request day then.
        assertEquals("3일 전 요청",Content.statusWords(mailed.copy(tentative=true,checkReason=ContactCard.CHECK_CONFUSABLE),now))
        // Whatever the due date, no "까지" or "지났어요" anywhere on the card.
        listOf(-3L,0L,1L,3L,7L,20L).forEach { d ->
            val c=of(card(listOf(task("a","견적서 보내기",due=midnight(d)),task("b","도면 받기",due=midnight(d)))))
            (c.noticeLines()+c.strip()).forEach { l -> assertFalse(l,l.contains("까지") || l.contains("지났")) }
        }
    }
}
