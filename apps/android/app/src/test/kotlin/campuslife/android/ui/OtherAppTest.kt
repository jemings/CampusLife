package campuslife.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.MaterialShelf
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Material
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** "다른 앱으로 열기": by the press alone, as what the bytes say the file is, and with a word when no app takes it. */
@RunWith(AndroidJUnit4::class)
class OtherAppTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun text(id: Int, vararg args: Any): String = (app as Context).getString(id, *args)

    private fun file(name: String, detected: String?, declared: String? = null) = Thing.File(
        MaterialShelf.Entry(
            Attachment(
                id = "a", captureId = "c", blobSha256 = "5a".repeat(32), role = AttachmentRole.FILE, cloudPolicy = CloudPolicy.LOCAL_ONLY,
                originalFilename = name, declaredMime = declared, detectedMime = detected,
            ),
            null,
            Material.Unsupported,
        ),
    )

    private fun show(thing: Thing.File) = compose.setContent { ThingList(Stock(listOf(thing)), OnThing({}, {})) }

    private fun press(name: String) = compose.onNodeWithContentDescription(text(R.string.other_app_named, name)).performClick()

    @Test
    fun `a file the app does not show is handed over when it is pressed, and not before`() {
        val pptx = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        show(file("발표.pptx", pptx, declared = "application/pdf"))
        compose.waitForIdle()
        assertNull(shadowOf(app).nextStartedActivity)

        press("발표.pptx")

        val asked = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW to pptx, asked.action to asked.type)
        assertEquals(listOf("5a".repeat(32), pptx, "발표.pptx"), asked.data!!.pathSegments)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `with no app for the file the screen says so, and saving stays`() {
        shadowOf(app).checkActivities(true)
        show(file("과제.hwp", "application/x-hwp"))

        press("과제.hwp")

        compose.onNodeWithText(text(R.string.other_app_none)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.materials_save_named, "과제.hwp")).assertIsDisplayed()
    }

    /** What asks for a permission the app has not, or is another user's alone, is found by the system and then refused. */
    @Test
    fun `an app that may not be started is as none`() {
        val refusing = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) = throw SecurityException("Permission Denial: starting Intent")
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides refusing) { ThingList(Stock(listOf(file("과제.hwp", "application/x-hwp"))), OnThing({}, {})) }
        }

        press("과제.hwp")

        compose.onNodeWithText(text(R.string.other_app_none)).assertIsDisplayed()
    }

    /** The types of [file] apps are asked by, where only one that [takes] a type is there. */
    private fun asked(file: Thing.File, takes: (type: String?) -> Boolean): List<String?> {
        val asked = mutableListOf<String?>()
        val phone = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                asked += intent.type
                if (!takes(intent.type)) throw ActivityNotFoundException()
            }
        }
        compose.setContent { CompositionLocalProvider(LocalContext provides phone) { ThingList(Stock(listOf(file)), OnThing({}, {})) } }
        press(file.entry.attachment.originalFilename!!)
        return asked
    }

    @Test
    fun `an app that knows a HWP file by another of its names is found, and asked once`() {
        assertEquals(listOf("application/x-hwp", "application/haansofthwp"), asked(file("과제.hwp", "application/x-hwp")) { it == "application/haansofthwp" })
        compose.onNodeWithText(text(R.string.other_app_none)).assertDoesNotExist()
    }

    @Test
    fun `a file whose bytes tell nothing is said to be unknown, not of a kind the app does not show`() {
        show(file("모름.dat", "application/octet-stream", declared = "application/pdf"))

        compose.onNodeWithText(text(R.string.materials_unknown)).assertIsDisplayed()
    }

    @Test
    fun `an app is asked by the bytes, by what the sender said only of bytes that tell nothing, and by each name of a type`() {
        fun types(detected: String?, declared: String?) = Original.of(file("f", detected, declared).entry).types

        assertEquals(listOf("application/zip"), types("application/zip", "application/pdf"))
        assertEquals(listOf("image/gif", "application/octet-stream"), types("application/octet-stream", "image/gif"))
        assertEquals(listOf("application/octet-stream"), types(null, null))
        assertEquals("application/x-hwp" to 3, types("application/x-hwp", null).let { it.first() to it.size })
    }
}
