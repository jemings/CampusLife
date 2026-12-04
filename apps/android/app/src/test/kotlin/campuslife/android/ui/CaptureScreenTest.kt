package campuslife.android.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.CaptureOutbox.CaptureTransfer
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.time.Instant
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The capture screen shows each Capture's transfer state, the ACK and a previous Hub's answer too (decision Q1). */
@RunWith(AndroidJUnit4::class)
class CaptureScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `each capture shows where it came from and its transfer state, a previous Hub's answer too`() {
        val at = Instant.parse("2026-03-02T01:00:00Z")
        val entries = listOf(
            CaptureOutbox.Listed("1", Origin(OriginType.RECORD), at, CaptureTransfer.PENDING),
            CaptureOutbox.Listed("2", Origin(OriginType.CAMERA), at, CaptureTransfer.UPLOADING),
            CaptureOutbox.Listed("3", Origin(OriginType.SHARE, app = "com.example.notes"), at, CaptureTransfer.RETRY_WAIT),
            CaptureOutbox.Listed("4", Origin(OriginType.IMPORT), at, CaptureTransfer.COMMITTED),
            CaptureOutbox.Listed("5", Origin(OriginType.CAMERA), at, CaptureTransfer.NEEDS_ATTENTION),
            CaptureOutbox.Listed("6", Origin(OriginType.RECORD), at, CaptureTransfer.PREVIOUS_HUB),
        )

        compose.setContent { CaptureList(entries) }

        for (
            state in listOf(
                R.string.capture_transfer_pending,
                R.string.capture_transfer_uploading,
                R.string.capture_transfer_retry_wait,
                R.string.capture_transfer_committed,
                R.string.capture_transfer_needs_attention,
                R.string.capture_transfer_previous_hub,
            )
        ) {
            compose.onNodeWithText(context.getString(state)).assertIsDisplayed()
        }
        compose.onNodeWithText(context.getString(R.string.capture_kind_share)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.capture_kind_import)).assertIsDisplayed()
    }

    @Test
    fun `no capture yet says so`() {
        compose.setContent { CaptureList(emptyList()) }

        compose.onNodeWithText(context.getString(R.string.capture_none)).assertIsDisplayed()
    }
}
