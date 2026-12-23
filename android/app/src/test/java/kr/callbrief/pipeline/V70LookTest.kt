package kr.callbrief.pipeline

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kr.callbrief.ProtectedTextHostTestBase
import kr.callbrief.ShadowTextAtomicFile
import kr.callbrief.ShadowTextKeys
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

/** v7.0, the new look, measured with real letters: the logo beside home's greeting at every letter size, a check row's second line
 * that breaks only between its pieces, and links that end at the page's right edge. Every name is made up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],shadows=[ShadowTextKeys::class,ShadowTextKeys.ExistingApprovedSettings::class,ShadowTextAtomicFile::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V70LookTest:ProtectedTextHostTestBase() {
    private fun views(v:View):List<View> =listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
    private fun activity(widthDp:Int,scale:Float):Activity {
        RuntimeEnvironment.setQualifiers("w${widthDp}dp-h800dp-port");RuntimeEnvironment.setFontScale(scale)
        return Robolectric.buildActivity(Activity::class.java).setup().get()
    }
    private fun lay(v:View,w:Int) { v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));v.layout(0,0,v.measuredWidth,v.measuredHeight) }

    @Test fun theLogoStaysBesideTheGreetingAndNeverCoversWords() {
        for(w in listOf(320,360,412)) for(scale in listOf(1f,1.3f,2f)) {
            val a=activity(w,scale);val label="${w}dp x$scale"
            val day=CallUi.meta(a,"12월 23일 (수)");val hello=CallUi.text(a,"좋은 아침이에요",CallUi.TITLE,true);val logo=CallUi.LogoView(a)
            val row=CallUi.HeroRow(a,day,hello,logo);lay(row,CallUi.dp(a,w-40))
            assertEquals(label,row.width,logo.right);assertEquals("$label: the greeting on one line",1,hello.layout.lineCount)
            assertTrue(label,logo.left>=day.right);assertTrue(label,if(row.beside) logo.left>=hello.right else logo.bottom<=hello.top)
            assertTrue("$label: inside the row",logo.top>=0 && hello.bottom<=row.height && logo.bottom<=row.height)
            if(scale==1f) assertTrue(label,row.beside)
        }
    }

    @Test fun aCheckRowsSecondLineBreaksOnlyBetweenItsPieces() {
        for(w in listOf(320,412)) for(scale in listOf(1f,1.3f)) {
            val a=activity(w,scale);val label="${w}dp x$scale"
            val item=OpenItem("t1","견적서 보내기","","open",1,"","박하늘 과장",company="가나종합건설산업",createdMs=System.currentTimeMillis(),tentative=true,recordId="r1")
            val row=CheckRows.row(Robolectric.buildActivity(MainActivity::class.java).get(),item,onDone={},personId="p1");lay(row,CallUi.dp(a,w-40))
            val meta=views(row).single { it.tag=="task_meta" } as ViewGroup
            val pieces=(0 until meta.childCount).map { meta.getChildAt(it) as TextView }
            assertEquals("확인 필요,",pieces.first().text.toString());assertEquals(CallUi.AMBER,pieces.first().currentTextColor)
            pieces.forEach { assertEquals("$label: '${it.text}' whole",1,it.layout.lineCount);assertTrue(label,it.right<=meta.width) }
            pieces.zipWithNext { p,q -> assertTrue("$label: in reading order",q.left>=p.right || q.top>p.top && q.left==0) }
            assertTrue("$label: the name takes a finger",pieces.single { it.tag=="task_who_person" }.height>=CallUi.dp(a,CallUi.LINK_DP))
            // The words of the second line start under the title, however tall the name's touch is.
            val title=views(row).single { it.tag=="task_title" }
            assertTrue("$label: ${meta.top+pieces.first().top} under ${title.bottom}",meta.top+pieces.first().top>=title.bottom)
        }
    }

    /** A name longer than the line wraps: its touch is no taller than its words then, and the line still stays under the title. */
    @Test fun aNameThatWrapsStaysUnderTheTitle() {
        val a=activity(320,1.3f)
        val item=OpenItem("t1","견적서 보내기","","open",1,"","가나종합건설산업 현장관리팀 박하늘 과장 대리인 정다온",createdMs=System.currentTimeMillis(),recordId="r1")
        val row=CheckRows.row(Robolectric.buildActivity(MainActivity::class.java).get(),item,onDone={},personId="p1");lay(row,CallUi.dp(a,280))
        val meta=views(row).single { it.tag=="task_meta" } as ViewGroup;val name=views(row).single { it.tag=="task_who_person" } as TextView
        assertTrue(name.layout.lineCount>1)
        assertTrue(meta.top+name.top>=views(row).single { it.tag=="task_title" }.bottom)
    }

    /** Home's call memo without a badge: the name takes a finger, and the words still follow each other closely. */
    @Test fun aMemosNameTakesAFingerWithoutMoreRoom() {
        for(scale in listOf(1f,1.3f)) {
            val a=activity(384,scale);val row=CallUi.memoRow(a,"오후 2:10","박하늘 과장","금요일로 옮기기로 했어요.",plain=true) {};lay(row,CallUi.dp(a,344))
            val who=views(row).single { it.tag=="memo_who" } as TextView;assertTrue(who.height>=CallUi.dp(a,44))
            val memo=views(row).filterIsInstance<TextView>().last();val head=views(row).single { it.tag=="memo_head" }
            val wordsBottom=head.top+who.top+(who.height+who.layout.height)/2
            assertTrue("x$scale: ${memo.top} after $wordsBottom",memo.top>=wordsBottom-1 && memo.top<=wordsBottom+CallUi.dp(a,4))
        }
    }

    @Test fun aSectionsLinkEndsAtTheEdgeOfThePage() {
        val a=activity(384,1f);val s=CallUi.section(a,"오늘 통화 메모","전체 보기 ›") {};lay(s,CallUi.dp(a,344))
        val link=views(s).filterIsInstance<TextView>().single { it.text.toString()=="전체 보기 ›" }
        assertEquals(s.width,link.right)
        assertTrue("no empty room after the words",link.width-link.paddingLeft-link.paint.measureText(link.text.toString())<=CallUi.dp(a,1))
        assertTrue(link.height>=CallUi.dp(a,48))
    }
}
