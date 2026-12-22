package campuslife.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import campuslife.android.R

/** Where the app opens (#15 decision 4). */
@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    Text(stringResource(R.string.app_name), modifier.padding(16.dp), style = MaterialTheme.typography.headlineSmall)
}
