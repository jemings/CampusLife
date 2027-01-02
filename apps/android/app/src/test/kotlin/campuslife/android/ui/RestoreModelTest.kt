package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.backup.Busy
import campuslife.android.backup.RestoreRig
import campuslife.android.backup.RestoreRig.Companion.course
import campuslife.android.backup.RestoreRig.Companion.note
import campuslife.android.backup.RestoreRig.Companion.rows
import campuslife.android.backup.Stored
import campuslife.android.github.FakeGitHub
import campuslife.android.github.GitHubTrouble
import campuslife.android.github.Unfit
import campuslife.android.ui.RestoreState.Doing
import campuslife.android.ui.RestoreState.Question
import campuslife.android.ui.RestoreState.Said
import campuslife.android.ui.RestoreState.There
import campuslife.owner.Refusal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What the user is asked and told on the way to other rows (D60). */
@RunWith(AndroidJUnit4::class)
class RestoreModelTest {
    @get:Rule
    val gitHub = FakeGitHub()

    @get:Rule
    val folder = TemporaryFolder()

    private val rig by lazy { RestoreRig(gitHub, folder.root) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val model by lazy { RestoreModel(rig.restores, scope) }

    @After
    fun close() {
        scope.cancel()
        rig.close()
    }

    private fun until(what: String, holds: (RestoreState) -> Boolean): RestoreState = runBlocking {
        checkNotNull(withTimeoutOrNull(30_000) { model.state.first(holds) }) { "never: $what, but ${model.state.value}" }
    }

    /** The screen is in front, and says what there is. */
    private fun look(): Stored {
        model.front(true)
        return (until("the look") { it.there is There.Found }.there as There.Found).look.newest!!
    }

    private fun done() = until("the end") { it.doing == null }

    private fun backedUp() {
        rig.fill()
        rig.backUp()
    }

    @Test
    fun `an empty phone is restored by one press, without a question`() {
        backedUp()
        val asked = mutableListOf<Question>()

        model.restore(look())
        until("the end") { state -> state.question?.let { asked += it }; rig.begunAnew == 1 && state.doing == null }

        assertEquals(emptyList<Question>(), asked)
        rig.start()
        assertEquals(rig.old.phone.rows(), rig.phone.rows())
    }

    @Test
    fun `a phone with records is asked once, with the numbers of both, and no is no`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        val before = rig.phone.rows()
        val newest = look()

        model.restore(newest)
        val question = until("the question") { it.question != null }.question as Question.Replace
        assertEquals(Triple(1, newest.said, false), Triple(question.records, question.backup, question.isLarge))
        assertEquals("시험용 휴대폰", question.backup.phone)
        assertEquals(rig.old.phone.owner.records().toLong(), question.backup.rows)
        model.refuse()
        assertEquals(null, done().said)
        assertEquals(0, rig.begunAnew)
        assertEquals(before, rig.phone.rows())

        model.restore(newest)
        until("the question again") { it.question != null }
        model.confirm()
        done()
        assertEquals(1, rig.begunAnew)
    }

    /** As soon as the screen says that it ended, its button works again. */
    @Test
    fun `a press in the moment of the end before it counts`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        val newest = look()
        var pressed = 0
        model.restore(newest)
        until("the question") { it.question != null }
        scope.launch(Dispatchers.Unconfined) { model.state.first { it.doing == null }.also { pressed++; model.restore(newest) } }

        model.refuse()

        until("the question again") { pressed == 1 && it.question != null }
    }

    @Test
    fun `giving up before it began, or as it ended, leaves nothing under way`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        val newest = look()
        val held = ArrayDeque<Runnable>()
        val slow = RestoreModel(rig.restores, CoroutineScope(scope.coroutineContext + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = synchronized(held) { held.addLast(block) }
        }))
        slow.restore(newest)
        slow.giveUp()
        while (true) (synchronized(held) { held.removeFirstOrNull() } ?: break).run()
        assertEquals(null to Said.GivenUp, slow.state.value.let { it.doing to it.said })

        model.restore(newest)
        until("the question") { it.question != null }
        scope.launch(Dispatchers.Unconfined) { model.state.first { it.doing == null }; model.giveUp() }
        model.refuse()
        assertEquals(null, done().said)
        assertEquals(null, runBlocking { withTimeoutOrNull(500) { model.state.first { it.doing != null } } })
    }

    @Test
    fun `what else a large repository holds is said before it comes along, on an empty phone too`() {
        backedUp()
        rig.repo.git.truncatesAll = true
        model.restore(look())
        val question = until("the question") { it.question != null }.question as Question.Replace
        assertEquals(Triple(0, null, true), Triple(question.records, question.others, question.isLarge))
        model.refuse()
        done()
        assertEquals(0, rig.begunAnew)
    }

    @Test
    fun `where a newer backup came since, it is shown and nothing is restored`() {
        backedUp()
        val seen = look()
        rig.old.phone.note("그사이의 메모")
        val newer = rig.backUp()

        model.restore(seen)

        val state = done()
        assertEquals(Said.NewerThere, state.said)
        assertEquals(newer, (state.there as There.Found).look.newest!!.commit)
        assertEquals(0, rig.begunAnew)
    }

    @Test
    fun `while a recording runs nothing begins`() {
        backedUp()
        val newest = look()
        gitHub.asked.clear()
        rig.busy = Busy.RECORDING

        model.restore(newest)

        assertEquals(Said.Recording, done().said)
        assertEquals(emptyList<String>(), gitHub.asked.toList())
    }

    @Test
    fun `items this app cannot change are asked about before the rows change`() {
        rig.old.phone.note("메모")
        rig.backUp()
        val row = rig.repo.files.keys.single { it.startsWith("campuslife/rows/item/") }
        rig.repo.files[row] = rig.repo.files.getValue(row).replace("\"fields\":{}", "\"fields\":{\"mood\":\"좋음\"}")
        val newest = look()

        model.restore(newest)
        assertEquals(Question.Newer(1), until("the question") { it.question != null }.question)
        model.refuse()
        assertEquals(Said.GivenUp, done().said)
        assertEquals(0, rig.begunAnew)

        model.restore(newest)
        until("the question again") { it.question != null }
        model.confirm()
        done()
        assertEquals(1, rig.begunAnew)
    }

    /** An app that opens by itself over another one would be a surprise, and Android does not let it. */
    @Test
    fun `the app begins anew only under the eyes of its user`() {
        backedUp()
        val newest = look()
        model.front(false)

        model.restore(newest)
        until("it is ready") { it.doing == Doing.Ready }
        runBlocking { delay(300) }
        assertEquals(0, rig.begunAnew)

        model.front(true)
        done()
        assertEquals(1, rig.begunAnew)
    }

    @Test
    fun `it can be given up while files are on their way`() {
        backedUp()
        rig.repo.git.zips = { _, _ -> null }
        val newest = look()
        val isAsked = CountDownLatch(1)
        val goesOn = CountDownLatch(1)
        gitHub.instead = { if ("/git/blobs/" in it.url.text) { isAsked.countDown(); goesOn.await(30, TimeUnit.SECONDS) }; null }

        model.restore(newest)
        assertTrue(isAsked.await(30, TimeUnit.SECONDS))
        model.giveUp()
        assertEquals(Doing.Ending, model.state.value.doing)
        goesOn.countDown()

        assertEquals(Said.GivenUp, done().said)
        assertEquals(0, rig.begunAnew)
        assertEquals(emptyList<String>(), rig.phone.store.staging.list().orEmpty().toList())
    }

    @Test
    fun `what went wrong is said`() {
        backedUp()
        val newest = look()
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.restore(newest)
        assertTrue(done().said is Said.Trouble)
        gitHub.instead = { null }

        rig.repo.files.keys.first { it.startsWith("campuslife/rows/") }.let { rig.repo.files[it] = "{}" }
        model.look()
        val broken = until("the other commit") { (it.there as? There.Found)?.look?.newest?.commit != newest.commit }
        model.restore((broken.there as There.Found).look.newest!!)
        assertEquals(Said.NotRestored(Refusal.BROKEN_ROW), done().said)

        rig.repo.disabled = true
        model.look()
        assertEquals(There.Failed(Said.Closed(Unfit.DISABLED)), until("it is closed") { it.there is There.Failed }.there)
    }

    @Test
    fun `the earlier ones come page by page, and go as another backup is the newest`() {
        backedUp()
        repeat(21) { rig.old.phone.note("메모 $it"); rig.backUp() }
        look()

        model.earlier()
        assertEquals(19 to true, until("the first page") { it.earlier?.asks == false }.earlier!!.run { backups.size to more })
        gitHub.instead = { throw GitHubTrouble.Offline() }
        model.earlier()
        until("it is asked") { it.earlier!!.why != null }.earlier!!.run { assertEquals(Triple(19, true, 1), Triple(backups.size, more, pages)) }
        gitHub.instead = { null }
        model.earlier()
        assertEquals(21 to false, until("the second page") { it.earlier!!.pages == 2 }.earlier!!.run { backups.size to more })

        rig.old.phone.note("그사이의 메모")
        rig.backUp()
        model.look()
        until("they are of another newest") { it.earlier == null }
    }

    @Test
    fun `what was there before comes back after a question`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        val before = rig.phone.rows()
        rig.restore()
        rig.start()
        model.front(true)
        val kept = until("what is kept") { it.replaced.isNotEmpty() }.replaced.single()
        assertEquals(1, kept.records)

        model.bringBack(kept)
        assertEquals(Question.BringBack(kept, rig.old.phone.owner.records()), until("the question") { it.question != null }.question)
        model.refuse()
        done()
        assertEquals(1, rig.begunAnew)

        model.bringBack(kept)
        until("the question again") { it.question != null }
        model.confirm()
        done()
        rig.start()
        assertEquals(before, rig.phone.rows())
    }

    @Test
    fun `without a repository there is nothing to read, and what is kept shows all the same`() {
        backedUp()
        rig.phone.course("새 휴대폰의 과목")
        rig.restore()
        rig.start()
        runBlocking { rig.old.connection.disconnect() }

        model.front(true)

        assertEquals(1, until("no connection") { it.there == There.Unconnected }.replaced.size)
    }
}
