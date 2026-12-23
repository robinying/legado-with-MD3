package io.legado.app.model

import io.legado.app.data.entities.readRecord.ReadRecordSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ReadTimeTrackingTest {

    @Test
    fun `new session ignores stale process start timestamp`() {
        val processStart = 1_000_000L
        val enterReader = processStart + 40 * 60 * 1000L // 40 分钟后才进阅读页

        val outcome = computeReadTimeStep(
            currentSession = null,
            lastTickTime = processStart,
            now = enterReader,
            bookUrl = "book://1",
            bookName = "测试书",
            bookAuthor = "作者",
            durChapterIndex = 116,
        )

        assertNull(outcome.sessionToCommit)
        assertEquals(enterReader, outcome.updatedSession.startTime)
        assertEquals(enterReader, outcome.updatedSession.endTime)
        assertEquals(enterReader, outcome.nextReadStartTime)
    }

    @Test
    fun `normal reading step extends active session`() {
        val t0 = 10_000_000L
        val t1 = t0 + 90_000L // 1.5 分钟
        val existing = ReadRecordSession(
            deviceId = "",
            bookName = "测试书",
            bookAuthor = "作者",
            bookUrl = "book://1",
            startTime = t0,
            endTime = t0,
            words = 10,
        )

        val outcome = computeReadTimeStep(
            currentSession = existing,
            lastTickTime = t0,
            now = t1,
            bookUrl = "book://1",
            bookName = "测试书",
            bookAuthor = "作者",
            durChapterIndex = 11,
        )

        assertNull(outcome.sessionToCommit)
        assertEquals(t0, outcome.updatedSession.startTime)
        assertEquals(t1, outcome.updatedSession.endTime)
        assertEquals(11L, outcome.updatedSession.words)
    }

    @Test
    fun `idle gap exceeding maxStepMs commits old session and starts fresh`() {
        val t0 = 10_000_000L
        val t1 = t0 + 60_000L
        val tAfterSleep = t1 + 3 * 60 * 60 * 1000L // 锁屏/后台 3 小时
        val existing = ReadRecordSession(
            deviceId = "",
            bookName = "测试书",
            bookAuthor = "作者",
            bookUrl = "book://1",
            startTime = t0,
            endTime = t1,
            words = 10,
        )

        val outcome = computeReadTimeStep(
            currentSession = existing,
            lastTickTime = t1,
            now = tAfterSleep,
            bookUrl = "book://1",
            bookName = "测试书",
            bookAuthor = "作者",
            durChapterIndex = 10,
        )

        val committed = outcome.sessionToCommit
        assertNotNull(committed)
        assertEquals(60_000L, committed!!.endTime - committed.startTime)
        assertEquals(tAfterSleep, outcome.updatedSession.startTime)
        assertEquals(tAfterSleep, outcome.updatedSession.endTime)
    }

    @Test
    fun `clock rollback does not corrupt session endTime`() {
        val t0 = 10_000_000L
        val t1 = t0 + 30_000L
        val tRollback = t0 - 5_000L
        val existing = ReadRecordSession(
            deviceId = "",
            bookName = "测试书",
            bookAuthor = "作者",
            bookUrl = "book://1",
            startTime = t0,
            endTime = t1,
            words = 10,
        )

        val outcome = computeReadTimeStep(
            currentSession = existing,
            lastTickTime = t1,
            now = tRollback,
            bookUrl = "book://1",
            bookName = "测试书",
            bookAuthor = "作者",
            durChapterIndex = 10,
        )

        assertNull(outcome.sessionToCommit)
        assertEquals(t1, outcome.updatedSession.endTime)
        assertEquals(tRollback, outcome.nextReadStartTime)
    }
}
