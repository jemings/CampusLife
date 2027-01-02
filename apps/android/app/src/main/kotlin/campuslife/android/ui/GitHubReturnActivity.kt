package campuslife.android.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity

/**
 * Where GitHub sends the browser back to (D56). It shows nothing: it hands the address on and has the app's own activity, as it was
 * left, show what comes of it. Any app or page can open it, so nothing is believed here.
 */
class GitHubReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val address = intent?.data
        // Made again after the system ended the process, it has handed the address on already.
        if (savedInstanceState == null && address != null) (application as CampusLifeApplication).graph.backup?.returned(address.toString())
        startActivity(
            Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_SHOW_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
