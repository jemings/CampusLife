package campuslife.android

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubUrl
import campuslife.android.github.RigGround
import campuslife.android.ui.TestClock
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * The rule for the network, in place of an app that had none (D56): requests go only to GitHub's sign-in and API, through one file,
 * over TLS, and only after the user connected. Everything else the app does, it does alone (D50).
 */
@RunWith(AndroidJUnit4::class)
class NetworkRuleTest {
    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val sources = listOf("src/main/kotlin", "../wire/src/main", "../owner/src/main").map(::File)
        .flatMap { root -> root.walk().filter { it.extension == "kt" } }

    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val gitHub = FakeGitHub()

    @Test
    fun `one file opens connections, and nothing else in the app can`() {
        val opens = Regex("""java\.net\.(URL|HttpURLConnection|Socket|ServerSocket|DatagramSocket|InetAddress)\b|javax\.net\.|java\.net\.\*|openConnection|openStream|\bSocket\(|SocketChannel|WebView|DownloadManager|android\.net\.http|okhttp|ktor""")

        assertTrue(sources.size > 100)
        assertEquals(listOf("GitHubHttp.kt"), sources.filter { opens.containsMatchIn(it.readText()) }.map { it.name })
    }

    @Test
    fun `it speaks to two hosts of GitHub's, and nothing goes in the clear`() {
        assertEquals(setOf("github.com", "api.github.com"), GitHubUrl.HOSTS)
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC)
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue(Manifest.permission.INTERNET in asked)
    }

    @Test
    fun `every other address in the app is an address of no request`() {
        val address = Regex("""https?://[A-Za-z0-9.$\{}-]+""")
        val named = sources.flatMap { file -> address.findAll(file.readText()).map { "${file.name}: ${it.value}" } }.toSet()

        assertEquals(setOf("GitHubHttp.kt: https://\$WEB\$path", "GitHubHttp.kt: https://\$API\$path"), named)
    }

    /** The app's whole upkeep and every model, over a phone that never connected. */
    @Test
    fun `nothing is asked of GitHub before the user connects`() {
        val graph = graph(released = true)
        graph.upkeep.run()
        graph.settingsModel.load()
        graph.backup!!.look()

        val until = System.nanoTime() + 10_000_000_000
        while (graph.backup!!.connected.value == null && System.nanoTime() < until) Thread.sleep(20)
        assertNotNull(graph.backup!!.connected.value)
        assertEquals(emptyList<String>(), gitHub.asked)
    }

    @Test
    fun `an app without the secret offers no connection`() {
        assertNull(graph(released = false).backup)
        assertNull("as this build", AppGraph(app).backup)
    }

    /** The user says which (#312): what is in the code or the settings would be somebody's. */
    @Test
    fun `no account and no repository is named, but the name a new one is offered`() {
        val files = sources + File("src/main").walk().filter { it.extension == "xml" } + listOf(File("build.gradle.kts"))
        val quoted = files.flatMap { file ->
            Regex("""(?:github\.com|/repos|/users|/orgs|campuslife://github)/[^"\s<]+|[\w.-]*campuslife-[\w.-]+""").findAll(file.readText()).map { "${file.name}: ${it.value}" }
        }.toSet()

        // The GitHub App's own page, the name that is offered, and the tag of an alarm.
        assertEquals(setOf("GitHubConnection.kt: campuslife-backup", "BackupModel.kt: campuslife-backup", "AlarmScheduler.kt: campuslife-alarm"), quoted)
    }

    private fun graph(released: Boolean): AppGraph {
        val rig = GitHubRig(gitHub, File(folder.root, "unused"), TestClock { Instant.now() })
        return AppGraph(app, gitHub = RigGround(rig, released))
    }
}
