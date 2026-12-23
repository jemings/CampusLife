package campuslife.android.e2e

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.BlobFiles
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.CaptureOutbox.NewFile
import campuslife.android.data.HubCopies
import campuslife.android.data.Recalls
import campuslife.android.data.Review
import campuslife.android.data.SyncStore
import campuslife.android.data.TransferState
import campuslife.android.data.UserData
import campuslife.android.data.enqueue
import campuslife.android.sync.Answer
import campuslife.android.sync.HubClient
import campuslife.android.sync.HubClock
import campuslife.android.sync.HubHttp
import campuslife.android.sync.Pairing
import campuslife.android.sync.SyncEngine
import campuslife.android.sync.SyncOutcome
import campuslife.wire.AttachmentRole
import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.CloudPolicy
import campuslife.wire.CreateRelation
import campuslife.wire.ErrorCode
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.PairRequest
import campuslife.wire.PairingOffer
import campuslife.wire.Platform
import campuslife.wire.Proposal
import campuslife.wire.Rating
import campuslife.wire.RejectReason
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.Suggestion
import campuslife.wire.wireJson
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * Decision 4: the Kotlin sync engine against a Hub that services/agent/e2e/hub_session.py serves on 127.0.0.1, so the
 * Hub judges every request this client makes. Runs only under that script (app/build.gradle.kts).
 */
@RunWith(AndroidJUnit4::class)
class HubE2eTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.systemUTC()
    private val url = System.getProperty("campuslife.e2e.url")!!.toHttpUrl()
    private val offer = wireJson.decodeFromString(PairingOffer.serializer(), File(System.getProperty("campuslife.e2e.offer")!!).readText())
    private val photo = NewFile(role = AttachmentRole.PHOTO, cloudPolicy = CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
    private lateinit var db: CampusLifeDatabase
    private lateinit var captures: CaptureOutbox
    private lateinit var items: UserData
    private lateinit var store: SyncStore

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        val files = BlobFiles(folder.newFolder("blobs"))
        captures = CaptureOutbox(db, files, clock)
        items = UserData(db)
        store = SyncStore(db, files, clock, HubCopies(folder.newFolder(), clock))
    }

    @After
    fun close() = db.close()

    /**
     * One pairing secret pairs once, so this is one walk through the decision 4 steps and then a stale epoch. On the
     * way it accepts, with an edit, the Suggestion hub_session.py seeds (#64 decision 9).
     */
    @Test
    fun `a phone pairs, uploads a capture across a cut mid-chunk, commits it once, reads it back, accepts a suggestion, follows an epoch change and reissues its token`() {
        val paired = Pairing().pair(url, PairRequest(offer.secret, Platform.ANDROID, "e2e phone", APP_VERSION), expectedHubId = offer.hubId)
        val course = items.create(ItemData(kind = ItemKind.COURSE, title = "자료구조", fields = JsonObject(emptyMap())))
        val flashcard = items.create(ItemData(kind = ItemKind.FLASHCARD, title = "스택은?", fields = JsonObject(emptyMap())))
        val recalls = Recalls(db, items)
        val now = clock.instant()
        assertEquals(Recalls.Recorded.STORED, recalls.record(ROUND, flashcard, Rating.GOOD, now))
        // As a phone two days ahead makes one: the Hub refuses it, and what is told of that rests on its reason (D41).
        assertEquals(Recalls.Recorded.STORED, recalls.record(AHEAD_ROUND, flashcard, Rating.AGAIN, now + Duration.ofDays(2)))
        val capture = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(capture, ByteArray(LARGE) { (it % 251).toByte() }.inputStream(), photo)
        captures.addFile(capture, "칠판 사진 한 장".toByteArray().inputStream(), photo)
        captures.seal(capture)
        val (large, small) = store.uploads().map { it.sha256 }
        val puts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var cut = true
        val http = HubHttp.client().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            if (request.method == "PUT") puts += request.url.encodedPath
            if (cut && request.url.encodedPath == chunk(large, 1)) {
                cut = false
                chain.proceed(request.newBuilder().put(HalfThenCut(request.body!!)).build())
            } else {
                chain.proceed(request)
            }
        }.build()
        val hubClock = HubClock(clock) { System.nanoTime() / 1_000_000 }
        val hub = HubClient(url, paired.hubId, paired.token, http, hubClock::hear)
        val engine = SyncEngine(store, hub, clock, APP_VERSION)

        assertEquals(SyncOutcome.HubNotReached, engine.run(false))
        assertEquals(listOf(chunk(large, 0), chunk(large, 1)), puts)
        puts.clear()
        assertEquals(SyncOutcome.Synced(), engine.run(false))
        assertEquals(listOf(chunk(large, 1), chunk(small, 0)), puts)

        val commit = rowOf(capture)
        assertEquals(TransferState.SETTLED.column, commit.state)
        val epoch = store.standing()!!.epoch
        val resent = (hub.mutations(epoch, listOf(commit.body)) as Answer.Ok).value.results.single()
        assertEquals(MutationOutcome.DUPLICATE, resent.result)
        assertEquals(MutationOutcome.APPLIED, resent.original?.result)
        assertFed(course, capture)
        assertRecalled(recalls, flashcard)
        assertNotNull(hubClock.heard.value)
        assertFalse(hubClock.phoneAhead())

        val review = Review(db, ZoneId.of("Asia/Seoul"))
        val before = runBlocking { review.observe().first() }
        val card = before.cards.single { (it.suggestion.proposal() as? Proposal.NewItem)?.item?.title == SEEDED_TITLE }
        val seeded = card.suggestion.id
        assertEquals(listOf(MediaAnchor.Capture(SEEDED_CAPTURE)), card.suggestion.locators().map { (it as Locator.MediaTime).anchor })
        assertTrue(SEEDED_CAPTURE in before.captures.map { it.id })
        assertTrue(review.accept(seeded, mapOf(Cell.TITLE to CellValue.Text(EDITED_TITLE))))
        assertEquals(SyncOutcome.Synced(), engine.run(false))
        val accept = db.outbox().inStates(TransferState.entries.map { it.column }).single { it.entityId == seeded }
        assertEquals(MutationOutcome.APPLIED, wireJson.decodeFromString(MutationResult.serializer(), accept.result!!).result)
        val after = runBlocking { review.observe().first() }
        assertEquals(Review.Decision.Accepted(Review.MadeItem(EDITED_TITLE, ItemKind.NOTE)), after.card(seeded)!!.decision)
        val made = wireJson.decodeFromString(Suggestion.serializer(), db.cache().get("suggestion", seeded)!!.data).createdItemId
        assertNotNull(db.cache().get("relation", "item:$made|evidence|capture:$SEEDED_CAPTURE"))
        assertFalse(SEEDED_CAPTURE in after.captures.map { it.id })

        store.epochChanged(STALE_EPOCH)
        assertEquals(SyncOutcome.Synced(), engine.run(false))
        assertEquals(epoch, store.standing()!!.epoch)
        assertEquals(TransferState.SETTLED.column, rowOf(capture).state)
        assertEquals(listOf(chunk(large, 1), chunk(small, 0)), puts)
        assertFed(course, capture)
        assertRecalled(recalls, flashcard)
        assertARelationSentBeforeItsCaptureIsMadeOnceTheCaptureIsThere(hub)

        val reissued = (hub.reissue() as Answer.Ok).value
        assertEquals(paired.deviceId, reissued.deviceId)
        assertTrue(HubClient(url, paired.hubId, reissued.token, HubHttp.client()).hub() is Answer.Ok)
        assertEquals(ErrorCode.UNAUTHORIZED, (hub.hub() as Answer.Refused).code)
    }

    /**
     * #253: the Capture waits for an unmetered network and the evidence Relation to it does not, so the Hub refuses the
     * Relation. Once the Capture went and the feed has it, the Relation goes again without the user, and once.
     */
    private fun assertARelationSentBeforeItsCaptureIsMadeOnceTheCaptureIsThere(hub: HubClient) {
        val engine = SyncEngine(store, hub, clock, APP_VERSION, largeBlobBytes = 1)
        val capture = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(capture, "e2e 늦게 가는 사진".toByteArray().inputStream(), photo)
        captures.seal(capture)
        val note = items.create(ItemData(kind = ItemKind.NOTE, title = "먼저 간 노트", fields = JsonObject(emptyMap())))
        val relation = "item:$note|evidence|capture:$capture"
        val data = RelationData("item:$note", RelationType.EVIDENCE, "capture:$capture")
        db.enqueue(CreateRelation(UUID.randomUUID().toString(), relation, data), TransferState.PENDING)

        assertEquals(SyncOutcome.Synced(largeWaiting = true), engine.run(false))
        assertNotNull(db.cache().get("item", note))
        val refusal = wireJson.decodeFromString(MutationResult.serializer(), rowOf(relation).result!!)
        assertEquals(RejectReason.LINK_TARGET_MISSING, refusal.reason)

        assertEquals(SyncOutcome.Synced(), engine.run(true))
        assertNotNull(db.cache().get("capture", capture))
        assertEquals(SyncOutcome.Synced(), engine.run(true))

        assertNotNull(db.cache().get("relation", relation))
        val made = rowOf(relation)
        assertEquals(TransferState.SETTLED.column, made.state)
        assertEquals(SyncOutcome.Synced(), engine.run(true))
        assertEquals(made, rowOf(relation))
    }

    private fun rowOf(entityId: String) =
        db.outbox().inStates(TransferState.entries.map { it.column }).single { it.entityId == entityId }

    /** One recall of [card] counts, which the Hub has too, and one is told as refused for its time. */
    private fun assertRecalled(recalls: Recalls, card: String) {
        val id = Recalls.recallId(ROUND, card)
        assertNotNull(db.cache().get("recall", id))
        val cards = runBlocking { recalls.observe().first() }
        assertEquals(listOf(id), cards.cards.single { it.id == card }.recalls.map { it.id })
        assertEquals(listOf(RejectReason.SCHEMA to 1), cards.refused.map { it.reason to it.seqs.size })
    }

    private fun assertFed(course: String, capture: String) {
        assertNotNull(db.cache().get("item", course))
        assertNotNull(db.cache().get("capture", capture))
        assertEquals(2, db.cache().rowsOf("attachment").size)
    }

    private fun chunk(sha256: String, index: Int) = "/v1/blobs/uploads/$sha256/chunks/$index"

    /** Sends the first half of [body] to the Hub and then drops the connection, as a phone leaving coverage mid-chunk would. */
    private class HalfThenCut(private val body: RequestBody) : RequestBody() {
        override fun contentType(): MediaType? = body.contentType()

        override fun contentLength(): Long = body.contentLength()

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            val bytes = Buffer().also(body::writeTo)
            sink.write(bytes, bytes.size / 2)
            sink.flush()
            throw IOException("connection cut")
        }
    }

    private companion object {
        const val APP_VERSION = "0.1.0"
        const val ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a61"
        const val AHEAD_ROUND = "7a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a62"
        const val STALE_EPOCH = "3f2c1b0a-9e8d-4c7b-a6f5-e4d3c2b1a090"

        /** The title of the note the Suggestion hub_session.py seeds proposes, and the one this accept edits it to. */
        const val SEEDED_TITLE = "e2e 검토 메모"
        const val EDITED_TITLE = "e2e 검토 메모 (고침)"

        /** The synthetic Capture the seeded Suggestion's one Locator rests on. */
        const val SEEDED_CAPTURE = "9b2e4c1a-7d3f-4e8b-a6c5-1f0d2e3c4b5a"

        /** The Hub's 8 MiB chunk and a thousand bytes more: two chunks. */
        const val LARGE = 8 * 1024 * 1024 + 1000
    }
}
