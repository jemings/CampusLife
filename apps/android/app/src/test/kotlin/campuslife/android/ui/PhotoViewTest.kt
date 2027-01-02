package campuslife.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.keys.Act
import campuslife.android.keys.LocalDoers
import campuslife.android.keys.doers
import campuslife.android.keys.press
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** A photo of a lecture: shown whole, zoomed, and a file that is none (#179 decisions 6 and 11). */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoViewTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private fun text(id: Int, vararg args: Any): String = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private fun picture(width: Int, height: Int): File = folder.newFile().also { file ->
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `a photo shows under its name, and zooms`() {
        compose.setContent { PhotoView(picture(400, 300), NAME, onLost = {}, onSave = null) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(NAME).fetchSemanticsNodes().isNotEmpty() }

        val photo = compose.onNodeWithTag(PHOTO_TAG)
        photo.assert(zoom(100))
        photo.performTouchInput { doubleClick() }
        photo.assert(zoom(200))
        photo.performTouchInput { pinch(center - Offset(10f, 0f), center - Offset(120f, 0f), center + Offset(10f, 0f), center + Offset(120f, 0f)) }
        photo.assert(zoom(400))
        photo.performTouchInput { doubleClick() }
        photo.assert(zoom(100))
        compose.onNodeWithContentDescription(NAME).assertIsDisplayed()
    }

    @Test
    fun `keys and a wheel with Ctrl zoom a photo`() {
        val doers = doers()
        compose.setContent { CompositionLocalProvider(LocalDoers provides doers) { PhotoView(picture(400, 300), NAME, onLost = {}, onSave = null) } }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(NAME).fetchSemanticsNodes().isNotEmpty() }
        val photo = compose.onNodeWithTag(PHOTO_TAG)

        compose.runOnIdle { assertTrue(doers.press(Act.ZOOM_IN)) }
        photo.assert(zoom(125))
        photo.performMultiModalInput {
            key { keyDown(Key.CtrlLeft) }
            mouse {
                moveTo(center)
                scroll(-40f)
            }
            key { keyUp(Key.CtrlLeft) }
        }
        photo.assert(zoom(400))
        compose.runOnIdle { assertTrue(doers.press(Act.ZOOM_RESET)) }
        photo.assert(zoom(100))
    }

    @Test
    fun `the zoom stays as the screen is made again`() {
        val again = StateRestorationTester(compose)
        val file = picture(400, 300)
        again.setContent { PhotoView(file, NAME, onLost = {}, onSave = null) }
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(NAME).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(PHOTO_TAG).performTouchInput { doubleClick() }

        again.emulateSavedInstanceStateRestore()

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(NAME).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(PHOTO_TAG).assert(zoom(200))
    }

    @Test
    fun `a photo is as large as it is, and one larger than a page may be is read smaller`() {
        assertEquals(400 to 300, sizeOf(picture(400, 300)))
        assertEquals(MAX_PAGE_SIDE to 819, sizeOf(picture(10_000, 1_000)))
    }

    /** As one a full disk cut short. */
    @Test
    fun `a photo cut short shows as far as it goes, and says so`() {
        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        // Every pixel its own, so that the picture data is long enough to be cut in.
        for (x in 0 until 400) for (y in 0 until 300) bitmap.setPixel(x, y, Color.rgb(x * 31 % 256, y * 17 % 256, x * y % 256))
        val whole = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val cut = folder.newFile().apply { writeBytes(whole.copyOf(whole.size / 2)) }
        assertFalse((photoOf(folder.newFile().apply { writeBytes(whole) }) as Photo.Shown).cut)

        compose.setContent { PhotoView(cut, NAME, onLost = {}, onSave = null) }

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithContentDescription(NAME).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(NAME).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.photo_cut)).assertIsDisplayed()
    }

    private fun sizeOf(file: File) = (photoOf(file) as Photo.Shown).bitmap.let { it.width to it.height }

    @Test
    fun `a file that is no picture says so and can be saved, and one gone is asked for again`() {
        var saves = 0
        var lost = 0
        assertEquals(Photo.Gone, photoOf(File(folder.root, "gone")))
        val broken = folder.newFile().apply { writeText("그림이 아닌 것") }
        compose.setContent {
            PhotoView(broken, NAME, onLost = { lost++ }, onSave = { saves++ })
            PhotoView(File(folder.root, "gone"), NAME, onLost = { lost++ }, onSave = null)
        }

        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text(R.string.photo_unreadable)).fetchSemanticsNodes().isNotEmpty() && lost > 0 }
        compose.onNodeWithText(text(R.string.materials_save)).performClick()
        assertEquals(1, saves)
        assertTrue(lost == 1)
    }

    private fun zoom(percent: Int) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.pdf_zoom, percent))

    private companion object {
        const val TIMEOUT = 10_000L
        const val NAME = "2026-03-02 10:10 사진"
    }
}
