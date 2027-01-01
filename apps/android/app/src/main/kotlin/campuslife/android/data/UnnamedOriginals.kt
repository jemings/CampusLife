package campuslife.android.data

import android.webkit.MimeTypeMap
import campuslife.android.campus.Campus
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.android.record.isSoundAlone
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Material
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * The originals no row names (#311, [OwnerDevice.unnamed]), as files to open and to save. Of each only its bytes are left: they
 * give its type, and its name is when it was stored, unless it is gone, and how its hash begins. A recording of the app's own is an MPEG-4 file, which
 * without a name to tell by has the type of a film too: of these alone the tracks are read.
 */
class UnnamedOriginals(private val owner: OwnerDevice, private val files: BlobFiles) {
    private val types = ConcurrentHashMap<String, String>()

    fun observe(): Flow<Stock> = combine(owner.db.cache().observeMaterialRows(), owner.db.owner().observePurges()) { _, _ -> }
        .conflate().map { stock() }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** Whether the original [sha256] is here, as originals go. */
    fun observeHeld(sha256: String): Flow<Boolean> = owner.db.owner().observePurges().map { files.has(sha256) }

    private fun stock() = Stock(owner.unnamed().map(::fileOf).sortedWith(compareByDescending<Thing.File> { it.at }.thenBy { it.id }))

    /** What the original [sha256] is called and typed here; for one that a process before had open, too. */
    fun named(sha256: String): MaterialShelf.Named = fileOf(sha256).entry.attachment.run { MaterialShelf.Named(originalFilename, detectedMime) }

    private fun typeOf(sha256: String): String? = files.typeOf(sha256)?.let { if (it == MPEG4 && isSoundAlone(files.file(sha256))) SOUND else it }

    private fun fileOf(sha256: String): Thing.File {
        val type = types[sha256] ?: typeOf(sha256)?.also { types[sha256] = it }
        val at = files.file(sha256).lastModified().takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        val ending = type?.let { ENDINGS[it] ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        val attachment = Attachment(
            id = sha256,
            captureId = sha256,
            blobSha256 = sha256,
            role = AttachmentRole.FILE,
            originalFilename = "${at?.let { "${STORED.format(it)} " }.orEmpty()}${sha256.take(8)}${ending?.let { ".$it" }.orEmpty()}",
            detectedMime = type,
            cloudPolicy = CloudPolicy.LOCAL_ONLY,
        )
        return Thing.File(MaterialShelf.Entry(attachment, at, Material.of(attachment, emptyList(), emptyList())))
    }

    private companion object {
        const val MPEG4 = "application/mp4"
        const val SOUND = "audio/mp4"

        val STORED: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))

        /** Of the types the phone knows no ending of, or another than files have. */
        val ENDINGS = mapOf("application/x-hwp" to "hwp", "application/hwp+zip" to "hwpx", MPEG4 to "mp4", SOUND to "m4a", "audio/aac" to "aac", "image/jpeg" to "jpg")
    }
}
