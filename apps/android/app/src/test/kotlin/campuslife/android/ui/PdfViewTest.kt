package campuslife.android.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The PDF viewer around its document (#76 PR2): what it does with a file gone, a page it cannot draw, and its fd. */
@RunWith(AndroidJUnit4::class)
class PdfViewTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a file gone before the viewer opens it asks to open again`() {
        var lost = 0
        compose.setContent { PdfView(File(folder.root, "gone.pdf"), onLost = { lost++ }) }

        compose.waitUntil(5_000) { lost == 1 }
    }
}
