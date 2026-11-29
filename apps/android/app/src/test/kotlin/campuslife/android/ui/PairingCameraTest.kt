package campuslife.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.link.LinkRig
import campuslife.android.link.SentSecrets
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The camera permission as the pairing screen asks for it; Robolectric starts with it refused. */
@RunWith(AndroidJUnit4::class)
class PairingCameraTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var rig: LinkRig

    @Before
    fun open() {
        rig = LinkRig(folder.root)
        val model = PairingModel(rig.link, CoroutineScope(Dispatchers.Unconfined), "phone", SentSecrets(File(folder.root, "sent")))
        shadowOf(compose.activity.application).denyPermissions(Manifest.permission.CAMERA)
        compose.setContent { PairingScreen(model) { Text(SCANNER) } }
    }

    @After
    fun close() = rig.close()

    @Test
    fun `scanning again after the camera was refused asks for it again`() {
        compose.onNodeWithText(text(R.string.pairing_scan)).performClick()
        val asked = shadowOf(compose.activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA), asked.requestedPermissions.toList())
        refuse(asked.requestCode)

        compose.onNodeWithText(text(R.string.pairing_scan)).performClick()

        assertNotSame(asked, shadowOf(compose.activity).lastRequestedPermission)
    }

    @Test
    fun `a camera refused for good points to the settings`() {
        compose.onNodeWithText(text(R.string.pairing_scan)).performClick()

        refuse(shadowOf(compose.activity).lastRequestedPermission.requestCode)

        compose.onNodeWithText(text(R.string.pairing_camera_settings)).assertIsDisplayed()
        compose.onNodeWithText(SCANNER).assertDoesNotExist()
    }

    @Test
    fun `a camera allowed in the settings is used once the app is back`() {
        compose.onNodeWithText(text(R.string.pairing_scan)).performClick()
        compose.onNodeWithText(SCANNER).assertDoesNotExist()

        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.CAMERA)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)

        compose.onNodeWithText(SCANNER).assertIsDisplayed()
    }

    /** The user refused the camera in the dialog; Robolectric shows no rationale, as for a refusal for good. */
    @Suppress("DEPRECATION")
    private fun refuse(requestCode: Int) {
        compose.runOnUiThread {
            compose.activity.onRequestPermissionsResult(
                requestCode,
                arrayOf(Manifest.permission.CAMERA),
                intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }
        compose.waitForIdle()
    }

    private fun text(id: Int) = compose.activity.getString(id)

    private companion object {
        const val SCANNER = "scanner"
    }
}
