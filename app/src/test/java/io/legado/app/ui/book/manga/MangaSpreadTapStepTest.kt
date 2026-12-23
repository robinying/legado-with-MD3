package io.legado.app.ui.book.manga

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MangaSpreadTapStepTest {

    @Test
    fun `mangaNextSpreadIndex steps through split wide page halves without skipping`() {
        // 模拟：第 0 页普通页，第 1 页宽页拆成两个 spread（index 1 和 2），第 2 页普通页（index 3）
        val spreadCount = 4
        assertEquals(1, mangaNextSpreadIndex(0, spreadCount, +1))
        assertEquals(2, mangaNextSpreadIndex(1, spreadCount, +1))
        assertEquals(3, mangaNextSpreadIndex(2, spreadCount, +1))
        assertNull(mangaNextSpreadIndex(3, spreadCount, +1))

        assertEquals(2, mangaNextSpreadIndex(3, spreadCount, -1))
        assertEquals(1, mangaNextSpreadIndex(2, spreadCount, -1))
        assertEquals(0, mangaNextSpreadIndex(1, spreadCount, -1))
        assertNull(mangaNextSpreadIndex(0, spreadCount, -1))
    }
}
