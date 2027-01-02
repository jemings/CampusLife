package campuslife.android.github

import campuslife.android.ui.TestClock
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** A key in memory in place of the phone's, as the JVM has no Android Keystore; [lose] is the phone losing it. */
class MemoryKey {
    private var key: SecretKey = made()
    val sealer: Sealer = GcmSealer({ lose() }) { key }

    fun lose() {
        key = made()
    }

    private fun made(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
}

/** A connection to [gitHub] kept in [file], and the same one as the next process finds it. */
class GitHubRig(val gitHub: FakeGitHub, val file: File, val clock: TestClock, val key: MemoryKey = MemoryKey()) {
    fun process(http: GitHubHttp = gitHub, secret: String = gitHub.secret) = GitHubConnection(http, ConnectionFile(file, key.sealer), secret, clock)

    /** Connected, as far as the approval goes. */
    fun approved(connection: GitHubConnection = process()): GitHubConnection = connection.also { it.returned(gitHub.approve(it.begin())) }
}

/** What [GitHubGround] is in a test: the [rig]'s GitHub, key and secret, or no secret as in an app that was not released. */
class RigGround(private val rig: GitHubRig, private val released: Boolean = true) : GitHubGround {
    override val http: GitHubHttp get() = rig.gitHub
    override val sealer: Sealer get() = rig.key.sealer

    override fun secret(): String? = rig.gitHub.secret.takeIf { released }
}

/** As the press on "GitHub 연결" does. */
fun GitHubConnection.begin(): GitHubUrl = held().begin()
