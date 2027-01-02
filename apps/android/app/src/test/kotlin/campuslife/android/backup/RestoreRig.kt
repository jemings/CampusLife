package campuslife.android.backup

import androidx.test.core.app.ApplicationProvider
import campuslife.android.data.EntityRef
import campuslife.android.data.Captures
import campuslife.android.data.OwnerMoments
import campuslife.android.data.Phone
import campuslife.android.data.Staging
import campuslife.android.data.ask
import campuslife.android.github.FakeGitHub
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.CourseFields
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

/** A phone with rows that it backed up to a repository of [gitHub], and another one that restores them. */
internal class RestoreRig(gitHub: FakeGitHub, private val folder: File) : AutoCloseable {
    val old = PhoneRig(gitHub, File(folder, "old").also { it.mkdirs() })
    val repo = old.net.repo
    val courses = mutableListOf<String>()

    /** Two courses, a note that was let go and one in the trash, and the Capture of a file. */
    fun fill() {
        repeat(2) { courses += old.phone.course("과목 $it") }
        old.phone.items.delete(EntityRef(MutableEntity.ITEM, old.phone.note("휴지통의 메모")))
        val gone = old.phone.note("지운 메모")
        old.phone.items.delete(EntityRef(MutableEntity.ITEM, gone))
        old.phone.owner.letGo(setOf(gone))
        old.phone.share("칠판의 사진")
    }

    fun backUp(): String = runBlocking { old.backups.run() }.let { old.notes!!.last!!.commit }

    /** The phone that restores, as its next [start] finds it. */
    var phone = open()
        private set

    private fun open() = Phone(File(folder, "new").also { it.mkdirs() })

    var busy: Busy? = null
    var begunAnew = 0
    var elapsedMs = 0L
    val slept = mutableListOf<Long>()
    val notesFile = File(folder, "new-notes")
    lateinit var backups: Backups
        private set
    var restores = restoring()
        private set

    private fun backingUp() = Backups(
        old.connection, OwnerMoments(phone.owner).also { phone.owner.identity() }, BackupNotesFile(notesFile), old.net.clock, { elapsedMs }, { "새 휴대폰" },
        PhoneRig.Notice(), phone.store::origin,
    ) { elapsedMs += it }

    private fun restoring(): Restores {
        backups = backingUp()
        return restoresOver({ busy })
    }

    /** What the phone has free. */
    var room: (File) -> Long = File::getUsableSpace

    fun restoresOver(busy: () -> Busy?): Restores {
        val staging = Staging(ApplicationProvider.getApplicationContext(), phone.store::staging) { room(it) }
        return Restores(old.connection, backups, phone.owner, phone.store, staging, busy, { begunAnew++ }, { elapsedMs }) {
            slept += it
            elapsedMs += it
        }
    }

    /** The process ends and the next one begins. */
    fun start() {
        phone.close()
        phone = open()
        restores = restoring()
    }

    val steps = mutableListOf<Restores.Step>()
    var newer = -1

    fun restore(stored: Stored? = null, ready: suspend (Int) -> Unit = {}) = runBlocking {
        val which = stored ?: restores.look().newest!!
        restores.restore(which, restores.contentsOf(which), { steps += it }) { newer = it; ready(it) }
    }

    val notes: BackupNotes? get() = BackupNotesFile(notesFile).read(repo.id)

    override fun close() {
        phone.close()
        old.close()
    }

    companion object {
        fun Phone.course(title: String): String = items.create(ItemData(ItemKind.COURSE, title, fields = CourseFields().toJson()))

        fun Phone.note(title: String): String = items.create(ItemData(ItemKind.NOTE, title, fields = JsonObject(emptyMap())))

        fun Phone.share(text: String): String {
            val file = Captures.Incoming(
                { text.byteInputStream() },
                Captures.NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY),
            )
            return captures.capture(Origin(OriginType.SHARE), listOf(file))
        }

        /** What a backup holds of a phone, table by table. */
        fun Phone.rows(): Map<String, List<List<String?>>> = listOf(
            "SELECT entity, id, rev, data FROM entity_cache ORDER BY entity, id",
            "SELECT entity, id, rev, purged_at FROM tombstone ORDER BY entity, id",
            "SELECT entity, id, content_sha256 FROM created_content ORDER BY entity, id",
            "SELECT hub_id, change_seq FROM owner",
        ).associateWith(db::ask)
    }
}
