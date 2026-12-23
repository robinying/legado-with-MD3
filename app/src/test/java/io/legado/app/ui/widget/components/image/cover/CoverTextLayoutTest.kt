package io.legado.app.ui.widget.components.image.cover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverTextLayoutTest {

    @Test
    fun `toCodePointStrings keeps surrogate pairs intact`() {
        val text = "书\uD840\uDC00记\uD83D\uDCD6"
        assertEquals(listOf("书", "\uD840\uDC00", "记", "\uD83D\uDCD6"), text.toCodePointStrings())
    }

    @Test
    fun `vertical title aligns all columns to same top baseline and truncates within bounds`() {
        val chars = "这是一本非常非常长用于测试封面竖排自动截断的本地电子书名称".toCodePointStrings()
        val draws = layoutVerticalTitleChars(
            chars = chars,
            leftX = 36f,
            maxRightX = 140f,
            topBaselineY = 40f,
            bottomLimitY = 200f,
            charHeight = 40f,
            columnStep = 40f,
        )
        // maxRowsPerCol = (160 / 40) + 1 = 5; maxCols = ((140 - 36) / 40) + 1 = 3 -> total 15
        assertEquals(15, draws.size)
        assertEquals("…", draws.last().text)
        // Each column starts at exact same topBaselineY
        assertEquals(40f, draws[0].y, 0.01f)
        assertEquals(40f, draws[5].y, 0.01f)
        assertEquals(40f, draws[10].y, 0.01f)
        // Never overflows into author area
        assertTrue(draws.all { it.x <= 140f })
        assertTrue(draws.all { it.y <= 200f })
    }

    @Test
    fun `vertical author bottom-aligns and truncates when exceeding height`() {
        val shortAuthor = "鲁迅".toCodePointStrings()
        val shortDraws = layoutVerticalAuthorChars(
            chars = shortAuthor,
            x = 170f,
            topBaselineY = 40f,
            bottomBaselineY = 220f,
            charHeight = 30f,
        )
        assertEquals(2, shortDraws.size)
        assertEquals(190f, shortDraws[0].y, 0.01f)
        assertEquals(220f, shortDraws[1].y, 0.01f)

        val longAuthor = "这是一个特别特别长用来测试作者栏截断的名字".toCodePointStrings()
        val longDraws = layoutVerticalAuthorChars(
            chars = longAuthor,
            x = 170f,
            topBaselineY = 40f,
            bottomBaselineY = 220f,
            charHeight = 30f,
        )
        // maxRows = (180 / 30) + 1 = 7
        assertEquals(7, longDraws.size)
        assertEquals("…", longDraws.last().text)
        assertEquals(40f, longDraws.first().y, 0.01f)
        assertEquals(220f, longDraws.last().y, 0.01f)
    }

    @Test
    fun `defaultCoverPaletteFor is deterministic and differentiates light and dark`() {
        val a1 = defaultCoverPaletteFor("红楼梦", isNight = false)
        val a2 = defaultCoverPaletteFor("红楼梦", isNight = false)
        val aDark = defaultCoverPaletteFor("红楼梦", isNight = true)
        assertEquals(a1, a2)
        assertTrue(a1.topStart != aDark.topStart)

        val distinct = listOf("红楼梦", "三体", "百年孤独", "呐喊", "活着", "白夜行", "围城", "人间失格")
            .map { defaultCoverPaletteFor(it, isNight = false) }
            .toSet()
        assertTrue("Expected varied palettes across titles, got ${distinct.size}", distinct.size >= 3)
    }
}
