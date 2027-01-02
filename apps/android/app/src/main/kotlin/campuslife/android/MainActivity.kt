package campuslife.android

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.agenda.ItemCreate
import campuslife.android.alarm.AlarmScheduler
import campuslife.android.keys.Doers
import campuslife.android.keys.listed
import campuslife.android.lectures.Lecture
import campuslife.android.search.Hit
import campuslife.android.ui.AgendaScreen
import campuslife.android.ui.AppLayout
import campuslife.android.ui.AppShell
import campuslife.android.ui.AppWindow
import campuslife.android.ui.CampusScreen
import campuslife.android.ui.CaptureScreen
import campuslife.android.ui.CardsOfLecture
import campuslife.android.ui.CardsScreen
import campuslife.android.ui.DeletingDialog
import campuslife.android.ui.EvidenceSources
import campuslife.android.ui.HomeScreen
import campuslife.android.ui.InboxScreen
import campuslife.android.ui.LecturesScreen
import campuslife.android.ui.LocalDeletion
import campuslife.android.ui.LocalRenaming
import campuslife.android.ui.NotesScreen
import campuslife.android.ui.RecordScreen
import campuslife.android.ui.RenamingDialog
import campuslife.android.ui.SearchDetail
import campuslife.android.ui.SearchScreen
import campuslife.android.ui.SettingsPage
import campuslife.android.ui.SettingsPages
import campuslife.android.ui.TrashScreen
import campuslife.android.ui.begunOf
import campuslife.android.ui.besideHinge
import campuslife.android.ui.cardsOf
import campuslife.android.ui.deletingLine
import campuslife.android.ui.rememberCardPlace
import campuslife.android.ui.statusLines
import campuslife.android.ui.toBundle
import campuslife.android.ui.trashLine
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var tab by mutableStateOf(Destination.HOME)

    /** The tab shown, for the tests of what an intent or a restore opens. */
    internal val shown: Destination get() = tab

    /** What the keys of a hardware keyboard come to on this screen. */
    internal val doers by lazy { Doers((application as CampusLifeApplication).graph.shortcuts) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        tab = savedInstanceState?.getString(DESTINATION)?.let(::destinationNamed) ?: tabFor(intent)
        val graph = (application as CampusLifeApplication).graph
        // The Item open, what was typed on the Inbox, the review going on and the lecture read are the models', which a process the system
        // killed lost.
        if (graph.beginsProcess() && savedInstanceState != null) {
            savedInstanceState.getString(OPEN_ITEM)?.takeIf(UUID::matches)?.let(graph.agenda::open)
            savedInstanceState.getBundle(AGENDA)?.let { graph.agenda.restore(it) }
            savedInstanceState.getBundle(ITEM_TYPED)?.let(graph.agenda.editor::restore)
            savedInstanceState.getBundle(RENAMING)?.let(graph.renaming::restore)
            savedInstanceState.getBundle(INBOX)?.let { graph.inbox.restore(begunOf(it)) }
            savedInstanceState.getBundle(CARDS)?.let { graph.cards.restore(cardsOf(it)) }
            savedInstanceState.getBundle(CARD_FORMS)?.let { graph.cards.writer.restore(it, graph.items::itemOrTrashed) }
            savedInstanceState.getBundle(LECTURES)?.let { graph.lectures.restore(it) }
            savedInstanceState.getBundle(STOCK)?.let { graph.stock.restore(it) }
            savedInstanceState.getBundle(UNNAMED)?.let { graph.unnamed.restore(it) }
            savedInstanceState.getBundle(NOTES)?.let { graph.notes.restore(it) }
            savedInstanceState.getBundle(SEARCH)?.let { graph.search.restore(it) }
        }
        if (savedInstanceState == null) follow(intent)
        // A process the system killed, or an exact-alarm permission taken back, leaves no alarms until a plan.
        thread(name = "alarm-plan") { graph.alarms.replan() }
        setContent {
            val settings by graph.settingsModel.state.collectAsState()
            val awaiting by graph.inbox.awaiting.collectAsStateWithLifecycle()
            val recording by graph.record.state.collectAsStateWithLifecycle()
            val timetable by graph.record.timetable.collectAsStateWithLifecycle()
            val copies = graph.backup?.copies?.collectAsStateWithLifecycle()?.value
            val damagedKept = settings.damaged.any { it.left }
            val searching by graph.search.searching.collectAsStateWithLifecycle()
            AppWindow(doers) {
                DeletingDialog(graph.deleting, damagedKept)
                RenamingDialog(graph.renaming)
                AppShell(
                    AppLayout.of(currentWindowAdaptiveInfo()),
                    shown = tab,
                    onGo = ::go,
                    onSearch = ::search,
                    searching = searching,
                    awaiting = awaiting,
                    status = statusLines(settings.deviceSecure, recording, timetable) + listOfNotNull(trashLine(graph.trash), deletingLine(graph.deleting)),
                ) { layout ->
                    // A screen made again under the search leaves no tab: each was left as the search opened.
                    LaunchedEffect(tab, searching) { if (!searching) leaveAllBut(tab) }
                    // Evidence stays open while another tab shows; Back from it returns to the list's place.
                    val inboxList = rememberLazyListState()
                    val cardsList = rememberLazyListState()
                    val lecturesList = rememberLazyListState()
                    val notesList = rememberLazyListState()
                    val lecture by graph.lectures.open.collectAsStateWithLifecycle()
                    val lecturePage = rememberSaveable(lecture?.session, saver = LazyListState.Saver) { LazyListState() }
                    val cardPlace = rememberCardPlace(graph.cards)
                    // The search over "설정" goes back to the page open there; another tab ends it.
                    val settingsPage = rememberSaveable(tab) { mutableStateOf(SettingsPage.SETTINGS) }
                    val alone = Modifier.besideHinge(layout.hinge)
                    CompositionLocalProvider(LocalDeletion provides graph.deleting::ask, LocalRenaming provides graph.renaming) {
                        if (searching) {
                            val cardsOf = remember { CardsOfLecture(::makeCard, { graph.search.open(Hit.keyOf(Hit.What.ITEM, it)) }, graph.cards.writer.waiting) }
                            SearchScreen(layout, graph.search) {
                                SearchDetail(layout, it, graph.search, graph.searchDetails, graph.agenda, graph.notes, graph.binding, cardsOf, graph.trash::throwAway, graph.trash::restore)
                            }
                        } else when (tab) {
                            Destination.HOME -> {
                                val cards by graph.cards.deck.collectAsStateWithLifecycle()
                                HomeScreen(
                                    layout,
                                    graph.home,
                                    graph.record,
                                    graph.quickNote,
                                    awaiting = awaiting,
                                    onPhoto = ::takePhoto,
                                    onImport = {
                                        graph.capture.import(it)
                                        tab = Destination.CAPTURE
                                    },
                                    onOpenItem = ::openItem,
                                    onGo = { tab = it },
                                    cardsDue = cards?.dueInAll ?: 0,
                                    damaged = settings.news,
                                    onDamagedRead = graph.settingsModel::dismissDamaged,
                                    backupLate = copies?.isLate == true,
                                    onBackup = ::showBackup,
                                )
                            }
                            Destination.CAMPUS -> CampusScreen(layout, graph.campus)
                            Destination.RECORD -> RecordScreen(graph.record, onPhoto = ::takePhoto, modifier = alone)
                            Destination.CAPTURE -> CaptureScreen(layout, graph.capture, graph.stock, timetable, binding = graph.binding)
                            Destination.SETTINGS -> SettingsPages(layout, graph.settingsModel, graph.unnamed, graph.backup, settingsPage)
                            Destination.INBOX -> InboxScreen(
                                layout,
                                graph.inbox,
                                sources = EvidenceSources(graph.citations, graph.excerpts, stock = graph.stock.stock),
                                courses = graph.agenda.courses.collectAsStateWithLifecycle().value,
                                list = inboxList,
                            )
                            Destination.AGENDA -> AgendaScreen(layout, graph.agenda, onThrowAway = { graph.trash.throwAway(it.id, it.title) })
                            Destination.LECTURES -> LecturesScreen(
                                layout,
                                graph.lectures,
                                list = lecturesList,
                                page = lecturePage,
                                binding = graph.binding,
                                onThrowAway = { graph.trash.throwAway(it.id, it.title) },
                                cardsOf = CardsOfLecture(::makeCard, ::openItem, graph.cards.writer.waiting),
                            )
                            Destination.NOTES -> NotesScreen(layout, graph.notes, graph.trash::throwAway, graph.trash::restore, list = notesList)
                            Destination.TRASH -> TrashScreen(graph.trash, graph.clock.instant(), damagedKept, alone)
                            Destination.CARDS -> CardsScreen(
                                layout,
                                graph.cards,
                                sources = EvidenceSources(graph.cardCitations, graph.excerpts),
                                courses = graph.agenda.courses.collectAsStateWithLifecycle().value,
                                list = cardsList,
                                place = cardPlace,
                                onOpenItem = ::openItem,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Every key comes here, before Compose and the rest of the window (D59). It is the framework's own public method, which AndroidX
     * marks as its own where it overrides it.
     */
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = doers.hears(event) { super.dispatchKeyEvent(it) }

    /** The system asks each time it shows its list, and has the keys as they are then. */
    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        data += KeyboardShortcutGroup(getString(R.string.app_name), doers.shortcuts.table.value.listed(resources))
    }

    /** To a destination, out of the search when it is over one. */
    private fun go(destination: Destination) {
        (application as CampusLifeApplication).graph.search.leave()
        tab = destination
    }

    /** The search opens over every tab, and so each is left. Its button beside it is there still, and leaves nothing. */
    private fun search() {
        val search = (application as CampusLifeApplication).graph.search
        if (search.searching.value) return
        leaveAllBut(null)
        search.start()
    }

    /** What ends as another tab than [at] is left for it: what plays there, the camera and what could be taken back. */
    private fun leaveAllBut(at: Destination?) {
        val graph = (application as CampusLifeApplication).graph
        if (at != Destination.CAPTURE) {
            graph.capture.closeCamera()
            graph.stock.evidence.hush()
        }
        // Another tab ends "되돌리기" (#117 decision 4); a screen made again on this one keeps it.
        if (at != Destination.AGENDA) graph.agenda.leave()
        if (at != Destination.NOTES) graph.notes.leave()
        if (at != Destination.SETTINGS) graph.unnamed.evidence.hush()
        if (at != Destination.INBOX) graph.citations.hush()
        if (at != Destination.CARDS) graph.cardCitations.hush()
        if (at != Destination.LECTURES) {
            graph.lectures.hush()
            graph.lectures.making.forgetUndo()
        }
        if (at != Destination.CAPTURE && at != Destination.LECTURES) graph.binding.forgetUndo()
    }

    /** A screen lock the user set meanwhile shows as the app comes back. */
    override fun onResume() {
        super.onResume()
        (application as CampusLifeApplication).graph.settingsModel.load()
    }

    /** The app may be gone after this with nothing more said, and so what is typed on a note is written now. */
    override fun onPause() {
        super.onPause()
        (application as CampusLifeApplication).graph.notes.keep()
    }

    /** Nothing plays behind another app or a dark screen (#179 decision 4); an activity made again, as by a fold, is not left. What is typed on a note is stored. */
    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        val graph = (application as CampusLifeApplication).graph
        graph.notes.leave()
        graph.player.hush()
        // What is still looked up has no part in the player yet.
        graph.citations.hush()
        graph.cardCitations.hush()
        graph.search.hush()
    }

    /**
     * A notification's intent while there is an activity, which every one comes to (launchMode); after the process is gone,
     * once [onCreate] has taken what was saved. The launcher's changes nothing shown. Public so a test hands it an intent
     * as the system does.
     */
    public override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        follow(intent)
    }

    /**
     * What a notification, or coming back from GitHub, opens, in the place of whatever shows; the search may be there with no
     * activity before this one. Any other intent opens nothing.
     */
    private fun follow(intent: Intent?) {
        if (intent?.action !in RECORDING && intent?.action !in listOf(AlarmScheduler.ACTION_SHOW_ITEM, ACTION_SHOW_SETTINGS, ACTION_SHOW_BACKUP)) return
        go(tabFor(intent))
        chooseCourse(intent)
        showItem(intent)
    }

    /** "데이터 백업" over the settings. */
    private fun showBackup() {
        (application as CampusLifeApplication).graph.backup?.open()
        go(Destination.SETTINGS)
    }

    /** A reminder's notification names its Item: the "할 일" tab shows it, or that this device does not have it (#117 decision 8). */
    private fun showItem(intent: Intent?) {
        if (intent?.action == ACTION_SHOW_BACKUP) showBackup()
        itemFor(intent)?.let { (application as CampusLifeApplication).graph.agenda.open(it) }
    }

    /** An Item pressed on home or on "카드 복습", on the "할 일" tab (#117, #15 decision 17). */
    internal fun openItem(itemId: String) {
        go(Destination.AGENDA)
        (application as CampusLifeApplication).graph.agenda.open(itemId)
    }

    /** A card for [lecture], of its course, on "카드 복습". */
    private fun makeCard(lecture: Lecture) {
        go(Destination.CARDS)
        (application as CampusLifeApplication).graph.cards.writer.start(ItemCreate.CARD.copy(courseId = lecture.courseId, lecture = ItemCreate.OfLecture(lecture.id, lecture.title)))
    }

    /** A pre-class notification names its course: the recording screen has it chosen, and the user taps start (D19). */
    private fun chooseCourse(intent: Intent?) {
        intent?.takeIf { it.action == AlarmScheduler.ACTION_RECORD }?.getStringExtra(AlarmScheduler.EXTRA_COURSE_ID)?.let {
            (application as CampusLifeApplication).graph.record.choose(it)
        }
    }

    /**
     * "사진 찍기" of home and the recording tab: the camera, on the capture tab, over whatever that tab shows. Leaving the
     * tab closes it, so coming back never turns it on unasked.
     */
    internal fun takePhoto() {
        (application as CampusLifeApplication).graph.capture.openCamera()
        tab = Destination.CAPTURE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DESTINATION, tab.name)
        val graph = (application as CampusLifeApplication).graph
        graph.agenda.openItem.value?.let { outState.putString(OPEN_ITEM, it) }
        graph.agenda.creator.saved()?.let { outState.putBundle(AGENDA, it) }
        graph.agenda.editor.saved()?.let { outState.putBundle(ITEM_TYPED, it) }
        graph.renaming.saved()?.let { outState.putBundle(RENAMING, it) }
        outState.putBundle(INBOX, graph.inbox.begun.value.toBundle())
        outState.putBundle(CARDS, graph.cards.state.value.toBundle())
        graph.cards.writer.saved()?.let { outState.putBundle(CARD_FORMS, it) }
        graph.lectures.saved()?.let { outState.putBundle(LECTURES, it) }
        graph.stock.saved()?.let { outState.putBundle(STOCK, it) }
        graph.unnamed.saved()?.let { outState.putBundle(UNNAMED, it) }
        graph.notes.saved()?.let { outState.putBundle(NOTES, it) }
        graph.search.saved()?.let { outState.putBundle(SEARCH, it) }
    }

    /**
     * The destinations, in the order they show; those [inBar] have a place in the bar (#15 decision 3). The one shown is
     * kept by name, not by place, so one added between two releases does not move what a restored screen shows (#117).
     */
    enum class Destination(@param:StringRes val label: Int, @param:DrawableRes val icon: Int, val inBar: Boolean) {
        HOME(R.string.tab_home, R.drawable.ic_home, inBar = true),
        RECORD(R.string.tab_record, R.drawable.ic_record, inBar = true),
        CAPTURE(R.string.tab_capture, R.drawable.ic_capture, inBar = true),
        AGENDA(R.string.tab_agenda, R.drawable.ic_agenda, inBar = true),
        INBOX(R.string.tab_inbox, R.drawable.ic_inbox, inBar = true),
        LECTURES(R.string.tab_lectures, R.drawable.ic_lectures, inBar = false),
        NOTES(R.string.tab_notes, R.drawable.ic_notes, inBar = false),
        CARDS(R.string.tab_cards, R.drawable.ic_cards, inBar = false),
        CAMPUS(R.string.tab_campus, R.drawable.ic_campus, inBar = false),
        TRASH(R.string.tab_trash, R.drawable.ic_trash, inBar = false),
        SETTINGS(R.string.tab_settings, R.drawable.ic_settings, inBar = false),
    }

    companion object {
        /** What the recording's own notification opens: the recording going on. */
        const val ACTION_SHOW_RECORDING = "campuslife.android.action.SHOW_RECORDING"

        /** What coming back from GitHub opens: the settings, with "데이터 백업" over them (#312). */
        const val ACTION_SHOW_SETTINGS = "campuslife.android.action.SHOW_SETTINGS"

        /** What the notification that there was no backup for long opens. */
        const val ACTION_SHOW_BACKUP = "campuslife.android.action.SHOW_BACKUP"
        private const val DESTINATION = "destination"
        private const val OPEN_ITEM = "open_item"
        private const val INBOX = "inbox"
        private const val AGENDA = "agenda"
        private const val ITEM_TYPED = "item_typed"
        private const val RENAMING = "renaming"
        private const val CARDS = "cards"
        private const val CARD_FORMS = "card_forms"
        private const val LECTURES = "lectures"
        private const val STOCK = "stock"
        private const val UNNAMED = "unnamed"
        private const val NOTES = "notes"
        private const val SEARCH = "search"
        private val RECORDING = setOf(AlarmScheduler.ACTION_RECORD, ACTION_SHOW_RECORDING)
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /**
         * The tab an intent opens: a pre-class notification and a recording's notification open recording, a reminder's
         * the "할 일" tab, coming back from GitHub the settings, anything else home (#15 decision 4).
         */
        fun tabFor(intent: Intent?): Destination = when (intent?.action) {
            in RECORDING -> Destination.RECORD
            AlarmScheduler.ACTION_SHOW_ITEM -> Destination.AGENDA
            ACTION_SHOW_SETTINGS, ACTION_SHOW_BACKUP -> Destination.SETTINGS
            else -> Destination.HOME
        }

        /** The Item a reminder's notification names, read once here; null for another intent or an id that is no UUID. */
        fun itemFor(intent: Intent?): String? =
            intent?.takeIf { it.action == AlarmScheduler.ACTION_SHOW_ITEM }?.getStringExtra(AlarmScheduler.EXTRA_ITEM_ID)?.takeIf(UUID::matches)

        /** The tab saved under [name]; null for a name this build does not have. */
        fun destinationNamed(name: String): Destination? = Destination.entries.firstOrNull { it.name == name }
    }
}
