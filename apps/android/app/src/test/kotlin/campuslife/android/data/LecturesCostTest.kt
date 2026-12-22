package campuslife.android.data

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.HubRows.id
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What "강의" costs to open over 1,200 sessions, each with a recording, five photos, a file and two notes (#179): the rows
 * its queries bring out of the store, counted by asking each query again. 로컬 합성: synthetic rows in memory on the
 * machine that runs the test, so the times it prints are no phone's.
 */
@RunWith(AndroidJUnit4::class)
class LecturesCostTest {
    @Test
    fun `the list reads the Items alone and a page its own session's rows, off the main thread`() {
        val asked = CopyOnWriteArrayList<Pair<String, List<Any?>>>()
        // Room refuses the main thread here, as in the app.
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CampusLifeDatabase::class.java)
            .setQueryCallback({ sql, args -> asked += sql to args.toList() }, Runnable::run)
            .build()
        try {
            runBlocking(Dispatchers.IO) { db.runInTransaction(Callable { seed(db) }) }
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            val lectures = Lectures(db, UserData(db), MutableStateFlow(FeedRead.WHOLE))

            asked.clear()
            val from = System.nanoTime()
            val list = runBlocking { withTimeout(120_000) { lectures.observeList().first() } }
            val listed = Duration.ofNanos(System.nanoTime() - from)
            val ofList = rowsOf(db, asked.toList())
            assertEquals(SESSIONS, list.courses.sumOf { it.lectures.size })

            asked.clear()
            val then = System.nanoTime()
            val detail = runBlocking { withTimeout(120_000) { lectures.observe(id(SESSIONS / 2)).first() } }
            val opened = Duration.ofNanos(System.nanoTime() - then)
            val ofPage = rowsOf(db, asked.toList())
            assertEquals(listOf(1, 5, 1, 1), listOf(detail.recordings, detail.photos, detail.files, detail.earlier).map { it.size })

            println(
                "로컬 합성: 강의 ${SESSIONS}개, 행 ${SESSIONS * ROWS}개 — 목록 ${ofList}행 ${listed.toMillis()} ms, " +
                    "강의 하나 ${ofPage}행 ${opened.toMillis()} ms",
            )
            assertTrue("the list read $ofList rows", ofList in SESSIONS..SESSIONS + COURSES)
            // Its own rows, and its course.
            assertTrue("a page read $ofPage rows", ofPage in ROWS..ROWS + 1)
        } finally {
            db.close()
        }
    }

    /** How many rows the queries [asked] of the app's tables bring. */
    private fun rowsOf(db: CampusLifeDatabase, asked: List<Pair<String, List<Any?>>>): Int = asked
        .filter { (sql, _) -> sql.trimStart().startsWith("SELECT") && "room_table_modification_log" !in sql }
        .sumOf { (sql, args) -> db.openHelper.readableDatabase.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { it.count } }

    private fun seed(db: CampusLifeDatabase) {
        for (course in 0 until COURSES) db.cache().put(HubRows.course(COURSE + course, "과목 $course"))
        for (at in 0 until SESSIONS) {
            fun row(nth: Int) = 1_000_000 + at * 100 + nth
            fun blob(nth: Int) = "%064x".format(row(nth))
            val rows = buildList {
                add(HubRows.lecture(at, "강의 $at", course = COURSE + at % COURSES, date = "2026-03-%02d".format(1 + at % 28)))
                add(HubRows.captured(row(0), "2026-03-02T01:00:00.000Z"))
                add(HubRows.relation("capture:${id(row(0))}", "about", "item:${id(at)}"))
                add(HubRows.attachment(row(1), row(0), blob(1), "audio_segment"))
                for (photo in 2..6) add(HubRows.attachment(row(photo), row(0), blob(photo), "photo"))
                add(HubRows.attachment(row(7), row(0), blob(7), "file", "$at.pdf", "application/pdf"))
                for (note in 8..9) add(HubRows.note(row(note), at, blob(note), "2026-03-0${note - 5}T05:00:00.000Z"))
            }
            check(rows.size == ROWS)
            rows.forEach(db.cache()::put)
        }
    }

    private companion object {
        const val SESSIONS = 1_200
        const val COURSES = 40
        const val COURSE = 900_000
        const val ROWS = 12
    }
}
