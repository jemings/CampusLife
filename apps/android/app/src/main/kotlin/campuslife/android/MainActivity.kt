package campuslife.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import campuslife.android.ui.CampusScreen
import campuslife.android.ui.PairingScreen
import campuslife.android.ui.QrScanner

class MainActivity : ComponentActivity() {
    companion object {
        const val LINK_TAB = 0
        const val CAMPUS_TAB = 1

        /** The tab an intent opens. */
        fun tabFor(intent: Intent?): Int = LINK_TAB
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val graph = (application as CampusLifeApplication).graph
        val pairing = graph.pairing
        pairing.load()
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    var tab by rememberSaveable { mutableIntStateOf(0) }
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        PrimaryTabRow(selectedTabIndex = tab) {
                            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(stringResource(R.string.tab_link)) })
                            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(stringResource(R.string.tab_campus)) })
                        }
                        when (tab) {
                            0 -> PairingScreen(pairing) { onText -> QrScanner(onText, Modifier.fillMaxSize()) }
                            else -> CampusScreen(graph.campus)
                        }
                    }
                }
            }
        }
    }
}
