package campuslife.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.CampusLifeApplication
import campuslife.android.R
import campuslife.android.capture.ContentFiles
import campuslife.wire.Origin
import campuslife.wire.OriginType
import kotlin.concurrent.thread

/**
 * Takes what another app shares (ACTION_SEND, ACTION_SEND_MULTIPLE) and makes it a Capture, copying every content://
 * file before it finishes, while the grant to read them lasts (decision 14). The copy runs once per share, not again
 * when the screen is recreated.
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.share_copying))
                        LinearProgressIndicator()
                    }
                }
            }
        }
        if (savedInstanceState != null) return
        val shared = intent
        val app = application as CampusLifeApplication
        val from = referrer?.takeIf { it.scheme == ANDROID_APP }?.host
        thread(name = "share-copy") {
            val said = try {
                val text = shared.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                val files = ContentFiles.shared(contentResolver, streams(shared), shared.type)
                val kept = app.graph.shares.keep(Origin(OriginType.SHARE, app = from), text, files)
                if (kept == null) R.string.share_nothing else R.string.share_kept
            } catch (failure: Exception) {
                Log.w(TAG, "a share was not kept", failure)
                R.string.share_failed
            }
            runOnUiThread {
                Toast.makeText(this, said, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    /** The files an ACTION_SEND or ACTION_SEND_MULTIPLE carries. */
    private fun streams(shared: Intent): List<Uri> = when (shared.action) {
        Intent.ACTION_SEND -> listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                shared.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                shared.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            },
        )
        Intent.ACTION_SEND_MULTIPLE ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                shared.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                shared.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }.orEmpty()
        else -> emptyList()
    }

    private companion object {
        const val TAG = "ShareActivity"
        const val ANDROID_APP = "android-app"
    }
}
