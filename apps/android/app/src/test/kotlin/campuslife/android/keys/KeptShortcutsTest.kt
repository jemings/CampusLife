package campuslife.android.keys

import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The user's changes of the keys as they are stored, read again, moved and taken back (#310 decision 13). */
@RunWith(AndroidJUnit4::class)
class KeptShortcutsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("shortcuts-test", Context.MODE_PRIVATE)
    private val shortcuts = keptShortcuts(prefs)

    private fun ctrl(code: Int, shift: Boolean = false) = KeyChord(code, ctrl = true, shift = shift)

    private val s = ctrl(KeyEvent.KEYCODE_S)
    private val f = ctrl(KeyEvent.KEYCODE_F)
    private val j = ctrl(KeyEvent.KEYCODE_J)
    private val k = ctrl(KeyEvent.KEYCODE_K, shift = true)

    private fun Shortcuts.keys(act: Act) = table.value.keysOf(act)

    /** What the next start of the app reads: the file, and not what this process holds of it. */
    private fun file(): String = File(context.dataDir, "shared_prefs/shortcuts-test.xml").readText()

    private fun nextStart() = keptShortcuts(prefs)

    @Test
    fun `what the user changed is there at the next start, and the rest is not stored`() {
        assertTrue(shortcuts.change(Act.SAVE, listOf(j, k)))
        assertTrue(shortcuts.change(Act.CARD_REVEAL, emptyList()))

        assertEquals(mapOf("SAVE" to "ctrl+38 ctrl+shift+39", "CARD_REVEAL" to ""), prefs.all)
        assertTrue(file(), "ctrl+38 ctrl+shift+39" in file() && "CARD_REVEAL" in file())
        val next = nextStart()
        assertEquals(listOf(listOf(j, k), emptyList(), listOf(f)), listOf(Act.SAVE, Act.CARD_REVEAL, Act.SEARCH).map { next.keys(it) })
    }

    @Test
    fun `what does not read or may not be is left out, and harms nothing beside it`() {
        prefs.edit()
            .putString("SAVE", "ctrl+38")
            .putString("NOTE_OPEN", "ctrl+42")
            .putString("SEARCH", "ctrl+nonsense")
            .putString("GO_HOME", "ctrl+31 ctrl+39")
            .putString("GO_RECORD", "99999999999")
            .putInt("GO_AGENDA", 7)
            .putString("GO_INBOX", "alt+38 62 ctrl+62 111")
            .putString("BACK", "ctrl+40")
            .putString("PAGE_NEXT", "ctrl+43 93 ctrl+44 ctrl+45")
            .putString("ZOOM_IN", "ctrl+38 ctrl+46 ctrl+46 ctrl+47 ctrl+48")
            .commit()

        val next = nextStart()

        assertEquals(listOf(j), next.keys(Act.SAVE))
        for (act in listOf(Act.SEARCH, Act.GO_RECORD, Act.GO_AGENDA, Act.GO_INBOX, Act.BACK)) assertEquals("$act", act.defaults, next.keys(act))
        assertEquals("the one that may be", listOf(ctrl(KeyEvent.KEYCODE_K)), next.keys(Act.GO_HOME))
        assertEquals("as many as at first", listOf(ctrl(KeyEvent.KEYCODE_O), KeyChord(KeyEvent.KEYCODE_PAGE_DOWN), ctrl(KeyEvent.KEYCODE_P)), next.keys(Act.PAGE_NEXT))
        assertEquals("two, each once, none of them another act's", listOf(ctrl(KeyEvent.KEYCODE_R), s), next.keys(Act.ZOOM_IN))
        assertEquals("its default gives way", emptyList<KeyChord>(), next.keys(Act.SAVE) - j)
        // Another version's is still there for it.
        assertTrue(next.changeBack())
        assertEquals(mapOf("NOTE_OPEN" to "ctrl+42"), prefs.all)
    }

    /** As of a version of the app that gives an act the key the user gave another before. */
    @Test
    fun `a default that is the user's key already gives way, and is back as the user gives it up`() {
        prefs.edit().putString("GO_HOME", "ctrl+${KeyEvent.KEYCODE_F}").commit()

        val next = nextStart()

        assertEquals(listOf(listOf(f), emptyList()), listOf(Act.GO_HOME, Act.SEARCH).map { next.keys(it) })
        assertEquals(Act.GO_HOME, next.table.value.actOf(f, typing = false))
        next.change(Act.GO_HOME, Act.GO_HOME.defaults)
        assertEquals(Act.SEARCH, next.table.value.actOf(f, typing = false))
    }

    @Test
    fun `a key moved is one act's alone, and the other keeps what it has left`() {
        shortcuts.change(Act.SAVE, listOf(j, s))
        assertEquals(mapOf(Act.SAVE to listOf(j)), shortcuts.table.value.leftBy(Act.SEARCH, listOf(f, s)))

        shortcuts.change(Act.SEARCH, listOf(f, s))

        for (now in listOf(shortcuts, nextStart())) {
            assertEquals(listOf(listOf(j), listOf(f, s)), listOf(Act.SAVE, Act.SEARCH).map { now.keys(it) })
            assertEquals(Act.SEARCH, now.table.value.actOf(s, typing = false))
        }
        assertEquals(mapOf(Act.SEARCH to listOf(f)), shortcuts.table.value.leftBy(Act.SAVE, listOf(s)))
    }

    @Test
    fun `the first values of one act are its own again, and only the changes are stored`() {
        shortcuts.change(Act.SEARCH, listOf(f, s))
        shortcuts.change(Act.GO_HOME, listOf(j))

        shortcuts.change(Act.SAVE, Act.SAVE.defaults)

        assertEquals(listOf(listOf(s), listOf(f), listOf(j)), listOf(Act.SAVE, Act.SEARCH, Act.GO_HOME).map { shortcuts.keys(it) })
        // What the user gave the search is its own still, with what is left of it.
        assertEquals(mapOf("GO_HOME" to "ctrl+38", "SEARCH" to "ctrl+34"), prefs.all)
    }

    @Test
    fun `all go back at once, and nothing is stored of any`() {
        for ((at, act) in Act.entries.withIndex()) if (at % 2 == 0) shortcuts.change(act, emptyList())
        shortcuts.change(Act.SEARCH, listOf(s, j))

        assertTrue(shortcuts.changeBack())

        for (now in listOf(shortcuts, nextStart())) for (act in Act.entries) assertEquals("$act", act.defaults, now.keys(act))
        assertEquals(emptyMap<String, Any>(), prefs.all)
    }

    @Test
    fun `a key taken away stays away after another act had it for a while, at the next start too`() {
        shortcuts.change(Act.SAVE, emptyList())
        shortcuts.change(Act.PAGE_NEXT, Act.PAGE_NEXT.defaults.drop(1))
        shortcuts.change(Act.SEARCH, listOf(f, s))
        shortcuts.change(Act.SEARCH, listOf(f, Act.PAGE_NEXT.defaults.first()))
        shortcuts.change(Act.SEARCH, listOf(f))

        for (now in listOf(shortcuts, nextStart())) assertEquals(listOf(emptyList(), Act.PAGE_NEXT.defaults.drop(1)), listOf(Act.SAVE, Act.PAGE_NEXT).map { now.keys(it) })

        shortcuts.change(Act.SAVE, Act.SAVE.defaults)
        assertEquals(listOf(s), shortcuts.keys(Act.SAVE))
    }

    /** What the user gave an act stays all it has, though what is left of it is what the act had at first. */
    @Test
    fun `after any row of changes each act has what the user last gave it, less what others were given since`() {
        val free = Act.entries.filter { !it.isFixed }
        val some = (free.flatMap { it.defaults } + listOf(j, ctrl(KeyEvent.KEYCODE_K), ctrl(KeyEvent.KEYCODE_L))).distinct()
        for (seed in 0 until 2_000) {
            val at = Random(seed)
            var disk = emptyMap<String, String>()
            val own = Shortcuts { to -> true.also { disk = to.entries.mapNotNull { (act, its) -> its?.let { act to it } }.toMap() } }
            val given = mutableMapOf<Act, List<KeyChord>>()
            val row = mutableListOf<String>()
            // Few acts, so that one key goes round them.
            val these = free.shuffled(at).take(3)
            repeat(12) {
                val act = these.random(at)
                val to = if (at.nextInt(5) == 0) act.defaults else (some.filter { refusalOf(it, act) == null && (it in these.flatMap { each -> each.defaults } || at.nextInt(8) == 0) }).shuffled(at).take(at.nextInt(act.most + 1))
                own.change(act, to)
                row += "$act: ${to.map { it.name }}"
                for ((other, its) in given.toMap()) given[other] = its - to.toSet()
                // "처음 값으로" is what gives it up.
                if (to == act.defaults) given -= act else given[act] = to
                val others = given.values.flatten().toSet()
                for (each in free) for (now in listOf(own, Shortcuts(disk))) assertEquals("seed $seed, $row: $each", given[each] ?: (each.defaults - others), now.keys(each))
            }
        }
    }

    /** A restore puts them back from a thread of its own, while the page is there. */
    @Test
    fun `two changes at once leave on the disk what is in memory, and both of them`() {
        val isIn = CountDownLatch(1)
        val isOver = CountDownLatch(1)
        var disk = emptyMap<String, String?>()
        val own = Shortcuts { to ->
            disk = to
            if (isIn.count > 0) {
                isIn.countDown()
                // The other may come in between what is on the disk and what is in memory, if anything lets it.
                isOver.await(500, TimeUnit.MILLISECONDS)
            }
            true
        }
        val first = thread { own.putBack(mapOf("SAVE" to "ctrl+38")) }
        isIn.await()
        val second = thread { own.change(Act.SEARCH, listOf(k)).also { isOver.countDown() } }
        first.join()
        second.join()

        assertEquals(mapOf("SAVE" to "ctrl+38", "SEARCH" to "ctrl+shift+39"), own.kept())
        assertEquals(own.kept(), disk.filterValues { it != null })
    }

    @Test
    fun `where it cannot be stored nothing changes`() {
        var isFull = false
        val stored = mutableListOf<Map<String, String?>>()
        val full = Shortcuts { to -> !isFull.also { stored += to } }
        full.change(Act.SAVE, listOf(j))
        isFull = true

        assertFalse(full.change(Act.SAVE, listOf(k)))
        assertFalse(full.changeBack())

        assertEquals(listOf(j), full.keys(Act.SAVE))
        // All of it each time: what a store that failed once holds of it is put right by the next.
        assertEquals(List(3) { Act.entries.map { it.name }.toSet() }, stored.map { it.keys })
    }

    @Test
    fun `a backup takes the changes and puts them back in place of those there are, through the same rule`() {
        shortcuts.change(Act.SAVE, listOf(j, k))
        val kept = shortcuts.kept()
        assertEquals(mapOf("SAVE" to "ctrl+38 ctrl+shift+39"), kept)
        shortcuts.changeBack()
        shortcuts.change(Act.SEARCH, listOf(j))

        assertTrue(shortcuts.putBack(kept + mapOf("GO_HOME" to "ctrl+111", "NO_ACT" to "ctrl+40")))

        for (now in listOf(shortcuts, nextStart())) {
            assertEquals(listOf(listOf(j, k), listOf(f), Act.GO_HOME.defaults), listOf(Act.SAVE, Act.SEARCH, Act.GO_HOME).map { now.keys(it) })
        }
        assertEquals(kept, prefs.all)
    }
}
