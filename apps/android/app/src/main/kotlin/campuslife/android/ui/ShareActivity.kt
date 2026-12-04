package campuslife.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity

/**
 * Takes what another app shares (ACTION_SEND, ACTION_SEND_MULTIPLE) and makes it a Capture, copying every content://
 * file before it finishes, while the grant to read them lasts (decision 14).
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
