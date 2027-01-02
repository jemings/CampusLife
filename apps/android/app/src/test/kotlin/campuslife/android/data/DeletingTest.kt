package campuslife.android.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.android.lectures.Thing
import campuslife.owner.contentOfWhatIsGone
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CloudPolicy
import campuslife.wire.CreateRelation
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.wireJson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.time.Duration
import java.util.UUID

/** What is deleted for good is what the user was told of, all of it and nothing else (D53). */
@RunWith(AndroidJUnit4::class)
class DeletingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var phone: Phone
    private lateinit var review: Review
    private lateinit var deleting: Deleting
    private val cleared = mutableListOf<Pair<Trace, Deleting.Gone>>()

    @Before
    fun open() {
        phone = Phone(folder.root)
        review = Review(phone.owner, phone.files)
        deleting = Deleting(phone.owner) { place, gone -> cleared += place to gone }
    }

    @After
    fun close() = phone.close()

    private fun text(vararg texts: String, note: String? = null) = phone.captures.capture(
        Origin(OriginType.SHARE),
        texts.map { Incoming({ it.byteInputStream() }, NewFile(AttachmentRole.TEXT, CloudPolicy.LOCAL_ONLY, declaredMime = "text/plain")) },
        userNote = note,
    )

    private fun photo(content: String) =
        phone.captures.capture(Origin(OriginType.CAMERA), listOf(Incoming({ content.byteInputStream() }, PHOTO)))

    private fun recording(sounds: List<String>, photos: List<String> = emptyList(), note: String? = null) = phone.captures.capture(
        Origin(OriginType.RECORD),
        sounds.mapIndexed { at, sound -> Incoming({ sound.byteInputStream() }, NewFile(AttachmentRole.AUDIO_SEGMENT, CloudPolicy.LOCAL_ONLY, seq = at.toLong())) } +
            photos.map { Incoming({ it.byteInputStream() }, PHOTO) },
        userNote = note,
    )

    private fun things(capture: String): List<Thing> = runBlocking { Lectures(phone.db, phone.items).observeStock().first() }.of(capture)

    private fun thing(capture: String): Thing = things(capture).first()

    /** What the user is told of [thing] as they ask to delete it. */
    private fun asked(thing: Thing): Deleting.Plan = (deleting.plan(thing) as Deleting.Answer.Ask).plan

    private fun task(capture: String, title: String): String = review.makeItem(capture, title, ItemKind.TASK)!!

    /** An Item made of [capture] as well, which is out of the Inbox by then. */
    private fun alsoMade(capture: String, title: String, body: String, type: RelationType = RelationType.EVIDENCE): String = madeOf("capture:$capture", title, body, type)

    private fun madeOf(end: String, title: String, body: String? = null, type: RelationType = RelationType.EVIDENCE): String = phone.owner.write {
        val id = createItem(ItemData(ItemKind.NOTE, title, body = body, fields = JsonObject(emptyMap())))
        val relation = RelationData("item:$id", type, end)
        apply(CreateRelation(UUID.randomUUID().toString(), "${relation.from}|${type.value}|${relation.to}", relation))
        id
    }

    /** An Item that cites [locator], as a card does. */
    private fun citing(title: String, locator: String): String =
        phone.items.create(ItemData(ItemKind.NOTE, title, fields = wireJson.parseToJsonElement("""{"refs":[{"key":"p","locators":[$locator]}]}""").jsonObject))

    private fun shared(vararg files: Pair<String, AttachmentRole>, url: String? = null, note: String? = null) = phone.captures.capture(
        Origin(OriginType.SHARE),
        files.mapIndexed { at, (content, role) -> Incoming({ content.byteInputStream() }, NewFile(role, CloudPolicy.LOCAL_ONLY, filename = "$at.jpg")) },
        url = url,
        userNote = note,
    )

    /** The title of each Item the user is told of as they ask to delete [thing], and whether it is chosen beforehand. */
    private fun chosen(thing: Thing): Map<String, Boolean> = asked(thing).made.associate { it.title to it.mayHoldIt }

    private fun Thing.holds(content: String) = this is Thing.File && entry.attachment.blobSha256 == original(content)

    private fun throwAway(id: String) = phone.items.delete(EntityRef(MutableEntity.ITEM, id))

    private fun body(id: String): String? = phone.items.item(id)!!.row["body"]?.jsonPrimitive?.contentOrNull

    private fun original(content: String): String = phone.files.all().single { phone.files.file(it).readText() == content }

    private fun assertNothingLeftOf(words: String) {
        assertFalse(words, words in phone.db.everything().toString())
        assertEquals(emptyList<String>(), contentOfWhatIsGone(RoomSeededStore(phone.db).state()))
        assertEquals(emptyList<String>(), phone.db.broken())
        assertFalse("a file", phone.files.all().any { words in phone.files.file(it).readText() })
    }

    @Test
    fun `the user is told of the Items made of it, and those chosen go with it, words and all`() {
        val capture = text("비밀 하나를 적은 글", note = "남는 메모")
        val goes = task(capture, "함께 지울 일")
        val stays = alsoMade(capture, "남길 메모", "비밀 아닌 말")
        alsoMade(capture, "만든 것이 아닌 항목", "이 글에 대한 내 생각", RelationType.ABOUT)
        val other = photo("다른 사진")

        val plan = asked(thing(capture))
        assertEquals(setOf(original("비밀 하나를 적은 글")), plan.originals)
        assertEquals(listOf("남길 메모" to false, "함께 지울 일" to false), plan.made.map { it.title to it.isTrashed }.sortedBy { it.first })
        assertTrue("the note typed with it stays, and is told of", plan.wordsStay)

        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(thing(capture), plan, setOf(goes)))

        assertNothingLeftOf("비밀 하나")
        assertEquals(setOf("남길 메모", "만든 것이 아닌 항목"), phone.items.items().map { it.title }.toSet())
        assertEquals("비밀 아닌 말", body(stays))
        assertTrue("the Capture stays", "남는 메모" in phone.db.everything().toString())
        assertEquals(setOf(original("다른 사진")), phone.files.all())
        assertEquals(1, things(other).size)
        val gone = Deleting.Gone(plan.originals, emptySet())
        assertEquals(listOf(Trace.RECORDING_FOLDER, Trace.PHOTO_FOLDER, Trace.EXCERPTS, Trace.SEARCH, Trace.NOTE_DRAFTS, Trace.FORMS, Trace.NOTIFICATIONS).map { it to gone }, cleared)
    }

    @Test
    fun `a recording goes whole, and the photos taken in it stay`() {
        val capture = recording(listOf("첫 구간", "둘째 구간"), listOf("칠판 사진"))
        val another = recording(listOf("다른 강의"))
        val sound = things(capture).single { it is Thing.Sound }

        val plan = asked(sound)
        assertEquals(listOf(1, 0), listOf(plan.photosStay, plan.othersStay))
        assertEquals("with its photo the sound would stay", listOf(0, 1), asked(things(capture).single { it is Thing.Photo }).let { listOf(it.photosStay, it.othersStay) })
        assertEquals(setOf("첫 구간", "둘째 구간").map(::original).toSet(), plan.originals)

        deleting.delete(sound, plan, emptySet())

        assertEquals(setOf("칠판 사진", "다른 강의").map(::original).toSet(), phone.files.all())
        assertEquals(listOf(true), things(capture).map { it is Thing.Photo })
        assertEquals(1, things(another).size)
        assertEquals(setOf(setOf(capture)), cleared.map { (_, gone) -> gone.recordings }.toSet())
    }

    /** Nothing can be made of it, and nothing on its card would tell what it was. */
    @Test
    fun `a Capture with nothing left waits in the Inbox no more, and one with a note or an address still does`() {
        val empty = text("공지")
        val said = listOf(text("다른 공지", note = "남는 메모"), shared("또 다른 공지" to AttachmentRole.TEXT, url = "https://example.invalid/a"))
        fun waiting() = runBlocking { review.observe().first() }.captures.map { it.id }.toSet()
        assertEquals(setOf(empty) + said, waiting())

        for (capture in said + empty) deleting.delete(thing(capture), asked(thing(capture)), emptySet())

        assertEquals(said.toSet(), waiting())
    }

    /** One file is kept for both (D2), so the one cannot go without the other. */
    @Test
    fun `the same bytes taken in twice are told of and go from both`() {
        val first = photo("같은 사진")
        val second = photo("같은 사진")
        val made = task(second, "둘째에서 만든 일")

        val plan = asked(thing(first))
        assertEquals(1, plan.alsoIn)
        assertEquals(listOf(made), plan.made.map { it.id })

        deleting.delete(thing(first), plan, setOf(made))

        assertEquals(emptyList<Thing>(), things(first) + things(second))
        assertEquals(emptySet<String>(), phone.files.all())
    }

    /** The words were in rows that were written again since, in the -wal and in the pages the database keeps free. */
    @Test
    fun `no file of the app holds a word of it, of an Item that went by itself or of an older text of it`() {
        val capture = text("비밀 하나를 적은 글 ".repeat(2_000))
        val made = task(capture, "비밀 하나")
        repeat(20) { at -> phone.items.create(ItemData(ItemKind.NOTE, "남는 메모 $at", body = "나".repeat(5_000), fields = JsonObject(emptyMap()))) }
        phone.items.patch(EntityRef(MutableEntity.ITEM, made), UserData.Drawn(mapOf("title" to JsonPrimitive("비밀 하나")))) { mapOf("title" to JsonPrimitive("고친 제목")) }
        val alone = phone.items.create(ItemData(ItemKind.NOTE, "비밀 하나", body = "비밀 하나 ".repeat(1_000), fields = JsonObject(emptyMap())))
        throwAway(alone)
        assertTrue("the words are in no file, so this shows nothing", filesWith("비밀 하나").size > 1)

        deleting.delete(thing(capture), asked(thing(capture)), setOf(made))
        Trash(phone.owner).deleteForGood(setOf(alone))

        assertEquals(emptyList<String>(), filesWith("비밀 하나"))
        assertEquals("the rest is there", 20, phone.items.items().size)
    }

    /** What was typed or shared is in no file: it goes with its Capture (D55). */
    @Test
    fun `a quick note goes for good with the Items chosen, and its words are in no place any more`() {
        val capture = words("비밀 하나", "https://example.invalid/비밀")
        val goes = task(capture, "함께 지울 일")
        val stays = alsoMade(capture, "남길 메모", "비밀 아닌 말")
        val other = words("남는 글")

        val plan = asked(thing(capture))
        assertEquals(capture, plan.whole)
        assertEquals(emptySet<String>(), plan.originals)
        assertEquals(setOf(goes, stays), plan.made.map { it.id }.toSet())
        assertFalse("the words go", plan.wordsStay)

        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(thing(capture), plan, setOf(goes)))

        assertNothingLeftOf("비밀 하나")
        assertNothingLeftOf("example.invalid")
        assertEquals(emptyList<String>(), filesWith("비밀 하나"))
        assertEquals(listOf(stays), phone.items.items().map { it.id })
        assertEquals(listOf(other), runBlocking { review.observe().first() }.captures.map { it.id })
        assertEquals(Trace.entries - setOf(Trace.ROWS, Trace.OUTBOX, Trace.FILE, Trace.DATABASE_FILE), cleared.map { it.first })
    }

    @Test
    fun `a Capture goes with what was taken in with it, but for what another has too`() {
        val capture = phone.captures.capture(
            Origin(OriginType.SHARE),
            listOf(
                Incoming({ "칠판".byteInputStream() }, PHOTO), Incoming({ "같은 사진".byteInputStream() }, PHOTO),
                Incoming({ "비밀 하나를 적은 글".byteInputStream() }, NewFile(AttachmentRole.TEXT, CloudPolicy.LOCAL_ONLY)),
            ),
            userNote = "비밀 하나",
        )
        val other = photo("같은 사진")
        val whole = Thing.Words(captureOf(capture))

        val plan = asked(whole)
        assertEquals(listOf(2, 1, 1), listOf(plan.withPhotos, plan.withFiles, plan.staysElsewhere))
        assertEquals(setOf("칠판", "비밀 하나를 적은 글").map(::original).toSet(), plan.originals)

        deleting.delete(whole, plan, emptySet())

        assertNothingLeftOf("비밀 하나")
        assertEquals(setOf(original("같은 사진")), phone.files.all())
        assertEquals(1, things(other).size)
        assertEquals(Deleting.Answer.Gone, deleting.plan(whole))
    }

    /** Its sound went before, for which the first was marked; the other was made since. */
    @Test
    fun `no Item changes that is not named, and one that lost the sound before keeps the time of that`() {
        val capture = recording(listOf("소리"), note = "강의실이 바뀜")
        fun cites(title: String) = citing(title, """{"v":1,"kind":"media_time","capture":"$capture","start_ms":0,"end_ms":1000}""")
        fun row(id: String) = phone.items.item(id)!!.row
        val marked = cites("3분의 카드")
        things(capture).first { it is Thing.Sound }.let { deleting.delete(it, asked(it), emptySet()) }
        val since = cites("나중에 만든 카드")
        val before = listOf(marked, since).map(::row)
        assertEquals(listOf(true, false), before.map { "evidence_purged_at" in it })
        phone.time.pass(Duration.ofMinutes(5))
        val whole = Thing.Words(captureOf(capture))

        val plan = asked(whole)
        deleting.delete(whole, plan, emptySet())

        assertEquals(setOf(marked, since), plan.made.mapTo(HashSet()) { it.id })
        assertEquals(listOf(true, false), listOf(marked, since).map(::row).zip(before) { after, was -> after == was })
    }

    @Test
    fun `a sound that another Capture has too is said to stay there`() {
        val capture = recording(listOf("소리", "둘째"), note = "강의실이 바뀜")
        shared("소리" to AttachmentRole.FILE)

        val plan = asked(Thing.Words(captureOf(capture)))

        assertEquals(1 to setOf(original("둘째")), plan.staysElsewhere to plan.originals)
    }

    @Test
    fun `an Item that only cites a moment of a recording is named when the whole Capture goes`() {
        val capture = recording(listOf("소리"), note = "강의실이 바뀜")
        citing("3분의 카드", """{"v":1,"kind":"media_time","capture":"$capture","start_ms":0,"end_ms":1000}""")

        assertEquals(mapOf("3분의 카드" to true), chosen(Thing.Words(captureOf(capture))))
    }

    /** It was written from what was shared elsewhere, whose whole is there still. */
    @Test
    fun `an Item of another Capture that cites a file of this one keeps what it says of its own whole`() {
        val item = task(text("가".repeat(120_000)), "긴 글 읽기")
        val capture = shared("칠판" to AttachmentRole.PHOTO, note = "칠판을 찍음")
        val photo = things(capture).filterIsInstance<Thing.Photo>().single()
        phone.owner.write {
            val cites = RelationData("item:$item", RelationType.EVIDENCE, "attachment:${photo.id}")
            apply(CreateRelation(UUID.randomUUID().toString(), "${cites.from}|evidence|${cites.to}", cites))
        }
        val before = body(item)
        val whole = Thing.Words(captureOf(capture))

        val plan = asked(whole)
        assertEquals(mapOf("긴 글 읽기" to true), chosen(whole))
        deleting.delete(whole, plan, emptySet())

        assertEquals(before, body(item))
        assertTrue(before!!.contains("전체"))
    }

    /** Its words stay as the rest of a file does not, so the shortened copy no longer says where the whole is. */
    @Test
    fun `an Item that stays no longer says that the whole is in a text that went with its Capture`() {
        val capture = text("가".repeat(120_000), note = "긴 글")
        val stays = task(capture, "남길 일")
        val whole = Thing.Words(captureOf(capture))

        deleting.delete(whole, asked(whole), emptySet())

        assertTrue(body(stays)!!.endsWith("전체가 든 원본은 영구 삭제했습니다.)"))
    }

    /** The other Capture is none the Item was made of: no screen leads from it there. */
    @Test
    fun `nor when another Capture has the same text`() {
        val capture = text("가".repeat(120_000), note = "긴 글")
        text("가".repeat(120_000))
        val stays = task(capture, "남길 일")
        val whole = Thing.Words(captureOf(capture))

        deleting.delete(whole, asked(whole), emptySet())

        assertEquals(null, review.beyondBody(stays))
        assertTrue(body(stays)!!.takeLast(60), body(stays)!!.endsWith("전체가 든 원본은 영구 삭제했습니다.)"))
    }

    @Test
    fun `a Capture whose photo a recording going on holds too stays until it has ended`() {
        val capture = phone.captures.capture(Origin(OriginType.SHARE), listOf(Incoming({ "칠판".byteInputStream() }, PHOTO)), userNote = "칠판 메모")
        val live = phone.captures.open(Origin(OriginType.RECORD))
        phone.captures.addFile(live, "칠판".byteInputStream(), PHOTO)

        assertEquals(Deleting.Answer.Unfinished, deleting.plan(Thing.Words(captureOf(capture))))
    }

    private fun words(note: String?, url: String? = null): String = phone.captures.capture(Origin(OriginType.MANUAL), emptyList(), userNote = note, url = url)

    private fun captureOf(id: String): Capture = wireJson.decodeFromString(Capture.serializer(), phone.db.cache().get("capture", id)!!.data)

    /** The files of the app that hold [words] anywhere in their bytes. */
    private fun filesWith(words: String): List<String> {
        val sought = String(words.toByteArray(), Charsets.ISO_8859_1)
        return folder.root.walk().filter { it.isFile && sought in it.readText(Charsets.ISO_8859_1) }.map { it.name }.toList()
    }

    /** What goes unasked cannot be brought back: beside the words, only a citation is a reason to think that an Item has any of it. */
    @Test
    fun `chosen beforehand is what may say what goes, and what was only taken in with it is told of`() {
        val capture = shared("사진 하나" to AttachmentRole.FILE, "사진 둘" to AttachmentRole.FILE, "모임 안내" to AttachmentRole.TEXT)
        task(capture, "모임 가기")
        citing("사진의 카드", """{"v":1,"kind":"document","blob":"${original("사진 하나")}"}""")
        val (one, other, words) = listOf("사진 하나", "사진 둘", "모임 안내").map { content -> things(capture).single { it.holds(content) } }
        madeOf("attachment:${other.id}", "사진 둘의 일")

        assertEquals(mapOf("모임 가기" to false, "사진의 카드" to true), chosen(one))
        assertEquals(mapOf("모임 가기" to false, "사진 둘의 일" to true), chosen(other))
        assertEquals(mapOf("모임 가기" to true), chosen(words))
    }

    /** One file is kept for both, so the words of each go with it. */
    @Test
    fun `what was made of the same text in another Capture is chosen too, and kept it does not say that the whole is there`() {
        val captures = (1..2).map { shared("가".repeat(120_000) to AttachmentRole.TEXT) }
        val made = captures.mapIndexed { at, capture -> task(capture, "일 $at") }

        for (capture in captures) assertEquals(mapOf("일 0" to true, "일 1" to true), chosen(thing(capture)))
        deleting.delete(thing(captures.first()), asked(thing(captures.first())), emptySet())

        for (id in made) assertFalse(body(id)!!.takeLast(60), "원본에 그대로 있습니다" in body(id)!!)
    }

    /** Most of what it cites stays with a part of it. */
    @Test
    fun `what cites a recording is chosen beforehand with all of it, and only named with a part of it`() {
        val sounds = listOf("앞 소리", "뒤 소리")
        val lecture = recording(sounds)
        citing("녹음의 카드", """{"v":1,"kind":"media_time","capture":"$lecture","start_ms":0,"end_ms":1}""")
        val part = shared(sounds.first() to AttachmentRole.FILE)

        assertEquals(mapOf("녹음의 카드" to true), chosen(thing(lecture)))
        assertEquals(mapOf("녹음의 카드" to false), chosen(thing(part)))
    }

    /** As a part of a recording that was saved and taken in again. */
    @Test
    fun `a recording that loses a part of its sound is told of by when it was made, and is not said to go`() {
        val two = recording(listOf("앞 소리", "뒤 소리"))
        val made = phone.time.now
        val file = shared("앞 소리" to AttachmentRole.FILE)

        asked(thing(file)).let { assertEquals(emptySet<String>() to listOf(made), it.recordings to it.cutRecordings) }
        deleting.delete(thing(file), asked(thing(file)), emptySet())
        assertEquals(listOf("뒤 소리"), phone.files.all().map { phone.files.file(it).readText() })

        val again = shared("뒤 소리" to AttachmentRole.FILE)
        asked(thing(again)).let { assertEquals(setOf(two) to emptyList<Any>(), it.recordings to it.cutRecordings) }
    }

    @Test
    fun `the same bytes twice in one Capture go both, and are in no other record`() {
        val capture = shared("사진" to AttachmentRole.FILE, "사진" to AttachmentRole.FILE, "다른 사진" to AttachmentRole.FILE)
        val first = things(capture).first { it.holds("사진") }

        asked(first).let { assertEquals(listOf(0, 1, 1), listOf(it.alsoIn, it.twins, it.othersStay)) }
        deleting.delete(first, asked(first), emptySet())
        assertEquals(1, things(capture).size)
    }

    @Test
    fun `an address shared with it is told to stay, and so is a note, and neither when it is of another Capture`() {
        assertTrue(asked(thing(shared("사진" to AttachmentRole.FILE, url = "https://example.invalid/b"))).wordsStay)
        assertTrue(asked(thing(shared("다른 사진" to AttachmentRole.FILE, note = "메모"))).wordsStay)
        assertFalse(asked(thing(shared("다른 사진" to AttachmentRole.FILE))).wordsStay)
    }

    /** What is shortened says that the whole is in the original, which would be a lie. */
    @Test
    fun `an Item that stays, in the trash too, no longer says that the whole is in the original`() {
        val long = "가".repeat(120_000)
        val capture = text(long)
        val shown = task(capture, "남길 일")
        val cut = body(shown)!!
        val trashed = alsoMade(capture, "휴지통의 일", cut).also(::throwAway)
        val untouched = task(text("나".repeat(120_000)), "다른 원본의 일")

        val plan = asked(thing(capture))
        assertEquals(setOf(false, true), plan.made.map { it.isTrashed }.toSet())
        deleting.delete(thing(capture), plan, emptySet())

        assertFalse("the Item stays in the trash", phone.items.items().any { it.id == trashed })
        phone.items.restore(EntityRef(MutableEntity.ITEM, trashed))
        for (id in listOf(shown, trashed)) {
            assertEquals(cut.substringBefore("\n\n("), body(id)!!.substringBefore("\n\n("))
            assertTrue(body(id)!!.takeLast(60), body(id)!!.endsWith("전체가 든 원본은 영구 삭제했습니다.)"))
            assertFalse("a body no form takes", isTooLong(body(id)!!))
        }
        assertTrue(body(untouched)!!.endsWith("전체는 담은 원본에 그대로 있습니다.)"))
    }

    @Test
    fun `the whole of a shortened text is not said to be gone with a photo shared with it`() {
        val capture = shared("사진" to AttachmentRole.FILE, "가".repeat(120_000) to AttachmentRole.TEXT)
        val made = task(capture, "남길 일")
        val photo = things(capture).single { it.holds("사진") }

        deleting.delete(photo, asked(photo), emptySet())

        assertTrue(body(made)!!.takeLast(60), body(made)!!.endsWith("전체는 담은 원본에 그대로 있습니다.)"))
    }

    @Test
    fun `an Item made meanwhile is asked about first, and nothing goes before`() {
        val capture = text("강의실이 바뀌었습니다")
        val plan = asked(thing(capture))
        val made = task(capture, "그사이 만든 일")
        val rows = phone.db.everything()

        val changed = deleting.delete(thing(capture), plan, emptySet()) as Deleting.Outcome.Changed

        assertEquals(listOf(made), (changed.answer as Deleting.Answer.Ask).plan.made.map { it.id })
        assertEquals(rows, phone.db.everything())
        assertEquals(1, phone.files.all().size)
    }

    @Test
    fun `what a recording going on holds too stays until it has ended`() {
        val capture = photo("칠판")
        val live = phone.captures.open(Origin(OriginType.RECORD))
        phone.captures.addFile(live, "칠판".byteInputStream(), PHOTO)
        val rows = phone.db.everything()

        assertEquals(Deleting.Answer.Unfinished, deleting.plan(thing(capture)))

        assertEquals(rows, phone.db.everything())
        phone.captures.seal(live)
        assertEquals(1, asked(thing(capture)).alsoIn)
    }

    /** No screen of this phone settles a conflict yet (#316): it is told of and stays. */
    @Test
    fun `an Item a conflict keeps is not deleted along`() {
        val capture = text("휴강 안내")
        val made = task(capture, "두 값이 있는 일")
        phone.db.hold(
            """{"id":"${HubRows.id(2)}","rev":1,"entity_ref":"item:$made","mutation_id":"${HubRows.id(3)}",
                "set":{"title":{"from":"가","to":"나"}},"created_at":"2026-03-02T00:00:00.000Z"}""",
            "conflict_record",
        )

        val plan = asked(thing(capture))
        assertEquals(listOf(true), plan.made.map { it.isHeld })
        deleting.delete(thing(capture), plan, setOf(made))

        assertEquals(listOf(made), phone.items.items().map { it.id })
        assertEquals(emptySet<String>(), phone.files.all())
    }

    @Test
    fun `one that is gone already is said to be, and nothing else goes`() {
        val capture = photo("사진")
        val thing = thing(capture)
        val plan = asked(thing)
        photo("다른 사진")
        deleting.delete(thing, plan, emptySet())

        assertEquals(Deleting.Answer.Gone, deleting.plan(thing))
        assertEquals(Deleting.Outcome.Changed(Deleting.Answer.Gone), deleting.delete(thing, plan, emptySet()))
        assertEquals(1, phone.files.all().size)
    }

    @Test
    fun `a file that cannot be deleted yet is said to be left, and goes as the app looks next`() {
        val capture = photo("사진")
        phone.files.failing = original("사진")

        assertEquals(Deleting.Outcome.Deleted(filesLeft = true), deleting.delete(thing(capture), asked(thing(capture)), emptySet()))

        assertEquals(emptyList<Thing>(), things(capture))
        phone.files.failing = null
        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()
        assertEquals(emptySet<String>(), phone.files.all())
    }

    /** As bytes of it may be all there is to take in anew where it was recorded. */
    @Test
    fun `what changed since the user was asked is told before anything goes, from wherever`() {
        val capture = photo("사진")
        val plan = asked(thing(capture))
        task(capture, "그사이 만든 일")

        val outcome = deleting.delete(thing(capture), plan, emptySet())

        assertEquals(Deleting.Outcome.Changed(deleting.plan(thing(capture))), outcome)
        assertEquals(emptyList<Any>(), cleared)
    }

    /** Its row in [OwnerDevice.unnamed] is gone by then, and a list that shows it still may be pressed. */
    @Test
    fun `an original whose file is left is not asked about again as one no row names`() {
        photo("이름 없는 사진")
        phone.db.lose()
        val thing = runBlocking { UnnamedOriginals(phone.owner, phone.files).observe().first() }.things.single()
        phone.files.failing = original("이름 없는 사진")
        assertEquals(Deleting.Outcome.Deleted(filesLeft = true), deleting.delete(thing, asked(thing), emptySet()))

        assertEquals(Deleting.Answer.Gone, deleting.plan(thing))
    }

    @Test
    fun `what fails once the rows are gone is no failure of the deletion, and is done as the app looks next`() {
        val capture = photo("사진")
        val statements = phone.db.openHelper.writableDatabase
        statements.execSQL("CREATE TRIGGER disk_full BEFORE DELETE ON purged_blob BEGIN SELECT RAISE(ABORT, 'disk full'); END")

        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(thing(capture), asked(thing(capture)), emptySet()))

        assertEquals(emptyList<Thing>(), things(capture))
        assertEquals(listOf(Trace.EXCERPTS, Trace.SEARCH, Trace.NOTE_DRAFTS, Trace.FORMS, Trace.NOTIFICATIONS), cleared.map { it.first }.takeLast(5))
        statements.execSQL("DROP TRIGGER disk_full")
        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()
        assertEquals(emptyList<PurgedBlob>(), phone.db.owner().purgedBlobs())
    }

    /** As on a disk that stays full for days. */
    @Test
    fun `a log is emptied at the first look that can, however many could not`() {
        val capture = text("비밀 하나를 적은 글")
        val made = task(capture, "비밀 하나")
        phone.logFails = true
        deleting.delete(thing(capture), asked(thing(capture)), setOf(made))
        repeat(3) {
            phone.time.pass(Duration.ofDays(1))
            assertThrows(SQLiteFullException::class.java, phone.owner::look)
        }
        assertTrue("the log was emptied, so this shows nothing", filesWith("비밀 하나").isNotEmpty())
        phone.logFails = false

        phone.owner.look()

        assertEquals(emptyList<String>(), filesWith("비밀 하나"))
    }

    /** SQLite says so of a log that is being read, and fails nothing. */
    @Test
    fun `a log that was being read at the deletion and at the look after it is emptied by the next`() {
        val capture = text("비밀 하나를 적은 글")
        val made = task(capture, "비밀 하나")
        SQLiteDatabase.openDatabase(phone.store.database.path, null, SQLiteDatabase.OPEN_READONLY).use { reader ->
            reader.execSQL("SAVEPOINT reading")
            reader.rawQuery("SELECT count(*) FROM entity_cache", null).use { it.moveToFirst() }
            deleting.delete(thing(capture), asked(thing(capture)), setOf(made))
            phone.time.pass(Duration.ofDays(1))
            phone.owner.look()
        }
        assertTrue("the log was emptied, so this shows nothing", filesWith("비밀 하나").isNotEmpty())

        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()

        assertEquals(emptyList<String>(), filesWith("비밀 하나"))
    }

    /** Right after the log was emptied, and before it is written down how far it was. */
    @Test
    fun `what goes as the log is being emptied is emptied by the next look`() {
        val (first, second) = listOf("먼저 간 것", "그사이 간 것")
            .map { title -> phone.items.create(ItemData(ItemKind.NOTE, title, fields = JsonObject(emptyMap()))).also(::throwAway) }
        phone.afterLog = {
            phone.afterLog = {}
            phone.owner.write { letGo(setOf(second)) }
        }

        phone.owner.letGo(setOf(first))

        assertEquals("the second is there still, so this shows nothing", emptyList<Any>(), runBlocking { Trash(phone.owner).observe().first() })
        assertTrue("it is in no file, so this shows nothing", filesWith("그사이 간 것").isNotEmpty())
        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()
        assertEquals(emptyList<String>(), filesWith("그사이 간 것"))
    }

    @Test
    fun `a log that cannot be emptied is no failure of a deletion, and is emptied as the app looks next`() {
        val capture = text("비밀 하나를 적은 글")
        val made = task(capture, "비밀 하나")
        val alone = phone.items.create(ItemData(ItemKind.NOTE, "비밀 하나", fields = JsonObject(emptyMap()))).also(::throwAway)
        phone.logFails = true

        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(thing(capture), asked(thing(capture)), setOf(made)))
        assertEquals(setOf(alone), Trash(phone.owner).deleteForGood(setOf(alone)))

        assertTrue("the log was emptied, so this shows nothing", filesWith("비밀 하나").isNotEmpty())
        phone.logFails = false
        phone.time.pass(Duration.ofDays(1))
        phone.owner.look()
        assertEquals(emptyList<String>(), filesWith("비밀 하나"))
    }

    /** What the trash says before it deletes an Item. */
    @Test
    fun `an Item that goes from the trash leaves the original it was made of`() {
        val capture = text("공지")
        val made = task(capture, "지울 일").also(::throwAway)

        assertEquals(setOf(made), Trash(phone.owner).deleteForGood(setOf(made)))
        phone.owner.look()

        assertEquals("공지", phone.files.file((thing(capture) as Thing.File).entry.attachment.blobSha256).readText())
    }

    @Test
    fun `an original no row names goes when it is the one named, and no other does`() {
        val (gone, stays) = listOf("이름 없는 하나", "이름 없는 둘").map { content ->
            photo(content)
            original(content)
        }
        phone.db.lose()
        val unnamed = runBlocking { UnnamedOriginals(phone.owner, phone.files).observe().first() }.things

        val plan = asked(unnamed.single { it.id == gone })
        assertEquals(Deleting.Plan(setOf(gone)), plan)
        assertEquals(Deleting.Outcome.Deleted(filesLeft = false), deleting.delete(unnamed.single { it.id == gone }, plan, emptySet()))

        assertEquals(setOf(stays), phone.files.all())
        assertEquals(listOf(stays), phone.owner.unnamed())
        assertEquals("gone already", Deleting.Answer.Gone, deleting.plan(unnamed.single { it.id == gone }))
        // The same file is taken in again, and is no longer one without a record.
        photo("이름 없는 둘")
        assertEquals(Deleting.Answer.Gone, deleting.plan(unnamed.single { it.id == stays }))
    }

    private companion object {
        val PHOTO = NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY, declaredMime = "image/jpeg")
    }
}
