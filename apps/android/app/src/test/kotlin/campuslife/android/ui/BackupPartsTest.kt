package campuslife.android.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.R
import campuslife.android.backup.Backup
import campuslife.android.backup.Halt
import campuslife.android.github.Account
import campuslife.android.github.Chosen
import campuslife.android.github.Found
import campuslife.android.github.GitHubConnection
import campuslife.android.github.GitHubConnection.Left
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Reach
import campuslife.android.github.Repository
import campuslife.android.github.Unfit
import campuslife.android.github.Wish
import campuslife.android.ui.BackupState.Choosing
import campuslife.android.ui.BackupState.Using
import campuslife.owner.Question
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Every state "데이터 백업" can be in, and what the user reads and can press there. */
@RunWith(AndroidJUnit4::class)
class BackupPartsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** What is read from the top, whole and in its order, and every button in its own. A sentence more is as wrong as one too few. */
    @Test
    fun `each state has its sentences and its buttons, and no others`() {
        for ((state, expected) in TABLE) {
            val parts = partsOf(state)
            assertEquals("$state", expected.says.map(::nameOf), readIn(parts).map(::nameOf))
            assertEquals("$state", expected.buttons.map(::nameOf), buttonsIn(parts).map(::nameOf))
        }
        assertEquals("a case that is not in the table", CASES, TABLE.map { caseOf(it.first) }.toSet())
        val read = TABLE.flatMap { it.second.says }.toSet()
        val never = ALL.flatMap { readIn(partsOf(it)) }.toSet() - read - WHYS
        assertEquals("sentences that no line of the table has", emptyList<String>(), never.map(::nameOf))
    }

    /** What went wrong, and why a repository is not used, have a sentence each. */
    @Test
    fun `no two reasons read alike`() {
        val troubles = TROUBLES.map { readIn(partsOf(BackupState.MustRenew(null, Said.Trouble(it)))).first() }
        assertEquals(TROUBLES.size - 1, (troubles - R.string.backup_trouble_not_kept_valid).toSet().size)
        assertEquals(Unfit.entries.size, Unfit.entries.map(::wordsOf).toSet().size)
        for (trouble in TROUBLES) for (state in listOf(Choosing.Unlisted(null, Said.NotDone(Said.Trouble(trouble))), Using.Unknown(CHOSEN, Said.NotDone(Said.Trouble(trouble)), null))) {
            assertEquals("$trouble", readIn(partsOf(BackupState.MustRenew(null, Said.Trouble(trouble)))).first(), readIn(partsOf(state)).first())
        }
    }

    /** Every state the types allow, as far as its sentences differ. */
    @Test
    fun `no state is without a word, and none says two things that cannot both be`() {
        assertTrue("states: ${ALL.size}", ALL.size > 400 && ALL.map(::caseOf).toSet() == CASES)
        for (state in ALL) for (waited in listOf(false, true)) {
            val parts = partsOf(state, waited = waited)
            val read = readIn(parts).toSet()
            assertTrue("$state", read.isNotEmpty())
            // While another is chosen, why one cannot be used is said of each by its name.
            for (apart in if (state is Choosing) NOT_TOGETHER else NOT_TOGETHER + setOf(STANDS)) assertTrue("$state says ${read.intersect(apart).map(::nameOf)}", read.intersect(apart).size <= 1)
            assertEquals("one key for two parts of $state", parts.size, parts.map(::keyOf).toSet().size)
        }
    }

    @Test
    fun `GitHub is said to be asked just where the state is that of asking, and no press but the last one is taken there`() {
        for (state in ALL) {
            val parts = partsOf(state)
            assertEquals("$state", state.asks, WAITED in readIn(parts))
            if (!state.asks) assertEquals("$state", emptySet<Int>(), readIn(parts).intersect(UNDER_WAY))
            if (state.asks) assertFalse("$state: what could not be read is over as GitHub is asked anew", state.said is Said.Reason)
            val pressed = parts.filterIsInstance<Part.Button>().filter { it.press is Press.Of && it.enabled } + parts.filterIsInstance<Part.Row>().filter { it.enabled }
            if (state.asks) assertEquals("$state", emptyList<Part>(), pressed)
        }
    }

    @Test
    fun `that one is waited for is said beside everything else, and that it can be made again only where it can`() {
        for (state in ALL) {
            val parts = partsOf(state)
            val wish = (state as? Choosing)?.wish
            val expected = when {
                wish == null -> emptySet()
                wish == OWN && R.string.backup_make_press in buttonsIn(parts) -> setOf(R.string.backup_said_not_made)
                else -> setOf(R.string.backup_said_not_seen)
            }
            assertEquals("$state", expected, readIn(parts).toSet().intersect(setOf(R.string.backup_said_not_made, R.string.backup_said_not_seen)))
        }
    }

    @Test
    fun `why the one in use cannot be used is said by its name while another is chosen`() {
        for (state in ALL.filterIsInstance<Choosing>()) {
            val why = when (val instead = state.instead) {
                is Using.Refused -> instead.why
                is Using.Moved -> Unfit.TRANSFERRED
                else -> null
            }
            val said = linesIn(partsOf(state).dropWhile { it is Part.Spoken }).filter { it.words.id == R.string.backup_unfit_of }
            assertEquals("$state", listOfNotNull(why).map { Part.Line(Sentence(R.string.backup_unfit_of, "me/notes", Sentence(wordsOf(it))), isWrong = true) }, said)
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

    /** What is said of the backups comes before the repository, and nothing that is said of that is other for it. */
    @Test
    fun `how the backup stands has its sentences and its buttons`() {
        for ((shown, expected) in COPIED) {
            val (state, copies) = shown
            val parts = partsOf(state, copies)
            val without = partsOf(state)
            assertEquals("$shown", expected.says.map(::nameOf), (readIn(parts) - readIn(without).toSet()).map(::nameOf))
            assertEquals("$shown", expected.buttons.map(::nameOf), (buttonsIn(parts) - buttonsIn(without).toSet()).map(::nameOf))
            assertEquals("$shown", without, parts.filter { it in without })
        }
    }

    @Test
    fun `each reason for no backup is said, once, with what can be done now`() {
        val said = HALTS.map { it to context.getString(wordsOf(it)) }
        assertEquals(said.size, said.map { it.second }.toSet().size)
        for ((halt, words) in said) {
            assertEquals("$halt: $words", halt is Halt.Passing, "저절로 다시" in words)
            if (halt is Halt.Asks) assertTrue(words, "이어 가거나" in words && "다른 저장소로 바꿀 수" in words && "이력에 남습니다" in words)
            for (state in USING) {
                val read = readIn(partsOf(state, copies(Copies.Doing.Halted(halt))))
                val isSaid = halt !is Halt.Unfit && state !is Using.Refused && state !is Using.Moved
                if (halt !is Halt.Unfit) assertEquals("$halt in $state", if (isSaid) 1 else 0, read.count { it == wordsOf(halt) })
            }
        }
    }

    @Test
    fun `whatever GitHub says of the repository, the backup beside it contradicts nothing`() {
        val doing = listOf(Copies.Doing.Nothing, Copies.Doing.Awaited, Copies.Doing.Under(0, 0), Copies.Doing.Under(1, 2)) + HALTS.map(Copies.Doing::Halted)
        val all = doing.flatMap { each ->
            listOf(copies(each), copies(each, last = null), copies(each, last = null, holdsNone = false)).flatMap { copies -> listOf(copies, copies.copy(waits = 0)) }.flatMap { copies -> listOf(copies, copies.copy(isLate = true)) }
        }
        val choosing = LISTED.filter { it.instead != null && it.news == null }
        for (state in choosing) for (copies in all) {
            val read = readIn(partsOf(state, copies))
            for (apart in NOT_TOGETHER) assertTrue("$state, $copies says ${read.intersect(apart).map(::nameOf)}", read.intersect(apart).size <= 1)
            assertEquals("$state, $copies", copies.isLate, R.string.backup_rows_late in read)
            if (copies.isLate) assertTrue("$state, $copies does not say why", WHY_LATE.any { it in read } || read.any { it == R.string.backup_unfit_of })
            assertEquals("$state, $copies", state.wish != null, R.string.backup_rows_apart in read)
            assertFalse("$state, $copies: there is no such button", R.string.backup_rows_press in read)
        }
        for (state in USING + BackupState.MustRenew("me/notes")) for (copies in all) {
            val parts = partsOf(state, copies)
            val read = readIn(parts)
            assertEquals("one key for two parts of $state, $copies", parts.size, parts.map(::keyOf).toSet().size)
            for (apart in NOT_TOGETHER) assertTrue("$state, $copies says ${read.intersect(apart).map(::nameOf)}", read.intersect(apart).size <= 1)
            assertTrue("$state, $copies: the originals", R.string.backup_originals_not in read)
            val pressed = parts.filterIsInstance<Part.Button>().filter { it.enabled && it.press !is Press.Open }
            if (state.asks) assertEquals("$state, $copies", emptyList<Part>(), pressed)
            if (state is Using.Refused || state is Using.Moved || copies.doing is Copies.Doing.Under) assertTrue("$state, $copies", pressed.none { it.press == Press.Of.BACK_UP })
            val goesOn = pressed.mapNotNull { (it.press as? Press.GoOn)?.commit }
            val asked = ((copies.doing as? Copies.Doing.Halted)?.why as? Halt.Asks)?.commit
            val isFit = state is Using && state !is Using.Refused && state !is Using.Moved
            assertEquals("$state, $copies", listOfNotNull(asked.takeIf { isFit && !state.asks }), goesOn)
            // Nothing comes by itself to a repository that may not be written to, or without an approval.
            val awaits = read.map(context::getString).filter { "저절로" in it || "되는 대로" in it }
            if (!isFit) assertEquals("$state, $copies", emptyList<String>(), awaits)
            if (copies.last == null) assertTrue("$state, $copies: no backup stays", R.string.backup_halt_last_stays !in read)
            val asks = (copies.doing as? Copies.Doing.Halted)?.why is Halt.Asks
            if (asks) assertTrue("$state, $copies: all is well beside a question", R.string.backup_rows_all !in read)
            val says = read.map(context::getString)
            if (says.any { "7일 넘게" in it }) assertTrue("$state, $copies: ten minutes after seven days", says.none { "10분" in it })
            if (copies.isLate) assertTrue("$state, $copies does not say why", WHY_LATE.any { it in read } || read.any { it in STANDS - R.string.backup_chosen_private } || state !is Using)
            if (says.any { "이미 백업이 있었습니다" in it }) assertTrue("$state, $copies: there is one and there is none", says.none { "아직 백업하지 않았습니다" in it })
            if (copies.last == null && !copies.holdsNone) assertTrue("$state, $copies says what is not known", read.none { it in setOf(R.string.backup_rows_none, R.string.backup_rows_left, R.string.backup_rows_wait, R.string.backup_rows_all) })
            if (says.any { "다음에 백업할 때" in it }) assertTrue("$state, $copies: none comes before the user did something", (copies.doing as? Copies.Doing.Halted)?.why.let { it == null || it is Halt.Passing })
            if (R.string.backup_rows_press in read) assertTrue("$state, $copies names a button that is not there", R.string.backup_now in buttonsIn(parts))
            if (copies.doing is Copies.Doing.Halted) assertTrue("$state, $copies: it was tried", R.string.backup_rows_awaited !in read)
        }
    }

    private fun linesIn(parts: List<Part>): List<Part.Line> = parts.flatMap { if (it is Part.Spoken) it.lines else listOfNotNull(it as? Part.Line) }

    /** Every sentence and title from the top, those within sentences after them, and [WAITED] for what shows that GitHub is waited for. */
    private fun readIn(parts: List<Part>): List<Int> {
        fun idsOf(sentence: Sentence): List<Int> = listOf(sentence.id) + sentence.of.filterIsInstance<Sentence>().flatMap(::idsOf)
        return parts.flatMap { part ->
            when (part) {
                is Part.Title -> listOf(part.text)
                is Part.Line -> idsOf(part.words)
                is Part.Spoken -> part.lines.flatMap { idsOf(it.words) } + listOfNotNull(WAITED.takeIf { part.waited })
                is Part.Button, is Part.End, is Part.Search, is Part.Row, is Part.NameField -> emptyList()
                is Part.Choice, is Part.Progress -> error("of another screen: $part")
            }
        }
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
        val PICKED = CHOSEN.copy(repository = CHOSEN.repository.copy(made = false))
        val FIT = Using.Fit(CHOSEN, null)
        val NOTES = Found(7, 1, "me/notes", null)

        /** What was asked for under the account that is shown, and under another. */
        val OWN = Wish("synthetic", 1, "mine")
        val ANOTHERS = Wish("synthetic", 2, "mine")
        val OTHER = Found(8, 2, "them/papers", null)

        fun reach(vararg repositories: Found, makes: Boolean = true, unread: Boolean = false) =
            Reach(Account(1, "me"), repositories.toList(), installed = true, makes = makes, narrow = null, more = false, unread = unread)

        val TROUBLES = listOf(
            GitHubTrouble.Unreached(), GitHubTrouble.Offline(), GitHubTrouble.Slow(), GitHubTrouble.NotTrusted(), GitHubTrouble.Limited(61), GitHubTrouble.Down(502), GitHubTrouble.Forbidden(403), GitHubTrouble.Missing(),
            GitHubTrouble.Invalid(null, false), GitHubTrouble.Ended(), GitHubTrouble.NotKept(Left.Nothing), GitHubTrouble.NotKept(Left.Valid(1, 2)), GitHubTrouble.AppRefused(),
            GitHubTrouble.EmailUnconfirmed(), GitHubTrouble.Strange("synthetic"),
        )
        val APART: List<Said.Apart?> = TROUBLES.map(Said::Trouble) +
            listOf(null, Said.Declined, Said.Late, Said.Disconnected, Said.StillValid(Left.Valid(null, null)), Said.StillValid(Left.Valid(1, 2)), Said.NotStored, Said.NoBrowser)
        val WAITING: List<Said.Waiting?> = listOf(null, Said.NotThisOne, Said.NotStored)
        val FORBIDDEN = Said.NotDone(Said.Trouble(GitHubTrouble.Forbidden(403)))
        val ANSWERS: List<Said.Answer> = TROUBLES.map { Said.NotDone(Said.Trouble(it)) } + listOf(
            Said.NotDone(Said.NotStored), Said.Refused(7, "me/notes", Unfit.ARCHIVED), Said.Refused(7, null, Unfit.GONE), Said.MaybeMade("mine"), Said.NoBrowser,
        )
        val NEWS: List<News?> = TROUBLES.map(Said::Trouble) + ANSWERS + ANSWERS.map(News::Asked) + listOf(null, News.Asked(), Said.NotStored)
        val NOT_DONE: List<Said.NotDone?> = listOf(null, FORBIDDEN, Said.NotDone(Said.NotStored))
        val IN_USE: List<Said.InUse?> = TROUBLES.map(Said::Trouble) + NOT_DONE + Said.NotStored
        val FAULTS: List<NewName.Fault?> = listOf(null, NewName.Fault.Taken, NewName.Fault.Refused, NewName.Fault.Hidden("mine"))

        val USING: List<Using> = listOf(CHOSEN, PICKED, CHOSEN.copy(account = null)).flatMap { chosen ->
            (Note.entries + null).flatMap { note ->
                NOT_DONE.flatMap { said ->
                    listOf(Using.Asked(chosen, note, said), Using.Fit(chosen, note, said), Using.Moved(chosen, OTHER, note, said)) + Unfit.entries.map { Using.Refused(chosen, it, note, said) }
                } + IN_USE.map { Using.Unknown(chosen, it, note) }
            }
        }
        val LISTED: List<Choosing> = NEWS.flatMap { news ->
            listOf(
                null to null, null to OWN, FIT to null, FIT to ANOTHERS, Using.Unknown(CHOSEN, null, null) to OWN, Using.Refused(CHOSEN, Unfit.PUBLIC, null) to null, Using.Moved(CHOSEN, OTHER, null) to OWN,
            ).flatMap { (instead, wish) ->
                listOf(
                    reach(), reach(NOTES), reach(NOTES, OTHER), reach(OTHER.copy(unfit = Unfit.PUBLIC)), reach(unread = true), reach(NOTES, makes = false),
                    reach(NOTES).copy(narrow = GitHubConnection.INSTALL, more = true),
                ).flatMap { reach ->
                    FAULTS.flatMap { fault ->
                        listOfNotNull(
                            Choosing.Listed(reach, instead, news, NewName(fault = fault), wish = wish),
                            reach.repositories.lastOrNull()?.let { Choosing.Listed(reach, instead, news, NewName(fault = fault), question = it, wish = wish) },
                        )
                    }
                } + Choosing.Unlisted(instead, news, wish) + Choosing.Uninstalled("me", instead, news, wish = wish)
            }
        }
        val ALL: List<BackupState> = listOf(BackupState.Reading, BackupState.NoBrowser, BackupState.Approving, BackupState.Ending) +
            APART.flatMap { said ->
                listOf(BackupState.Unconnected(said)) + listOf(null, "me/notes").flatMap { listOf(BackupState.MustRenew(it, said), BackupState.MustRenew(it, said, wished = "mine")) }
            } +
            WAITING.map { BackupState.AtGitHub(said = it) } + USING + LISTED

        /** What is said to go on. */
        val UNDER_WAY = setOf(R.string.backup_busy, R.string.backup_standing_asked, R.string.backup_approving, R.string.backup_ending)

        /** How the chosen repository stands. */
        val STANDS = setOf(
            R.string.backup_chosen_private, R.string.backup_standing_asked, R.string.backup_standing_not_told, R.string.backup_moved, R.string.backup_unfit_public,
            R.string.backup_unfit_internal, R.string.backup_unfit_archived, R.string.backup_unfit_disabled, R.string.backup_unfit_read_only, R.string.backup_unfit_gone,
            R.string.backup_unfit_transferred, R.string.backup_unfit_unsaid,
        )

        /** Of each of these at most one is true at a time. */
        val NOT_TOGETHER = listOf(
            // How the phone stands with GitHub.
            setOf(
                R.string.backup_reading, R.string.backup_what, R.string.backup_under_way, R.string.backup_approving, R.string.backup_renew, R.string.backup_ending, R.string.backup_choose,
                R.string.backup_change, R.string.backup_chosen,
            ),
            setOf(R.string.backup_said_no_browser, R.string.backup_under_way, R.string.backup_approving),
            setOf(R.string.backup_said_disconnected, R.string.backup_said_valid, R.string.backup_ending, R.string.backup_choose, R.string.backup_chosen, R.string.backup_under_way, R.string.backup_approving),
            // What the account shows.
            setOf(R.string.backup_install, R.string.backup_none_seen, R.string.backup_none_other, R.string.backup_seen, R.string.backup_seen_unfit, R.string.backup_other),
            setOf(R.string.backup_none_seen, R.string.backup_unread),
            setOf(R.string.backup_make_press, R.string.backup_make_elsewhere),
            // What came of asking for a new one.
            setOf(R.string.backup_trouble_offline, R.string.backup_trouble_unreached, R.string.backup_trouble_slow, R.string.backup_trouble_not_trusted, R.string.backup_said_maybe_made),
            setOf(R.string.backup_renew_same, R.string.backup_renew_wished),
            // How the backup stands.
            setOf(R.string.backup_rows_none, R.string.backup_rows_last, R.string.backup_rows_unknown, R.string.backup_rows_unknown_still),
            setOf(R.string.backup_rows_none, R.string.backup_said_holds_backup),
            setOf(R.string.backup_rows_all, R.string.backup_rows_wait, R.string.backup_rows_left, R.string.backup_rows_soon),
            setOf(R.string.backup_rows_late, R.string.backup_rows_wait, R.string.backup_rows_soon),
            setOf(
                R.string.backup_rows_awaited, R.string.backup_rows_looking, R.string.backup_rows_sending, R.string.backup_halt_cut_off, R.string.backup_halt_behind, R.string.backup_rows_not_begun,
                R.string.backup_rows_apart, R.string.backup_halt_unfit,
            ),
        )

        /** What the notification after seven days sends the user to read. */
        val WHY_LATE = (Halt.Stopped.entries + Halt.Passing.entries + Question.entries.map { Halt.Asks(it, "c0mm1t") }).map(::wordsOf) +
            reads(R.string.backup_halt_unfit, R.string.backup_rows_not_begun, R.string.backup_rows_apart, R.string.backup_rows_awaited, R.string.backup_rows_looking, R.string.backup_rows_sending)

        /** Each has a sentence of its own, which `no two reasons read alike` looks at. */
        val WHYS = TROUBLES.map { trouble -> partsOf(BackupState.MustRenew(null, Said.Trouble(trouble))).filterIsInstance<Part.Spoken>().single().lines.single().words.id }.toSet() +
            Unfit.entries.map(::wordsOf) + setOf(R.string.backup_valid_access)

        class Expected(val says: List<Int>, val buttons: List<Int>)

        fun reads(vararg words: Int) = words.toList()

        fun List<Int>.and(vararg buttons: Int) = Expected(this, buttons.toList())

        val GOES = reads(
            R.string.backup_what, R.string.backup_what_goes, R.string.backup_what_ai, R.string.backup_what_plain, R.string.backup_what_two_step, R.string.backup_what_original,
            R.string.backup_how, R.string.backup_how_approve, R.string.backup_how_install, R.string.backup_how_back,
        )
        val ON = reads(R.string.backup_how_approve, R.string.backup_how_install, R.string.backup_how_back)
        val INSTALL = reads(R.string.backup_account, R.string.backup_install, R.string.backup_how_install, R.string.backup_install_none)
        val CHOOSE = reads(R.string.backup_choose, R.string.backup_account)
        val CHANGE = reads(R.string.backup_change, R.string.backup_change_what, R.string.backup_account)
        val MAKE = reads(R.string.backup_make)
        val CHOSEN_ONE = reads(R.string.backup_chosen, R.string.backup_repository, R.string.backup_account)
        val MADE = reads(R.string.backup_chosen_made)
        val TO_LIST = intArrayOf(R.string.backup_make_press, R.string.backup_more, R.string.backup_look, R.string.backup_end)
        val TO_CHANGE = intArrayOf(R.string.backup_change_not, R.string.backup_make_press, R.string.backup_more, R.string.backup_look)
        private val TO_KEEP = intArrayOf(R.string.backup_look, R.string.backup_change, R.string.backup_end)
        val TO_USE = intArrayOf(R.string.restore_open, *TO_KEEP)
        val TO_MOVED = intArrayOf(R.string.restore_open, R.string.backup_moved_keep, *TO_KEEP)

        /** The first line of each case is the one the user is most likely to see. */
        val TABLE: List<Pair<BackupState, Expected>> = listOf(
            BackupState.Reading to reads(R.string.backup_reading).and(),

            BackupState.Unconnected() to GOES.and(R.string.backup_connect, R.string.restore_open),
            BackupState.Unconnected(Said.Disconnected) to (reads(R.string.backup_said_disconnected) + GOES).and(R.string.backup_connect, R.string.restore_open),
            BackupState.Unconnected(Said.StillValid(Left.Valid(null, null))) to (reads(R.string.backup_said_valid, R.string.backup_valid_unknown) + GOES)
                .and(R.string.backup_valid_open, R.string.backup_connect, R.string.restore_open),
            BackupState.Unconnected(Said.StillValid(Left.Valid(1, 2))) to (reads(R.string.backup_said_valid, R.string.backup_valid_refresh) + GOES)
                .and(R.string.backup_valid_open, R.string.backup_connect, R.string.restore_open),
            BackupState.Unconnected(Said.Declined) to (reads(R.string.backup_said_declined) + GOES).and(R.string.backup_connect, R.string.restore_open),
            BackupState.Unconnected(Said.Late) to (reads(R.string.backup_said_late) + GOES).and(R.string.backup_connect, R.string.restore_open),

            BackupState.AtGitHub() to reads(R.string.backup_under_way).and(),
            BackupState.AtGitHub(said = Said.NotThisOne) to (reads(R.string.backup_said_not_this_one, R.string.backup_under_way) + ON)
                .and(R.string.backup_under_way_again, R.string.backup_under_way_cancel),
            BackupState.NoBrowser to (reads(R.string.backup_said_no_browser) + ON).and(R.string.backup_under_way_again, R.string.backup_under_way_cancel),
            BackupState.Approving to reads(WAITED, R.string.backup_approving).and(),

            BackupState.MustRenew("me/notes") to reads(R.string.backup_renew, R.string.backup_renew_same).and(R.string.backup_renew_press, R.string.backup_end),
            BackupState.MustRenew(null) to reads(R.string.backup_renew).and(R.string.backup_renew_press, R.string.backup_end),
            BackupState.MustRenew("me/notes", wished = "mine") to reads(R.string.backup_renew, R.string.backup_renew_wished).and(R.string.backup_renew_press, R.string.backup_end),
            BackupState.MustRenew(null, Said.Trouble(GitHubTrouble.Ended()), wished = "mine") to reads(R.string.backup_trouble_ended, R.string.backup_renew, R.string.backup_renew_wished)
                .and(R.string.backup_renew_press, R.string.backup_end),
            BackupState.Ending to reads(WAITED, R.string.backup_ending).and(),

            Choosing.Unlisted(null, News.Asked()) to reads(WAITED, R.string.backup_choose).and(R.string.backup_look, R.string.backup_end),
            Choosing.Unlisted(null, Said.Trouble(GitHubTrouble.Offline())) to reads(R.string.backup_trouble_offline, R.string.backup_choose).and(R.string.backup_look, R.string.backup_end),
            Choosing.Unlisted(FIT, Said.Trouble(GitHubTrouble.Offline())) to reads(R.string.backup_trouble_offline, R.string.backup_change, R.string.backup_change_what)
                .and(R.string.backup_change_not, R.string.backup_look),

            Choosing.Unlisted(Using.Refused(PICKED, Unfit.PUBLIC, null), null) to
                reads(R.string.backup_change, R.string.backup_change_what, R.string.backup_unfit_of, R.string.backup_unfit_public).and(R.string.backup_change_not, R.string.backup_look),
            Choosing.Unlisted(null, Said.Trouble(GitHubTrouble.Offline()), OWN) to
                reads(R.string.backup_trouble_offline, R.string.backup_said_not_seen, R.string.backup_choose).and(R.string.backup_look, R.string.backup_end),

            Choosing.Uninstalled("me", null, null, wish = OWN) to (reads(R.string.backup_said_not_seen, R.string.backup_choose) + INSTALL)
                .and(R.string.backup_install_open, R.string.backup_install_make, R.string.backup_look, R.string.backup_end),
            Choosing.Uninstalled("me", null, null) to (reads(R.string.backup_choose) + INSTALL)
                .and(R.string.backup_install_open, R.string.backup_install_make, R.string.backup_look, R.string.backup_end),
            Choosing.Uninstalled("me", FIT, null) to (reads(R.string.backup_change, R.string.backup_change_what) + INSTALL)
                .and(R.string.backup_change_not, R.string.backup_install_open, R.string.backup_install_make, R.string.backup_look),
            Choosing.Uninstalled("me", null, Said.NoBrowser) to (reads(R.string.backup_said_no_browser, R.string.backup_choose) + INSTALL)
                .and(R.string.backup_install_open, R.string.backup_install_make, R.string.backup_look, R.string.backup_end),

            Choosing.Listed(reach(), null, null) to (CHOOSE + R.string.backup_none_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, null) to (CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES, OTHER), null, null) to (CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES.copy(unfit = Unfit.PUBLIC)), null, null) to (CHOOSE + R.string.backup_seen_unfit + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(unread = true), null, null) to (CHOOSE + R.string.backup_unread + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES, unread = true), null, null) to (CHOOSE + R.string.backup_seen + R.string.backup_unread + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES, makes = false), null, null) to (CHOOSE + R.string.backup_seen + MAKE + R.string.backup_make_elsewhere)
                .and(R.string.backup_more, R.string.backup_look, R.string.backup_end),
            Choosing.Listed(reach(NOTES).copy(narrow = GitHubConnection.INSTALL, more = true), null, null) to
                (CHOOSE + R.string.backup_narrow + R.string.backup_seen + R.string.backup_more_there + MAKE).and(R.string.backup_narrow_open, *TO_LIST),
            Choosing.Listed(reach(NOTES), FIT, null) to (CHANGE + R.string.backup_none_other + MAKE).and(*TO_CHANGE),
            Choosing.Listed(reach(NOTES, OTHER), FIT, null) to (CHANGE + R.string.backup_seen + MAKE).and(*TO_CHANGE),
            Choosing.Listed(reach(NOTES), null, null, question = NOTES) to (CHOOSE + R.string.backup_other + MAKE)
                .and(R.string.backup_other_not, R.string.backup_other_use, *TO_LIST),
            Choosing.Listed(reach(NOTES, OTHER), FIT, null, question = OTHER) to (CHANGE + R.string.backup_other + MAKE)
                .and(R.string.backup_change_not, R.string.backup_other_not, R.string.backup_other_use, R.string.backup_make_press, R.string.backup_more, R.string.backup_look),
            Choosing.Listed(reach(NOTES, OTHER), Using.Moved(PICKED, OTHER, null), null) to
                (reads(R.string.backup_change, R.string.backup_change_what, R.string.backup_unfit_of, R.string.backup_unfit_transferred, R.string.backup_account) + R.string.backup_seen + MAKE).and(*TO_CHANGE),
            // What is waited for, and what the last press came to, as it is said and as GitHub is asked anew.
            Choosing.Listed(reach(NOTES), null, null, wish = ANOTHERS) to (reads(R.string.backup_said_not_seen) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, FORBIDDEN, wish = OWN) to (reads(R.string.backup_trouble_forbidden, R.string.backup_said_not_made) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, FORBIDDEN) to (reads(R.string.backup_trouble_forbidden) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, News.Asked(FORBIDDEN)) to (reads(R.string.backup_trouble_forbidden, WAITED) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), FIT, Said.NotDone(Said.NotStored)) to (reads(R.string.backup_said_not_stored) + CHANGE + R.string.backup_none_other + MAKE).and(*TO_CHANGE),
            Choosing.Listed(reach(NOTES), null, Said.MaybeMade("mine")) to (reads(R.string.backup_said_maybe_made) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, null, wish = OWN) to (reads(R.string.backup_said_not_made) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, Said.Refused(7, "me/notes", Unfit.ARCHIVED)) to
                (reads(R.string.backup_unfit_of, R.string.backup_unfit_archived) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, Said.Refused(7, null, Unfit.GONE)) to (reads(R.string.backup_unfit_gone) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            // Of the name.
            Choosing.Listed(reach(NOTES), null, null, NewName(fault = NewName.Fault.Taken)) to (reads(R.string.backup_said_name_taken) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, null, NewName(fault = NewName.Fault.Refused)) to (reads(R.string.backup_said_name_refused) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),
            Choosing.Listed(reach(NOTES), null, null, NewName(fault = NewName.Fault.Hidden("mine"))) to (reads(R.string.backup_said_hidden) + CHOOSE + R.string.backup_seen + MAKE).and(*TO_LIST),

            Using.Fit(PICKED, null) to (CHOSEN_ONE + R.string.backup_chosen_private).and(*TO_USE),
            Using.Fit(CHOSEN, null) to (CHOSEN_ONE + R.string.backup_chosen_private + MADE).and(*TO_USE),
            Using.Fit(CHOSEN.copy(account = null), null) to (reads(R.string.backup_chosen, R.string.backup_repository, R.string.backup_chosen_private) + MADE).and(*TO_USE),
            Using.Fit(CHOSEN, Note.MADE_BEFORE) to (reads(R.string.backup_said_made_before) + CHOSEN_ONE + R.string.backup_chosen_private + MADE).and(*TO_USE),
            Using.Fit(PICKED, Note.HOLDS_BACKUP) to (reads(R.string.backup_said_holds_backup) + CHOSEN_ONE + R.string.backup_chosen_private).and(*TO_USE),
            Using.Asked(PICKED, null) to (reads(WAITED) + CHOSEN_ONE + R.string.backup_standing_asked).and(*TO_USE),
            Using.Asked(CHOSEN, null, FORBIDDEN) to (reads(R.string.backup_trouble_forbidden, WAITED) + CHOSEN_ONE + R.string.backup_standing_asked + MADE).and(*TO_USE),
            Using.Refused(PICKED, Unfit.PUBLIC, null) to (CHOSEN_ONE + R.string.backup_unfit_public + R.string.backup_unfit_now).and(*TO_USE),
            Using.Refused(CHOSEN, Unfit.PUBLIC, null) to (CHOSEN_ONE + R.string.backup_unfit_public + R.string.backup_unfit_now + MADE).and(*TO_USE),
            Using.Moved(PICKED, OTHER, null) to (CHOSEN_ONE + R.string.backup_moved).and(*TO_MOVED),
            Using.Moved(CHOSEN, OTHER, null, FORBIDDEN) to (reads(R.string.backup_trouble_forbidden) + CHOSEN_ONE + R.string.backup_moved + MADE).and(*TO_MOVED),
            Using.Unknown(PICKED, null, null) to (CHOSEN_ONE + R.string.backup_standing_not_told).and(*TO_USE),
            Using.Unknown(CHOSEN, Said.Trouble(GitHubTrouble.Offline()), null) to (reads(R.string.backup_trouble_offline) + CHOSEN_ONE + R.string.backup_standing_not_told + MADE).and(*TO_USE),
        )

        fun copies(doing: Copies.Doing, last: Backup? = Backup("a", "2026-03-02T00:00:00.000Z", 5, 4, "e"), waits: Int = 3, holdsNone: Boolean = last == null) =
            Copies(last, waits, doing, holdsNone = holdsNone)

        val HALTS: List<Halt> = Question.entries.map { Halt.Asks(it, "c0mm1t") } + Unfit.entries.map(Halt::Unfit) + Halt.Stopped.entries + Halt.Passing.entries
        val SO_FAR = reads(R.string.backup_rows, R.string.backup_rows_last)
        val NOT_SO = reads(R.string.backup_originals_not)
        val UNKNOWN = reads(R.string.backup_rows, R.string.backup_rows_unknown)
        val LATE = reads(R.string.backup_rows, R.string.backup_rows_late, R.string.backup_rows_last)
        val NOT_BEGUN = reads(R.string.backup_rows_not_begun, R.string.backup_rows_press)
        val CHANGING = Choosing.Unlisted(FIT, null, null)

        /** What is said and pressed for the backup, beside what is for the repository. */
        val COPIED: List<Pair<Pair<BackupState, Copies>, Expected>> = listOf(
            FIT to copies(Copies.Doing.Nothing) to (SO_FAR + R.string.backup_rows_wait + NOT_SO).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Nothing, waits = 0) to (SO_FAR + R.string.backup_rows_all + NOT_SO).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Nothing, last = null) to (reads(R.string.backup_rows, R.string.backup_rows_none, R.string.backup_rows_wait) + NOT_SO).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Nothing, last = null, waits = 0) to (reads(R.string.backup_rows, R.string.backup_rows_none) + NOT_SO).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Awaited) to (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_rows_awaited).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Under(0, 0)) to (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_rows_looking).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Under(500, 701)) to (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_rows_sending).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Passing.CUT_OFF)) to (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_halt_cut_off).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Asks(Question.BEHIND, "c0mm1t"))) to
                (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_halt_behind).and(R.string.backup_go_on, R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Stopped.FAILED)) to
                (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_halt_failed + R.string.backup_halt_last_stays).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Asks(Question.ANOTHER_PHONE, "c0mm1t")), waits = 0) to
                (SO_FAR + NOT_SO + R.string.backup_halt_another_phone).and(R.string.backup_go_on, R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Passing.DOWN), waits = 0) to (SO_FAR + R.string.backup_rows_all + NOT_SO + R.string.backup_halt_down).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Under(0, 0), waits = 0) to (SO_FAR + NOT_SO + R.string.backup_rows_looking).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Awaited, waits = 0) to (SO_FAR + NOT_SO + R.string.backup_rows_awaited).and(R.string.backup_now),
            // No try has looked yet.
            FIT to copies(Copies.Doing.Nothing, last = null, holdsNone = false) to (UNKNOWN + R.string.backup_rows_soon + NOT_SO).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Passing.UNREACHED), last = null, holdsNone = false) to (UNKNOWN + NOT_SO + R.string.backup_halt_unreached).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Stopped.NEWER_FORMAT), last = null, holdsNone = false) to
                (reads(R.string.backup_rows, R.string.backup_rows_unknown_still) + NOT_SO + R.string.backup_halt_newer).and(R.string.backup_now),
            FIT.copy(note = Note.HOLDS_BACKUP) to copies(Copies.Doing.Nothing, last = null) to (UNKNOWN + R.string.backup_rows_soon + NOT_SO).and(R.string.backup_now),
            // Seven days: why, in every case.
            FIT to copies(Copies.Doing.Nothing).copy(isLate = true) to (LATE + R.string.backup_rows_left + NOT_SO + NOT_BEGUN).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Nothing, waits = 0).copy(isLate = true) to (LATE + R.string.backup_rows_all + NOT_SO + NOT_BEGUN).and(R.string.backup_now),
            FIT to copies(Copies.Doing.Halted(Halt.Passing.DOWN)).copy(isLate = true) to (LATE + R.string.backup_rows_left + NOT_SO + R.string.backup_halt_down).and(R.string.backup_now),
            CHANGING to copies(Copies.Doing.Nothing).copy(isLate = true) to reads(R.string.backup_rows_late, R.string.backup_rows_not_begun).and(),
            CHANGING to copies(Copies.Doing.Halted(Halt.Passing.DOWN)) to reads().and(),
            CHANGING.copy(wish = OWN) to copies(Copies.Doing.Nothing) to reads(R.string.backup_rows_apart).and(),
            CHANGING.copy(wish = OWN) to copies(Copies.Doing.Halted(Halt.Passing.DOWN)).copy(isLate = true) to reads(R.string.backup_rows_late, R.string.backup_rows_apart).and(),
            // GitHub says now how the repository stands, and the backup what it was when it looked.
            FIT to copies(Copies.Doing.Halted(Halt.Unfit(Unfit.PUBLIC))) to (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_halt_unfit).and(R.string.backup_now),
            Using.Unknown(CHOSEN, null, null) to copies(Copies.Doing.Halted(Halt.Unfit(Unfit.PUBLIC))) to (SO_FAR + R.string.backup_rows_left + NOT_SO + R.string.backup_halt_unfit).and(R.string.backup_now),
            Using.Refused(CHOSEN, Unfit.PUBLIC, null) to copies(Copies.Doing.Nothing) to (SO_FAR + R.string.backup_rows_left + NOT_SO).and(),
            // It was tried again by itself, or the user was asked, while the repository could be used.
            Using.Refused(CHOSEN, Unfit.PUBLIC, null) to copies(Copies.Doing.Halted(Halt.Passing.DOWN)) to (SO_FAR + R.string.backup_rows_left + NOT_SO).and(),
            Using.Refused(CHOSEN, Unfit.PUBLIC, null) to copies(Copies.Doing.Halted(Halt.Asks(Question.BEHIND, "c0mm1t"))) to (SO_FAR + R.string.backup_rows_left + NOT_SO).and(),
            BackupState.MustRenew("me/notes") to copies(Copies.Doing.Nothing) to (SO_FAR + R.string.backup_rows_left + NOT_SO).and(),
        )

        val LABELS = listOf(
            R.string.backup_look, R.string.backup_connect, R.string.backup_under_way_again, R.string.backup_under_way_cancel, R.string.backup_renew_press, R.string.backup_install_open,
            R.string.backup_install_make, R.string.backup_more, R.string.backup_narrow_open, R.string.backup_make_press, R.string.backup_other_use, R.string.backup_other_not, R.string.backup_change,
            R.string.backup_change_not, R.string.backup_end, R.string.backup_valid_open, R.string.backup_now,
        )
    }
}
