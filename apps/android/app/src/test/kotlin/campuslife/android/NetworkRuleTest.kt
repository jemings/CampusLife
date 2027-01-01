package campuslife.android

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GcmSealer
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubUrl
import campuslife.android.github.PlatformHttp
import campuslife.android.github.ReleasedGround
import campuslife.android.github.RigGround
import campuslife.android.ui.TestClock
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** Everything the app names that can reach a network, and everything from a library it is not known to have, by file. */
    @Test
    fun `only these files name anything of the network`() {
        val network = """(?:java\.net|javax\.net|java\.rmi|java\.nio\.channels|android\.net|android\.webkit|sun|com\.android|org\.apache)\.[\w.]+"""
        val known = """campuslife|androidx|android|kotlin|kotlinx\.(?:coroutines|serialization)|java\.(?:io|math|nio|security|text|time|util)|javax\.crypto"""
        val named = sources.flatMap { file ->
            val text = file.readText()
            val strange = Regex("""^import (?!(?:$known)\.)([\w.]+)""", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }
            val reaching = Regex("""(?<![\w.])$network""").findAll(text).map { it.value }
            // A java.io.File is a URI and so a URL with no import at all.
            val made = Regex("""\btoURL\(|\.openConnection\(|\.openStream\(|\bsetDataSource\((?!it\.fd\))""").findAll(text).map { it.value }
            (strange + reaching + made).map { file.name to it }
        }.toSet()

        assertTrue(sources.size > 100)
        assertEquals(
            setOf(
                "GitHubHttp.kt" to "java.net.HttpURLConnection",
                "GitHubHttp.kt" to "java.net.SocketTimeoutException",
                "GitHubHttp.kt" to "java.net.URI",
                "GitHubHttp.kt" to "java.net.URISyntaxException",
                "GitHubHttp.kt" to "java.net.URL",
                "GitHubHttp.kt" to "javax.net.ssl.SSLException",
                "GitHubHttp.kt" to ".openConnection(",
                "GitHubHttp.kt" to "toURL(",
                // Addresses that are read and written, and not asked.
                "ComingBack.kt" to "java.net.URI",
                "ComingBack.kt" to "java.net.URISyntaxException",
                "ComingBack.kt" to "java.net.URLDecoder",
                "GitHubConnection.kt" to "java.net.URLEncoder",
                // Files, and what other apps are given.
                "Disk.kt" to "java.nio.channels.FileChannel",
                "UnnamedOriginals.kt" to "android.webkit.MimeTypeMap",
            ) + URIS.map { it to "android.net.Uri" },
            named,
        )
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

        // The GitHub App's own page, the name that is offered, the tag of an alarm, and an address that is filled in.
        assertEquals(setOf("GitHubConnection.kt: campuslife-backup", "BackupModel.kt: campuslife-backup", "AlarmScheduler.kt: campuslife-alarm", "Repositories.kt: /repos/\$account/\$name"), quoted)
    }

    /** The app's own wiring, not a test's: [Unhurried][campuslife.android.github.Unhurried] stands before GitHub, and the connection is where no backup goes. */
    @Test
    fun `as the app is put together a limit is waited out, off the main thread, and the connection is in no backup`() {
        var elapsed = 0L
        val backup = graph(released = true) { elapsed }.backup!!
        val main = Thread.currentThread()
        gitHub.install(gitHub.repo(), gitHub.repo())
        backup.connect()
        await { backup.state.value.open != null }
        backup.returned(gitHub.approve(backup.state.value.open!!))
        await { backup.state.value.reach != null && !backup.state.value.busy }
        assertTrue(File(app.noBackupFilesDir, "github-connection").isFile)
        assertEquals(emptyList<File>(), app.dataDir.walk().filter { "github" in it.name && !it.startsWith(app.noBackupFilesDir) }.toList())

        var onMain = false
        gitHub.instead = {
            onMain = onMain || Thread.currentThread() === main
            FakeGitHub.answer(429, FakeGitHub.message("limit"), "retry-after" to "60")
        }
        backup.look()
        await { backup.state.value.said != null && !backup.state.value.busy }
        gitHub.asked.clear()
        gitHub.instead = { null }
        backup.look()
        await { !backup.state.value.busy }
        assertEquals(emptyList<String>(), gitHub.asked)
        assertFalse(onMain)

        elapsed += 60_000
        backup.look()
        await { !backup.state.value.busy }
        assertTrue(gitHub.asked.isNotEmpty())
    }

    /** What the phone itself gives is never run here; that it is what the app takes is. */
    @Test
    fun `the app as released stands on the phone's own network and key`() {
        val ground = ReleasedGround(app)

        assertTrue(ground.http is PlatformHttp)
        assertTrue(ground.sealer is GcmSealer)
    }

    private fun await(until: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!until()) {
            check(System.nanoTime() < end) { "waited in vain" }
            Thread.sleep(10)
        }
    }

    private fun graph(released: Boolean, elapsed: () -> Long = { 0 }): AppGraph {
        val rig = GitHubRig(gitHub, File(folder.root, "unused"), TestClock { Instant.now() })
        return AppGraph(app, elapsed = elapsed, gitHub = RigGround(rig, released))
    }

    private companion object {
        /** An address of the system's own content, or one for another app to open. */
        val URIS = listOf(
            "AlarmScheduler.kt", "BackupScreen.kt", "CampusScreen.kt", "CaptureModel.kt", "ContentFiles.kt", "DocumentWriter.kt", "EvidenceModel.kt",
            "HomeScreen.kt", "LecturesModel.kt", "MaterialsModel.kt", "MaterialsScreen.kt", "OriginalsProvider.kt", "ShareActivity.kt",
        )
    }
}
