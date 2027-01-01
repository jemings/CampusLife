package campuslife.android.github

import android.content.Context
import java.io.FileNotFoundException

/** What the connection to GitHub stands on: the network, the app's secret and the key of the phone. */
interface GitHubGround {
    val http: GitHubHttp

    /** Seals the tokens, and nothing else. */
    val sealer: Sealer

    /** The client secret of the GitHub App; null in an app that has none, and so cannot connect. */
    fun secret(): String?
}

/** The phone's own. `tools/apk_sign.py` puts the secret into the APK as it signs a release, and no other build has one. */
class ReleasedGround(private val context: Context) : GitHubGround {
    override val http: GitHubHttp = PlatformHttp()
    override val sealer: Sealer = GcmSealer({ KeystoreKey.forget(KEY) }) { KeystoreKey.get(KEY) }

    override fun secret(): String? = try {
        context.assets.open(SECRET).use { it.readBytes() }.decodeToString().trim().ifEmpty { null }
    } catch (_: FileNotFoundException) {
        null
    }

    companion object {
        /** Where among the assets the secret of a release is. */
        const val SECRET = "github-app-secret"
        private const val KEY = "github-connection"
    }
}
