package campuslife.android.data

import android.webkit.MimeTypeMap
import campuslife.android.campus.Campus
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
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
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * The originals no row names (#311, [OwnerDevice.unnamed]), as files to open and to save. Of each only its bytes are left: they
 * give its type, and its name is when it was stored and how its hash begins.
 */
class UnnamedOriginals(private val owner: OwnerDevice, private val files: BlobFiles) {
    private val types = ConcurrentHashMap<String, String>()

    fun observe(): Flow<Stock> = owner.db.cache().observeMaterialRows().conflate().map { stock() }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun stock() = Stock(owner.unnamed().map(::fileOf).sortedWith(compareByDescending<Thing.File> { it.at }.thenBy { it.id }))

    private fun fileOf(sha256: String): Thing.File {
        val type = types[sha256] ?: files.typeOf(sha256)?.also { types[sha256] = it }
        val at = Instant.ofEpochMilli(files.file(sha256).lastModified())
        val ending = type?.let { ENDINGS[it] ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        val attachment = Attachment(
            id = sha256,
            captureId = sha256,
            blobSha256 = sha256,
            role = AttachmentRole.FILE,
            originalFilename = "${STORED.format(at)} ${sha256.take(8)}${ending?.let { ".$it" }.orEmpty()}",
            detectedMime = type,
            cloudPolicy = CloudPolicy.LOCAL_ONLY,
        )
        return Thing.File(MaterialShelf.Entry(attachment, at, Material.of(attachment, emptyList(), emptyList())))
    }

    private companion object {
        val STORED: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))

        /** Of the types the phone knows no ending of, or another than files have. */
        val ENDINGS = mapOf("application/x-hwp" to "hwp", "application/hwp+zip" to "hwpx", "audio/mp4" to "m4a", "audio/aac" to "aac", "image/jpeg" to "jpg")
    }
}
