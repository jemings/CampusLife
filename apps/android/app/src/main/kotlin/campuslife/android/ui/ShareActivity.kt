package campuslife.android.ui

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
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
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import campuslife.android.CampusLifeApplication
import campuslife.android.R
import campuslife.android.capture.ContentFiles
import campuslife.android.capture.ShareCopies
import campuslife.android.capture.Shares
import campuslife.wire.Origin
import campuslife.wire.OriginType
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Takes what another app shares (ACTION_SEND, ACTION_SEND_MULTIPLE) and makes it a Capture, copying every content://
 * file before it finishes, while the grant to read them lasts (decision 14). The copy is held by a [ShareCopy], so a
 * screen turned while it copies finishes once it is done.
 */
class ShareActivity : ComponentActivity() {
    private val copy: ShareCopy by viewModels {
        viewModelFactory {
            initializer {
                // What the copy needs, taken now: the model outlives this screen, and must not hold it.
                val shared = intent
                val from = referrer?.takeIf { it.scheme == ANDROID_APP }?.host?.takeIf { it.isNotEmpty() }
                val resolver = application.contentResolver
                val graph = (application as CampusLifeApplication).graph
                val shares = graph.shares
                ShareCopy(createSavedStateHandle(), graph.shareCopies) { copyOf(shared, from, resolver, shares) }
            }
        }
    }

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
        val model = copy
        // The app tells how the share ended (ShareCopies); this screen only goes once it did.
        lifecycleScope.launch {
            model.said.filterNotNull().first()
            finish()
        }
    }

    private companion object {
        const val ANDROID_APP = "android-app"
    }
}

/**
 * The screen's hold on the copy of one share, which [copies] runs in the app's scope. A model made again after the
 * process died copies again unless its saved state says the copy ended: the grant to read lasts as long as the task.
 */
class ShareCopy(private val saved: SavedStateHandle, copies: ShareCopies, copy: () -> Int) : ViewModel() {
    /** What the user was told as the share ended, once the copy ended; null while it runs. */
    val said: StateFlow<Int?> = saved.getStateFlow(SAID, null)

    init {
        if (saved.get<Int>(SAID) == null) {
            val copying = copies.start(copy)
            viewModelScope.launch { saved[SAID] = copying.await() }
        }
    }

    private companion object {
        const val SAID = "said"
    }
}

private const val TAG = "ShareActivity"

/** Copies what [shared] carries into one Capture; returns what to tell the user. */
private fun copyOf(shared: Intent, from: String?, resolver: ContentResolver, shares: Shares): Int = try {
    val text = shared.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
    val files = ContentFiles.shared(resolver, streams(shared), shared.type)
    val kept = shares.keep(Origin(OriginType.SHARE, app = from), text, files)
    if (kept == null) R.string.share_nothing else R.string.share_kept
} catch (failure: Exception) {
    Log.w(TAG, "a share was not kept", failure)
    R.string.share_failed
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
