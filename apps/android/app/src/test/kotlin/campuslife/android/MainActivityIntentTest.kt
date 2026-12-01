package campuslife.android

import android.content.Intent
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.alarm.AlarmScheduler
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The activity as an intent opens it: the wiring from the intent to the tab shown. */
@RunWith(AndroidJUnit4::class)
class MainActivityIntentTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun `a pre-class notification opens the app on recording, its course chosen`() {
        val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
        val intent = Intent(app, MainActivity::class.java)
            .setAction(AlarmScheduler.ACTION_RECORD)
            .putExtra(AlarmScheduler.EXTRA_COURSE_ID, COURSE)

        ActivityScenario.launch<MainActivity>(intent).use {
            compose.onNodeWithText(app.getString(R.string.tab_record)).assertIsSelected()
            assertEquals(COURSE, app.graph.record.course.value)
        }
    }

    @Test
    fun `opening the app seals a recording whose process died`() {
        val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
        var id = ""
        thread { id = app.graph.captures.open(Origin(OriginType.RECORD)) }.join()
        File(app.filesDir, "${AppGraph.RECORDINGS}/$id").apply { mkdirs() }.resolve("seg-00000.m4a").writeText("abc")

        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use {
            compose.waitUntil(10_000) {
                var open = true
                thread { open = app.graph.captures.isOpen(id) }.join()
                !open
            }
        }
    }

    private companion object {
        const val COURSE = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    }
}
