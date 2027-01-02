package campuslife.android.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.EntityRef
import campuslife.android.data.NoteDraft
import campuslife.android.data.NoteText
import campuslife.android.data.Notes
import campuslife.android.data.UserData
import campuslife.android.data.ask
import campuslife.android.data.emptyFolder
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.android.ui.OpenNote.Told
import campuslife.wire.MutableEntity
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Words typed and words from elsewhere, through whatever may happen to a note in whatever order, and each word has to be somewhere after each:
 * in a row, in a draft or on the screen. Time and the turns of the model's worker are the walk's own, so what is asked for waits for what comes
 * after it as often as not, and a seed gives the same walk again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class NotesWalkTest {
    @Test
    fun `no word is lost and no note is made twice, whatever comes after what`() {
        val wrong = (1..(System.getProperty("walk.seeds")?.toInt() ?: 120)).mapNotNull { seed -> ModelStore(memoryDatabase()).use { Walk(seed, it).wrong() } }

        assertEquals(wrong.take(3).joinToString("\n"), 0, wrong.size)
    }

    private class Walk(private val seed: Int, private val store: ModelStore) {
        private val random = Random(seed)
        private val time = TestCoroutineScheduler()
        private val owner = ownerOf(store.db)
        private val items = UserData(owner)
        private val folder = emptyFolder()
        private val notes = Notes(owner, folder)
        private val others = Notes(owner, emptyFolder())

        /** What was not caught; a list asked for while the store answers nothing is the walk's own doing. */
        private val uncaught = mutableListOf<Throwable>()
        private val handler = CoroutineExceptionHandler { _, failure -> if ("no such table: tombstone" !in failure.message.orEmpty()) uncaught += failure }
        private var scope = newScope()
        private var model = NotesModel(notes, scope)

        private val done = mutableListOf<String>()
        private var words = 0

        /** The words that have to be somewhere, and those of notes deleted for good, which may be nowhere. */
        private val alive = linkedSetOf<String>()
        private val gone = mutableSetOf<String>()

        /** The notes the user made, and those of them deleted for good. */
        private val ids = mutableListOf<String>()
        private val purged = mutableSetOf<String>()

        private var isFull = false
        private var isBlocked = false

        private fun wordsIn(text: String) = WORD.findAll(text).map { it.value }.toSet()

        private fun newScope() = store.scope(StandardTestDispatcher(time), handler)

        private fun word(from: String) = "$from${words++};"

        private fun standing(id: String) = notes.standing(id)

        private fun here() = ids.filter { standing(it) is Notes.Standing.Here }

        private fun TextFieldState.put(text: String) {
            edit { replace(0, length, text) }
            Snapshot.sendApplyNotifications()
        }

        /** Every note there is of the app's, open or waiting. */
        private fun shown() = model.waiting.value.values + listOfNotNull(model.open.value)

        private fun files() = folder.listFiles().orEmpty().filter { it.isFile }

        private fun everywhere() = (store.db.ask("SELECT data FROM entity_cache").map { it[0]!! } + shown().map { "${it.typed}" } + files().map { it.readText() }).joinToString()

        fun wrong(): String? = try {
            walk()
        } finally {
            stop()
        }

        /** Ends the model, whose work ends only as its time goes on. */
        private fun stop() {
            val job = scope.coroutineContext.job
            job.cancel()
            while (!job.isCompleted) time.runCurrent()
        }

        private fun walk(): String? {
            repeat(STEPS) {
                step()
                if (random.nextInt(3) > 0) {
                    time.runCurrent()
                    if (random.nextInt(3) == 0) time.advanceTimeBy(random.nextLong(700))
                    time.runCurrent()
                    told()?.let { return it }
                }
            }
            return end()
        }

        private fun told(): String? {
            val text = everywhere()
            val lost = alive.filter { it !in text }
            val back = gone.filter { it in text }
            val twice = store.db.ask("SELECT id FROM entity_cache WHERE entity = 'item'").map { it[0]!! } - ids.toSet()
            return "seed $seed: lost $lost, back $back, made besides ${twice.size}, uncaught $uncaught, after ${done.takeLast(12)}".takeIf { lost.isNotEmpty() || back.isNotEmpty() || twice.isNotEmpty() || uncaught.isNotEmpty() }
        }

        private fun step() {
            val open = model.open.value
            when (random.nextInt(19)) {
                0, 1, 2, 3 -> if (open != null) type(open)
                4 -> does("start") {
                    model.start()
                    ids += setOf(model.open.value!!.id) - ids.toSet()
                }
                5 -> does("store", model::store)
                6 -> does("close", model::close)
                7 -> (ids - purged).randomOrNull(random)?.let { does("open ${ids.indexOf(it)}") { model.open(it) } }
                8 -> does("leave", model::leave)
                9, 10 -> if (!isFull) here().randomOrNull(random)?.let(::elsewhere)
                11 -> if (!isFull) (ids - purged).filter { standing(it) != Notes.Standing.Absent }.randomOrNull(random)?.let(::throwOrRestore)
                12 -> does("disk") {
                    if (isFull) store.freeDisk() else store.fillDisk()
                    isFull = !isFull
                }
                13 -> does("drafts") { block(!isBlocked) }
                14 -> if (!isFull) away()
                15 -> if (!isBlocked) die()
                16 -> if (open != null) wordsIn(open.typed.body).filter { it.startsWith("t") }.lastOrNull()?.let { word ->
                    does("take back $word") {
                        open.body.put(open.typed.body.replace(word, ""))
                        alive -= word
                    }
                }
                17 -> if (open?.asked?.value == Told.CHANGED) decide(open)
                18 -> if (!isFull && random.nextInt(3) == 0) (ids - purged).filter { standing(it) != Notes.Standing.Absent }.randomOrNull(random)?.let(::purge)
            }
        }

        private fun does(what: String, act: () -> Unit) {
            done += what
            act()
        }

        private fun type(open: OpenNote) = word("t").let { word ->
            does("type $word") {
                open.body.put(open.typed.body + word)
                alive += word
                if (random.nextBoolean()) model.keep()
            }
        }

        private fun elsewhere(id: String) = word("e").let { word ->
            does("elsewhere ${ids.indexOf(id)} $word") {
                val now = (standing(id) as Notes.Standing.Here).text
                others.store(NoteDraft(id, NoteText(now.shown().title, now.body + word), now))
                alive += word
            }
        }

        private fun throwOrRestore(id: String) = EntityRef(MutableEntity.ITEM, id).let { note ->
            if (standing(id) is Notes.Standing.Here) does("trash ${ids.indexOf(id)}") { items.delete(note) } else does("restore ${ids.indexOf(id)}") { items.restore(note) }
        }

        private fun purge(id: String) = does("purge ${ids.indexOf(id)}") {
            time.runCurrent()
            val its = wordsIn(store.db.cache().get("item", id)?.data.orEmpty() + shown().filter { it.id == id }.map { it.typed } + files().filter { id in it.name }.map { it.readText() })
            if (standing(id) is Notes.Standing.Here) items.delete(EntityRef(MutableEntity.ITEM, id))
            owner.letGo(setOf(id))
            model.forgetGone()
            purged += id
            alive -= its
            // A note made of what was typed on this one has the words too.
            gone += its - wordsIn(everywhere())
        }

        private fun decide(open: OpenNote) {
            time.runCurrent()
            val about = open.askedAbout
            if (about == null || model.open.value !== open) return
            if (random.nextBoolean()) {
                does("overwrite") {
                    alive -= wordsIn(about.body) - wordsIn(open.typed.body)
                    model.overwrite()
                }
            } else {
                does("as new") { repeat(1 + random.nextInt(2)) { model.storeAsNew() } }
                time.runCurrent()
                ids += setOfNotNull(model.open.value?.id) - ids.toSet()
            }
        }

        /** The process is killed with its drafts written, and the next one starts. */
        private fun die() {
            model.keep()
            time.runCurrent()
            if (shown().any { it.told.value == Told.NOT_KEPT }) return
            does("die") {
                stop()
                scope = newScope()
                model = NotesModel(Notes(owner, folder), scope)
                model.recover()
            }
        }

        /** Has no draft of the notes there are be written. */
        private fun block(on: Boolean) {
            for (id in ids) File(folder, "$id.json.partial").let { if (on) File(it, "가득").mkdirs() else it.deleteRecursively() }
            isBlocked = on
        }

        /** The store answers no question as the note is left. Nothing else is asked of it then: a list that cannot be read ends the app. */
        private fun away() {
            time.runCurrent()
            val ways = listOf("store" to model::store, "close" to model::close, "leave" to model::leave)
            val (name, way) = ways.random(random)
            does("$name unanswered") {
                store.db.openHelper.writableDatabase.execSQL("ALTER TABLE tombstone RENAME TO lost")
                way()
                time.runCurrent()
                store.db.openHelper.writableDatabase.execSQL("ALTER TABLE lost RENAME TO tombstone")
            }
        }

        private fun end(): String? {
            if (isFull) store.freeDisk()
            if (isBlocked) block(false)
            if (random.nextBoolean()) model.close()
            time.runCurrent()
            time.advanceTimeBy(600)
            model.recover()
            time.runCurrent()
            told()?.let { return it }
            val unasked = model.waiting.value.values.filter { it.asked.value == null }.map { it.typed }
            if (unasked.isNotEmpty()) return "seed $seed: $unasked waits for nothing, after ${done.takeLast(12)}"
            val open = model.open.value ?: return null
            model.store()
            time.runCurrent()
            val note = model.open.value
            val says = (standing(open.id) as? Notes.Standing.Here)?.text?.body ?: return null
            return "seed $seed: the screen shows ${note?.typed?.body} and the note says $says, after ${done.takeLast(12)}".takeIf { note != null && note.asked.value == null && note.typed.body != says }
        }
    }

    private companion object {
        const val STEPS = 40
        val WORD = Regex("[te]\\d+;")
    }
}
