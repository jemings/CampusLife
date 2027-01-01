package campuslife.android.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.github.Account
import campuslife.android.github.Chosen
import campuslife.android.github.Found
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Reach
import campuslife.android.github.Repository
import campuslife.android.github.Unfit
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Using
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Every state "데이터 백업" can be in, and what the user reads and can press there. */
@RunWith(AndroidJUnit4::class)
class BackupPartsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** One line for each case: what it says of how things stand, and every button in its order. */
    @Test
    fun `each state has its sentences and its buttons`() {
        val table = mapOf(
            BackupState.Reading to says(R.string.backup_reading).with(),
            BackupState.Unconnected() to says(R.string.backup_what_goes, R.string.backup_what_ai, R.string.backup_what_plain, R.string.backup_what_two_step, R.string.backup_what_original)
                .with(R.string.backup_connect),
            BackupState.Unconnected(Said.StillValid(Left.Valid(null, null))) to says(R.string.backup_said_valid, R.string.backup_what_goes)
                .with(R.string.backup_valid_open, R.string.backup_connect),
            BackupState.AtGitHub() to says(R.string.backup_under_way).with(),
            BackupState.AtGitHub(said = Said.NotThisOne) to says(R.string.backup_said_not_this_one, R.string.backup_under_way)
                .with(R.string.backup_under_way_again, R.string.backup_under_way_cancel),
            BackupState.NoBrowser to says(R.string.backup_said_no_browser).with(R.string.backup_under_way_again, R.string.backup_under_way_cancel),
            BackupState.Approving to says(WAITED, R.string.backup_approving).with(),
            BackupState.MustRenew("me/notes") to says(R.string.backup_renew, R.string.backup_renew_same).with(R.string.backup_renew_press, R.string.backup_end),
            BackupState.Ending to says(WAITED, R.string.backup_ending).with(),
            Choosing.Unlisted(null, News.Asked) to says(WAITED, R.string.backup_choose).with(R.string.backup_look, R.string.backup_end),
            Choosing.Unlisted(FIT, Said.Trouble(GitHubTrouble.Offline())) to says(R.string.backup_trouble_offline, R.string.backup_change, R.string.backup_change_what)
                .with(R.string.backup_change_not, R.string.backup_look),
            Choosing.Uninstalled("me", null, null) to says(R.string.backup_choose, R.string.backup_install, R.string.backup_install_none)
                .with(R.string.backup_install_open, R.string.backup_install_make, R.string.backup_look, R.string.backup_end),
            Choosing.Listed(reach(), null, null) to says(R.string.backup_none_seen).with(R.string.backup_make_press, R.string.backup_more, R.string.backup_look, R.string.backup_end),
            Choosing.Listed(reach(NOTES), null, null) to says(R.string.backup_seen).with(R.string.backup_make_press, R.string.backup_more, R.string.backup_look, R.string.backup_end),
            Choosing.Listed(reach(NOTES.copy(unfit = Unfit.PUBLIC)), null, null) to says(R.string.backup_seen_unfit)
                .with(R.string.backup_make_press, R.string.backup_more, R.string.backup_look, R.string.backup_end),
            Choosing.Listed(reach(NOTES), FIT, null) to says(R.string.backup_change_what, R.string.backup_none_other)
                .with(R.string.backup_change_not, R.string.backup_make_press, R.string.backup_more, R.string.backup_look),
            Choosing.Listed(reach(NOTES), null, null, question = NOTES) to says(R.string.backup_other)
                .with(R.string.backup_other_not, R.string.backup_other_use, R.string.backup_make_press, R.string.backup_more, R.string.backup_look, R.string.backup_end),
            Using.Asked(CHOSEN, null) to says(WAITED, R.string.backup_standing_asked).with(R.string.backup_look, R.string.backup_change, R.string.backup_end),
            Using.Fit(CHOSEN, null) to says(R.string.backup_chosen_private).with(R.string.backup_look, R.string.backup_change, R.string.backup_end),
            Using.Refused(CHOSEN, Unfit.PUBLIC, null) to says(R.string.backup_unfit_public, R.string.backup_unfit_now).with(R.string.backup_look, R.string.backup_change, R.string.backup_end),
            Using.Moved(CHOSEN, NOTES, null) to says(R.string.backup_moved).with(R.string.backup_moved_keep, R.string.backup_look, R.string.backup_change, R.string.backup_end),
            Using.Unknown(CHOSEN, null, null) to says(R.string.backup_standing_not_told).with(R.string.backup_look, R.string.backup_change, R.string.backup_end),
        )
        for ((state, expected) in table) {
            val parts = partsOf(state)
            assertEquals("$state says ${readIn(parts).map(::nameOf)}", emptyList<String>(), (expected.says - readIn(parts)).map(::nameOf))
            assertEquals("$state", expected.buttons.map(::nameOf), buttonsIn(parts).map(::nameOf))
        }
        assertEquals("a case that is not in the table", CASES, table.keys.map(::caseOf).toSet())
    }

    /** Every state the types allow, as far as its sentences differ. */
    @Test
    fun `no state is without a word, and none says two things that cannot both be`() {
        assertTrue("states: ${ALL.size}", ALL.size > 400 && ALL.map(::caseOf).toSet() == CASES)
        for (state in ALL) for (waited in listOf(false, true)) {
            val parts = partsOf(state, waited)
            val read = readIn(parts)
            assertTrue("$state", read.isNotEmpty())
            for (apart in NOT_TOGETHER) assertTrue("$state says ${read.intersect(apart).map(::nameOf)}", read.intersect(apart).size <= 1)
            assertEquals("one key for two parts of $state", parts.size, parts.map(::keyOf).toSet().size)
        }
    }

    @Test
    fun `GitHub is said to be asked just where the state is that of asking, and no press but the last one is taken there`() {
        for (state in ALL) {
            val parts = partsOf(state)
            assertEquals("$state", state.asks, WAITED in readIn(parts))
            if (!state.asks) assertEquals("$state", emptySet<Int>(), readIn(parts).intersect(UNDER_WAY))
            val pressed = parts.filterIsInstance<Part.Button>().filter { it.press is Press.Of && it.enabled } + parts.filterIsInstance<Part.Row>().filter { it.enabled }
            if (state.asks) assertEquals("$state", emptyList<Part>(), pressed)
        }
    }

    /** "‘다시 확인’을 누르세요" is no help where there is no such button. */
    @Test
    fun `a button that a sentence names is there`() {
        val labels = LABELS.map(context::getString)
        var named = 0
        for (state in ALL) {
            val parts = partsOf(state)
            val there = buttonsIn(parts).map(context::getString)
            for (line in linesIn(parts)) for (quoted in Regex("‘([^’]+)’").findAll(textOf(context, line.words)).map { it.groupValues[1] }.filter { it in labels }) {
                named++
                assertTrue("$state says to press $quoted", quoted in there)
            }
        }
        assertTrue(named > 50)
    }

    @Test
    fun `it is called private only where GitHub said so of that one, and the connection can be ended wherever there is one`() {
        for (state in ALL) {
            val parts = partsOf(state)
            assertEquals("$state", state is Using.Fit, R.string.backup_chosen_private in readIn(parts))
            val holds = state is BackupState.MustRenew || state is Using || state is Choosing && state.instead == null
            assertEquals("$state", holds, parts.any { it is Part.End })
        }
    }

    private class Expected(val says: List<Int>, val buttons: List<Int>)

    private fun says(vararg words: Int) = words.toList()

    private fun List<Int>.with(vararg buttons: Int) = Expected(this, buttons.toList())

    private fun linesIn(parts: List<Part>): List<Part.Line> = parts.flatMap { if (it is Part.Spoken) it.lines else listOfNotNull(it as? Part.Line) }

    /** Every sentence and title, those within sentences too, and [WAITED] for what shows that GitHub is waited for. */
    private fun readIn(parts: List<Part>): Set<Int> {
        fun idsOf(sentence: Sentence): List<Int> = listOf(sentence.id) + sentence.of.filterIsInstance<Sentence>().flatMap(::idsOf)
        val titles = parts.filterIsInstance<Part.Title>().map { it.text }
        val waits = if (parts.any { it is Part.Spoken && it.waited }) listOf(WAITED) else emptyList()
        return (linesIn(parts).flatMap { idsOf(it.words) } + titles + waits).toSet()
    }

    private fun buttonsIn(parts: List<Part>): List<Int> = parts.mapNotNull {
        when (it) {
            is Part.Button -> it.words.id
            is Part.End -> R.string.backup_end
            else -> null
        }
    }

    private fun nameOf(id: Int): String = context.resources.getResourceEntryName(id)

    /** A case that is new has to be named here, and then in the table and in [ALL]. */
    private fun caseOf(state: BackupState): String = when (state) {
        BackupState.Reading -> "Reading"
        is BackupState.Unconnected -> "Unconnected"
        is BackupState.AtGitHub -> "AtGitHub"
        BackupState.NoBrowser -> "NoBrowser"
        BackupState.Approving -> "Approving"
        is BackupState.MustRenew -> "MustRenew"
        BackupState.Ending -> "Ending"
        is Choosing.Unlisted -> "Unlisted"
        is Choosing.Uninstalled -> "Uninstalled"
        is Choosing.Listed -> "Listed"
        is Using.Asked -> "Asked"
        is Using.Fit -> "Fit"
        is Using.Refused -> "Refused"
        is Using.Moved -> "Moved"
        is Using.Unknown -> "Unknown"
    }

    private companion object {
        /** "GitHub의 답을 기다리고 있습니다", which stands by the bar that moves. */
        val WAITED = R.string.backup_busy

        val CASES = setOf(
            "Reading", "Unconnected", "AtGitHub", "NoBrowser", "Approving", "MustRenew", "Ending", "Unlisted", "Uninstalled", "Listed", "Asked", "Fit", "Refused", "Moved", "Unknown",
        )
        val CHOSEN = Chosen("me", Repository(7, 1, "me/notes", made = true))
        val FIT = Using.Fit(CHOSEN, null)
        val NOTES = Found(7, 1, "me/notes", null)
        val OTHER = Found(8, 2, "them/papers", null)

        fun reach(vararg repositories: Found, makes: Boolean = true, unread: Boolean = false) =
            Reach(Account(1, "me"), repositories.toList(), installed = true, makes = makes, narrow = null, more = false, unread = unread)

        val TROUBLES = listOf(
            GitHubTrouble.Offline(), GitHubTrouble.Slow(), GitHubTrouble.NotTrusted(), GitHubTrouble.Limited(61), GitHubTrouble.Down(502), GitHubTrouble.Forbidden(403), GitHubTrouble.Missing(),
            GitHubTrouble.Invalid(null, false), GitHubTrouble.Ended(), GitHubTrouble.NotKept(Left.Nothing), GitHubTrouble.NotKept(Left.Valid(1, 2)), GitHubTrouble.AppRefused(),
            GitHubTrouble.EmailUnconfirmed(), GitHubTrouble.Strange("synthetic"),
        )
        val APART: List<Said.Apart?> = TROUBLES.map(Said::Trouble) +
            listOf(null, Said.Declined, Said.Late, Said.Disconnected, Said.StillValid(Left.Valid(null, null)), Said.StillValid(Left.Valid(1, 2)), Said.NotStored, Said.NoBrowser)
        val WAITING: List<Said.Waiting?> = listOf(null, Said.NotThisOne, Said.NotStored)
        val NEWS: List<News?> = TROUBLES.map(Said::Trouble) +
            listOf(null, News.Asked, Said.Refused("me/notes", Unfit.ARCHIVED), Said.Refused(null, Unfit.GONE), Said.MaybeMade("mine"), Said.Hidden("mine"), Said.NotStored, Said.NoBrowser)
        val IN_USE: List<Said.InUse?> = TROUBLES.map(Said::Trouble) + listOf(null, Said.NotStored)

        val USING: List<Using> = listOf(CHOSEN, CHOSEN.copy(account = null)).flatMap { chosen ->
            (Note.entries + null).flatMap { note ->
                listOf(Using.Asked(chosen, note), Using.Fit(chosen, note), Using.Moved(chosen, OTHER, note)) +
                    Unfit.entries.map { Using.Refused(chosen, it, note) } + IN_USE.map { Using.Unknown(chosen, it, note) }
            }
        }
        val LISTED: List<Choosing> = NEWS.flatMap { news ->
            listOf(null, FIT, Using.Unknown(CHOSEN, null, null)).flatMap { instead ->
                listOf(
                    reach(), reach(NOTES), reach(NOTES, OTHER), reach(OTHER.copy(unfit = Unfit.PUBLIC)), reach(unread = true), reach(NOTES, makes = false),
                    reach(NOTES).copy(narrow = campuslife.android.github.GitHubConnection.INSTALL, more = true),
                ).flatMap { reach ->
                    (NewName.Fault.entries + null).flatMap { fault ->
                        listOfNotNull(
                            Choosing.Listed(reach, instead, news, NewName(fault = fault)),
                            reach.repositories.lastOrNull()?.let { Choosing.Listed(reach, instead, news, NewName(fault = fault), question = it) },
                        )
                    }
                } + Choosing.Unlisted(instead, news) + Choosing.Uninstalled("me", instead, news)
            }
        }
        val ALL: List<BackupState> = listOf(BackupState.Reading, BackupState.NoBrowser, BackupState.Approving, BackupState.Ending) +
            APART.flatMap { listOf(BackupState.Unconnected(it), BackupState.MustRenew(null, it), BackupState.MustRenew("me/notes", it)) } +
            WAITING.map { BackupState.AtGitHub(said = it) } + USING + LISTED

        /** What is said to go on. */
        val UNDER_WAY = setOf(R.string.backup_busy, R.string.backup_standing_asked, R.string.backup_approving, R.string.backup_ending)

        /** Of each of these at most one is true at a time. */
        val NOT_TOGETHER = listOf(
            // How the phone stands with GitHub.
            setOf(
                R.string.backup_reading, R.string.backup_what, R.string.backup_under_way, R.string.backup_approving, R.string.backup_renew, R.string.backup_ending, R.string.backup_choose,
                R.string.backup_change, R.string.backup_chosen,
            ),
            setOf(R.string.backup_said_no_browser, R.string.backup_under_way, R.string.backup_approving),
            setOf(R.string.backup_said_disconnected, R.string.backup_said_valid, R.string.backup_ending, R.string.backup_choose, R.string.backup_chosen, R.string.backup_under_way, R.string.backup_approving),
            // How the chosen repository stands.
            setOf(
                R.string.backup_chosen_private, R.string.backup_standing_asked, R.string.backup_standing_not_told, R.string.backup_moved, R.string.backup_unfit_public,
                R.string.backup_unfit_internal, R.string.backup_unfit_archived, R.string.backup_unfit_disabled, R.string.backup_unfit_read_only, R.string.backup_unfit_gone,
                R.string.backup_unfit_transferred, R.string.backup_unfit_unsaid,
            ),
            // What the account shows.
            setOf(R.string.backup_install, R.string.backup_none_seen, R.string.backup_none_other, R.string.backup_seen, R.string.backup_seen_unfit, R.string.backup_other),
            setOf(R.string.backup_none_seen, R.string.backup_unread),
            setOf(R.string.backup_make_press, R.string.backup_make_elsewhere),
            // GitHub has answered, or is waited for.
            setOf(R.string.backup_busy, R.string.backup_trouble_offline, R.string.backup_trouble_slow, R.string.backup_trouble_not_trusted, R.string.backup_said_maybe_made, R.string.backup_said_hidden),
        )

        val LABELS = listOf(
            R.string.backup_look, R.string.backup_connect, R.string.backup_under_way_again, R.string.backup_under_way_cancel, R.string.backup_renew_press, R.string.backup_install_open,
            R.string.backup_install_make, R.string.backup_more, R.string.backup_narrow_open, R.string.backup_make_press, R.string.backup_other_use, R.string.backup_other_not, R.string.backup_change,
            R.string.backup_change_not, R.string.backup_end, R.string.backup_valid_open,
        )
    }
}
