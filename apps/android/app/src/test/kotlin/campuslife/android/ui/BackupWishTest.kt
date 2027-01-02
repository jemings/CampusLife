package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.github.Connection
import campuslife.android.github.ConnectionFile
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubRig
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.GitHubUrl
import campuslife.android.github.chosen
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Using
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A repository the user asked for that did not come, and may still: what every button, and every way out, does with it (D56). */
@RunWith(AndroidJUnit4::class)
class BackupWishTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** What a press or a way out does with what was asked for. */
    private enum class Then {
        /** It is given up: should it come after all, the app does not choose it. */
        ENDS,

        /** It is chosen when it comes, also by the next process. */
        KEEPS,

        /** It is asked for once more, and comes. */
        MAKES,
    }

    private val table: Map<String, Map<String, Then>> = mapOf(
        "Unlisted" to mapOf("LOOK" to Then.KEEPS, "the end" to Then.ENDS) + AWAY,
        "Unlisted, changing" to mapOf("CHANGE_NOT" to Then.ENDS, "LOOK" to Then.KEEPS) + AWAY,
        "Uninstalled" to mapOf("a page" to Then.KEEPS, "LOOK" to Then.KEEPS, "the end" to Then.ENDS) + AWAY,
        "Uninstalled, changing" to mapOf("CHANGE_NOT" to Then.ENDS, "a page" to Then.KEEPS, "LOOK" to Then.KEEPS) + AWAY,
        "Listed" to LIST + ("the end" to Then.ENDS) + AWAY,
        "Listed, changing" to LIST + ("CHANGE_NOT" to Then.ENDS) + AWAY,
        "Listed, question" to ASKED + ("the end" to Then.ENDS) + AWAY,
        "Listed, question, changing" to ASKED + ("CHANGE_NOT" to Then.ENDS) + AWAY,
        "Listed, typed" to LIST + ("the end" to Then.ENDS) + AWAY + ANOTHER_NAME,
        "Listed, changing, typed" to LIST + ("CHANGE_NOT" to Then.ENDS) + AWAY + ANOTHER_NAME,
        "Listed, question, typed" to ASKED + ("the end" to Then.ENDS) + AWAY + ANOTHER_NAME,
        "Listed, question, changing, typed" to ASKED + ("CHANGE_NOT" to Then.ENDS) + AWAY + ANOTHER_NAME,
        "MustRenew" to mapOf("CONNECT" to Then.KEEPS, "the end" to Then.ENDS) + AWAY,
        "MustRenew, changing" to mapOf("CONNECT" to Then.KEEPS, "the end" to Then.ENDS) + AWAY,
        "AtGitHub" to mapOf("CONNECT" to Then.KEEPS, "CANCEL" to Then.ENDS) + AWAY + AT_GITHUB,
        "AtGitHub, changing" to mapOf("CONNECT" to Then.KEEPS, "CANCEL" to Then.ENDS) + AWAY + AT_GITHUB + ("approved by an account with one repository" to Then.KEEPS),
        "NoBrowser" to mapOf("CONNECT" to Then.KEEPS, "CANCEL" to Then.ENDS) + AWAY + AT_GITHUB,
    )

    @Test
    fun `every button and every way out ends what was asked for, or keeps it`() {
        val wrong = mutableListOf<String>()
        fun on(what: String, step: () -> Unit) = runCatching(step).onFailure { wrong += "$what: ${it.message}" }
        for ((where, all) in table) {
            on(where) { assertEquals("can be done", all.keys, Phone(where).offered()) }
            for ((what, then) in all) on("$where, $what") { Phone(where).holds(what, then) }
        }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
    }

    /** One where the making of a repository had no answer and nothing came of it, as the user stands at [where] now. */
    private inner class Phone(where: String) {
        private var time = Instant.parse("2027-01-02T03:00:00Z")
        private val clock = TestClock { time }
        private val gitHub = FakeGitHub(clock)
        private val rig = GitHubRig(gitHub, File(folder.newFolder(), "connection"), clock)
        private val notes = gitHub.repo("notes")
        private val sketches = gitHub.repo("sketches")
        private val papers = gitHub.repo("papers", files = arrayOf("diary.md"))
        private var page: GitHubUrl? = null
        private var model = process()
        private val changes = "changing" in where
        private val mark: String

        init {
            gitHub.install(notes, sketches, papers)
            connect()
            if (changes) {
                pressRow(notes)
                model.change()
            }
            if ("question" in where) pressRow(papers)
            gitHub.instead = { if (it.method == "POST" && it.url.text.endsWith("/user/repos")) throw GitHubTrouble.Offline() else null }
            model.make()
            gitHub.instead = { null }
            mark = onDisk().wish!!.mark
            when (where.substringBefore(",")) {
                "Unlisted" -> {
                    gitHub.instead = { throw GitHubTrouble.Offline() }
                    another()
                    gitHub.instead = { null }
                }
                "Uninstalled" -> {
                    gitHub.installations.clear()
                    model.look()
                }
                "MustRenew" -> ended()
                "AtGitHub" -> {
                    ended()
                    model.connect()
                    page = model.state.value.page
                    model.opened()
                }
                "NoBrowser" -> {
                    ended()
                    model.connect()
                    page = model.state.value.page
                    model.opened(noBrowser = true)
                }
            }
            if ("typed" in where) model.rename("other")
            check(model.state.value.javaClass.simpleName == where.substringBefore(",")) { "$where is ${model.state.value}" }
            check(("question" in where) == ((model.state.value as? Choosing.Listed)?.question != null))
        }

        private fun process() = BackupModel(rig.process(gitHub), CoroutineScope(Dispatchers.Unconfined))

        private fun onDisk(): Connection = ConnectionFile(rig.file, rig.key.sealer).read()

        private fun connect() {
            model.look()
            model.connect()
            val page = model.state.value.page!!
            model.opened()
            model.returned(gitHub.approve(page))
        }

        private fun ended() {
            gitHub.revokeAll()
            model.look()
        }

        private fun another() {
            model = process()
            model.look()
        }

        private fun pressRow(repo: FakeGitHub.Repo) = model.choose((model.state.value as Choosing.Listed).reach.repositories.single { it.id == repo.id })

        fun offered(): Set<String> {
            val parts = partsOf(model.state.value, waited = true)
            val pressed = parts.flatMap { part ->
                when (part) {
                    is Part.Button -> when (part.press) {
                        is Press.Open -> listOf("a page")
                        Press.ToRestore -> emptyList()
                        Press.Of.MAKE -> listOf("MAKE", "MAKE, refused", "MAKE, offline")
                        else -> listOf(part.press.toString())
                    }.filter { part.enabled }
                    is Part.Row -> if (part.found.id == papers.id) listOf("a row of other things") else listOf("a row", "a row, offline")
                    is Part.NameField -> listOf("a name")
                    is Part.End -> listOf("the end")
                    is Part.Title, is Part.Line, is Part.Spoken, is Part.Search, is Part.Choice, is Part.Progress -> emptyList()
                }
            }
            val atGitHub = if (page != null) AT_GITHUB.keys else emptySet()
            return pressed.toSet() + AWAY.keys + atGitHub
        }

        private fun does(what: String) {
            when (what) {
                "the end" -> model.disconnect()
                "a page" -> model.opened()
                "a name" -> model.rename("other")
                "a row" -> pressRow(sketches)
                "a row of other things" -> pressRow(papers)
                "a row, offline" -> {
                    gitHub.instead = { throw GitHubTrouble.Offline() }
                    pressRow(sketches)
                    gitHub.instead = { null }
                }
                "MAKE, refused" -> {
                    gitHub.instead = { if (it.method == "POST" && it.url.text.endsWith("/user/repos")) FakeGitHub.answer(403, FakeGitHub.message("no")) else null }
                    model.make()
                    gitHub.instead = { null }
                }
                "MAKE, offline" -> {
                    gitHub.instead = { throw GitHubTrouble.Offline() }
                    model.make()
                    gitHub.instead = { null }
                }
                "folded" -> {
                    model.unseen()
                    model.look()
                }
                "another process" -> another()
                "approved" -> model.returned(gitHub.approve(page!!))
                "approved by another account" -> {
                    val first = gitHub.user
                    gitHub.user = gitHub.account()
                    gitHub.asked.clear()
                    model.returned(gitHub.approve(page!!))
                    check(model.state.value is Choosing && gitHub.asked.none { mark in it || "campuslife-backup" in it }) { "${model.state.value} after ${gitHub.asked}" }
                    gitHub.user = first
                    ended()
                }
                "approved by an account with one repository" -> {
                    val first = gitHub.user
                    val installed = gitHub.installations.toList()
                    gitHub.user = gitHub.account()
                    gitHub.installations.clear()
                    val only = gitHub.repo().also { gitHub.install(it) }
                    model.returned(gitHub.approve(page!!))
                    check(changes == (model.connected.value!!.chosen?.repository?.id != only.id)) { "${model.state.value}" }
                    gitHub.user = first
                    gitHub.installations.clear()
                    gitHub.installations += installed
                    ended()
                }
                "declined" -> model.returned(gitHub.decline(page!!))
                "turned away by GitHub" -> model.returned(gitHub.decline(page!!).replace("access_denied", "server_error").also { check("server_error" in it) })
                "too late" -> {
                    val address = gitHub.approve(page!!)
                    time = time.plusSeconds(7_200)
                    model.returned(address)
                }
                "another address" -> model.returned("campuslife://github?code=abc&state=def")
                else -> Press.Of.valueOf(what).does(model)
            }
        }

        /** It comes after all, and the user goes on without choosing: again in this process if it [stays], or in the next. */
        private fun comes(stays: Boolean): Long {
            val late = gitHub.repo("campuslife-backup").apply { description = "synthetic $mark" }
            if (gitHub.installations.isEmpty()) gitHub.install(notes, sketches, papers)
            gitHub.installations.single().repositories += late
            if (!stays) another()
            if (model.state.value is BackupState.AtGitHub || model.state.value == BackupState.NoBrowser || model.state.value is BackupState.MustRenew || model.state.value is BackupState.Unconnected) connect()
            repeat(2) { model.look() }
            if (model.state.value is Using) model.change()
            return late.id
        }

        fun holds(what: String, then: Then) {
            val before = onDisk().chosen?.repository?.id
            does(what)
            val wish = onDisk().wish
            when (then) {
                Then.ENDS -> {
                    assertNotEquals("still on the disk", mark, wish?.mark)
                    val chosen = onDisk().chosen?.repository?.id
                    if (!what.startsWith("a row") && what !in CHOOSES && what != "the end") assertEquals("another is chosen", before, chosen)
                    val late = comes(stays = true)
                    assertNotEquals("chosen although it was given up", late, model.connected.value!!.chosen?.repository?.id)
                    another()
                    if (model.state.value is Using) model.change()
                    assertNotEquals("chosen by the next process", late, model.connected.value!!.chosen?.repository?.id)
                }
                Then.KEEPS -> {
                    assertEquals("not on the disk", mark, wish?.mark)
                    val late = comes(stays = false)
                    assertEquals("not chosen", late, model.connected.value!!.chosen?.repository?.id)
                    assertTrue("${model.state.value}", model.connected.value!!.wish == null)
                }
                Then.MAKES -> {
                    val made = gitHub.installations.single().repositories.single { mark in it.description.orEmpty() }
                    assertEquals(made.id, model.connected.value!!.chosen?.repository?.id)
                }
            }
        }
    }

    private companion object {
        /** From every state: the phone is folded, or the app dies. */
        val AWAY = mapOf("folded" to Then.KEEPS, "another process" to Then.KEEPS)

        /** What GitHub's page, or anybody, sends back. */
        val AT_GITHUB = mapOf(
            "approved" to Then.KEEPS, "approved by another account" to Then.KEEPS, "declined" to Then.ENDS, "turned away by GitHub" to Then.KEEPS,
            "too late" to Then.KEEPS, "another address" to Then.KEEPS,
            // The only one there is becomes the chosen one by itself, where none was chosen before.
            "approved by an account with one repository" to Then.ENDS,
        )

        /** Once GitHub has said that the one asked for before is not there, one of another name takes its place, whether it is made or not. */
        val ANOTHER_NAME = mapOf("MAKE" to Then.ENDS, "MAKE, refused" to Then.ENDS)
        val CHOOSES = setOf("MAKE", "USE_EVEN_SO", "approved by an account with one repository")
        val LIST = mapOf(
            "a row" to Then.ENDS, "a row, offline" to Then.ENDS, "a row of other things" to Then.ENDS, "a name" to Then.KEEPS, "MAKE" to Then.MAKES, "MAKE, refused" to Then.KEEPS, "MAKE, offline" to Then.KEEPS, "a page" to Then.KEEPS,
            "LOOK" to Then.KEEPS,
        )
        val ASKED = mapOf(
            "USE_NONE" to Then.KEEPS, "USE_EVEN_SO" to Then.ENDS, "a name" to Then.KEEPS, "MAKE" to Then.MAKES, "MAKE, refused" to Then.KEEPS, "MAKE, offline" to Then.KEEPS, "a page" to Then.KEEPS, "LOOK" to Then.KEEPS,
        )
    }
}
