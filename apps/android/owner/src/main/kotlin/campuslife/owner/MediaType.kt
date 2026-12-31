package campuslife.owner

import java.text.Normalizer

/** The bytes of a file, read where they are asked for: a recording is not held in memory. */
interface FileBytes {
    val size: Long

    /** The bytes from [at] on, [count] of them. [mediaType] asks for none that are not in the file, wherever a header points. */
    fun read(at: Long, count: Int): ByteArray
}

/** [count] bytes from [at] on, or as many of them as the file has. */
internal fun FileBytes.readWithin(at: Long, count: Int): ByteArray =
    if (at in 0 until size && count > 0) read(at, minOf(count.toLong(), size - at).toInt()) else ByteArray(0)

/** The file is damaged, or not one to open: encrypted, or an archive whose names could reach outside it. */
internal class NotReadable(why: String) : Exception(why)

/**
 * The media type of an Attachment (detected_mime): what the bytes prove, narrowed by the declared type and then the
 * file name where the bytes cannot say more. A name of another family is ignored. null for a file that cannot be read or
 * is refused. The rules are the Hub's (extract/sniff.py, extract/formats.py).
 */
fun mediaType(file: FileBytes, originalFilename: String?, declaredMime: String?): String? {
    val family = try {
        familyOf(file)
    } catch (_: NotReadable) {
        return null
    }
    val extension = originalFilename?.let(::extensionOf)
    val claims = listOfNotNull(FORMATS.firstOrNull { it.mediaType == declaredMime }, FORMATS.firstOrNull { extension != null && extension in it.extensions })
    return claims.firstOrNull { it.family == family && it.mediaType != family }?.mediaType ?: family
}

/** After the last dot of the last part of a path, in lower case; null without a name before it. */
private fun extensionOf(filename: String): String? {
    val name = Normalizer.normalize(filename, Normalizer.Form.NFC).substringAfterLast('/').substringAfterLast('\\')
    val dot = name.lastIndexOf('.')
    return if (dot > 0) name.substring(dot + 1).lowercase().ifEmpty { null } else null
}

private const val PDF = "application/pdf"
private const val ZIP = "application/zip"
private const val CFB = "application/x-cfb"
private const val TEXT = "text/plain"
private const val UNKNOWN = "application/octet-stream"
private const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
private const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
private const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
private const val HWPX = "application/hwp+zip"
private const val DOC = "application/msword"
private const val PPT = "application/vnd.ms-powerpoint"
private const val XLS = "application/vnd.ms-excel"
private const val HWP = "application/x-hwp"
private const val PNG = "image/png"
private const val JPEG = "image/jpeg"
private const val WEBP = "image/webp"
private const val HEIC = "image/heic"
private const val ISO_MEDIA = "application/mp4"
private const val MP3 = "audio/mpeg"
private const val AAC = "audio/aac"
private const val WAV = "audio/wav"

/** [family] is what the bytes of such a file show. */
private class Format(val mediaType: String, val family: String, vararg val extensions: String)

private fun itself(mediaType: String, vararg extensions: String) = Format(mediaType, mediaType, *extensions)

private val FORMATS = listOf(
    itself(PDF, "pdf"), itself(DOCX, "docx"), itself(PPTX, "pptx"), itself(XLSX, "xlsx"), itself(HWPX, "hwpx"), itself(ZIP, "zip"),
    itself(PNG, "png"), itself(JPEG, "jpg", "jpeg"), itself(WEBP, "webp"), itself(HEIC, "heic", "heif"),
    itself(MP3, "mp3"), itself(AAC, "aac"), itself(WAV, "wav"), itself(ISO_MEDIA),
    itself(DOC, "doc"), itself(PPT, "ppt"), itself(XLS, "xls"), itself(HWP, "hwp"), itself(CFB),
    Format("video/mp4", ISO_MEDIA, "mp4"), Format("audio/mp4", ISO_MEDIA, "m4a"), Format("video/quicktime", ISO_MEDIA, "mov"),
    itself(TEXT, "txt", "text"), Format("text/markdown", TEXT, "md", "markdown"), Format("text/html", TEXT, "html", "htm"),
    Format("application/xhtml+xml", TEXT, "xhtml"), Format("text/csv", TEXT, "csv"), Format("text/tab-separated-values", TEXT, "tsv"),
    Format("application/x-subrip", TEXT, "srt"), Format("text/vtt", TEXT, "vtt"), Format("application/x-sami", TEXT, "smi"),
    Format("text/x-python", TEXT, "py"), Format("text/x-c", TEXT, "c", "h"), Format("text/x-c++", TEXT, "cpp", "cc", "hpp"),
    Format("text/x-java", TEXT, "java"), Format("text/javascript", TEXT, "js", "mjs"), Format("text/x-typescript", TEXT, "ts"),
    Format("application/json", TEXT, "json"), Format("application/xml", TEXT, "xml"), Format("application/yaml", TEXT, "yaml", "yml"),
    Format("application/x-ipynb+json", TEXT, "ipynb"),
)

private const val TEXT_SAMPLE_BYTES = 64 * 1024
private const val PDF_HEADER = "%PDF-"
private const val PDF_HEADER_WITHIN = 1024
private val HEIF_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1")

private fun familyOf(file: FileBytes): String {
    val sample = file.readWithin(0, TEXT_SAMPLE_BYTES)
    val isWhole = file.size <= sample.size
    byteOrderMarkOf(sample)?.let { mark ->
        // A mark comes before every signature: FF FE would otherwise read as an MP3 frame.
        val rest = sample.copyOfRange(mark.length, sample.size)
        return if (rest.startsWith(PDF_HEADER) && !mark.decodes(rest, isWhole)) PDF else TEXT
    }
    return when (val signature = signatureOf(sample)) {
        ZIP -> zipFamily(file)
        CFB -> compoundFamily(file)
        null -> when {
            isPlainText(sample, isWhole) -> TEXT
            sample.holds(PDF_HEADER, PDF_HEADER_WITHIN) -> PDF
            else -> UNKNOWN
        }
        else -> signature
    }
}

private fun signatureOf(head: ByteArray): String? = when {
    head.startsWith(PDF_HEADER) -> PDF
    head.startsWith("PK\u0003\u0004") || head.startsWith("PK\u0005\u0006") -> ZIP
    head.startsWith("\u00d0\u00cf\u0011\u00e0\u00a1\u00b1\u001a\u00e1") -> CFB
    head.startsWith("\u0089PNG\r\n\u001a\n") -> PNG
    head.startsWith("\u00ff\u00d8\u00ff") -> JPEG
    head.startsWith("RIFF") && head.startsWith("WEBP", at = 8) -> WEBP
    head.startsWith("RIFF") && head.startsWith("WAVE", at = 8) -> WAV
    head.startsWith("ftyp", at = 4) -> if (HEIF_BRANDS.any { head.startsWith(it, at = 8) }) HEIC else ISO_MEDIA
    // ADTS has twelve sync bits and layer 00, which no MPEG audio frame has.
    head.size > 1 && head.unsigned(0) == 0xFF && head.unsigned(1) and 0xF6 == 0xF0 -> AAC
    head.startsWith("ID3") || head.size > 1 && head.unsigned(0) == 0xFF && head.unsigned(1) and 0xE0 == 0xE0 -> MP3
    else -> null
}

private const val MIMETYPE = "mimetype"
private const val MIMETYPE_MAX_BYTES = 256
private val OOXML_PARTS = listOf("word/document.xml" to DOCX, "ppt/presentation.xml" to PPTX, "xl/workbook.xml" to XLSX)

private fun zipFamily(file: FileBytes): String {
    val archive = ZipNames.read(file)
    val mimetype = archive.last(MIMETYPE)
    if (mimetype != null && mimetype.size <= MIMETYPE_MAX_BYTES && archive.contentOf(mimetype)?.trim { it in " \t\n\r\u000b\u000c" } == HWPX) return HWPX
    if (archive.last("[Content_Types].xml") == null) return ZIP
    return OOXML_PARTS.firstOrNull { (part, _) -> archive.last(part) != null }?.second ?: ZIP
}

private val ENCRYPTED_ROOTS = listOf("EncryptedPackage", "\u0006DataSpaces")
private val COMPOUND_ROOTS = listOf("WordDocument" to DOC, "Workbook" to XLS, "Book" to XLS, "PowerPoint Document" to PPT, "FileHeader" to HWP)

private fun compoundFamily(file: FileBytes): String {
    val roots = CompoundFile(file).rootEntries()
    // The Hub folds the case of letters the two alphabets of English do not have too: to it "F\u0131leHeader" is no FileHeader.
    fun has(name: String) = roots.any { it.equals(name, ignoreCase = true) }
    if (ENCRYPTED_ROOTS.any(::has)) throw NotReadable("an encrypted Office document")
    return COMPOUND_ROOTS.firstOrNull { (name, _) -> has(name) }?.second ?: CFB
}

internal fun ByteArray.unsigned(at: Int): Int = this[at].toInt() and 0xFF

/** [text] is written one letter a byte. */
internal fun ByteArray.startsWith(text: String, at: Int = 0): Boolean =
    size >= at + text.length && text.indices.all { unsigned(at + it) == text[it].code }

/** Whether [text] stands whole in the first [within] bytes. */
private fun ByteArray.holds(text: String, within: Int): Boolean =
    (0..minOf(size, within) - text.length).any { startsWith(text, at = it) }
