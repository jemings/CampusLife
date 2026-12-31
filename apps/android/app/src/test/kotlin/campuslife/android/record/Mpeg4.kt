package campuslife.android.record

import java.nio.ByteBuffer

/** A box of an MPEG-4 file with [parts] in it. */
internal fun box(type: String, vararg parts: ByteArray): ByteArray {
    val size = 8 + parts.sumOf { it.size }
    return ByteBuffer.allocate(size).putInt(size).put(type.toByteArray()).also { to -> parts.forEach(to::put) }.array()
}

/** A track of what its [handler] names: "soun" or "vide". */
internal fun track(handler: String): ByteArray =
    box("trak", box("tkhd", ByteArray(84)), box("mdia", box("mdhd", ByteArray(24)), box("hdlr", ByteArray(8) + handler.toByteArray() + ByteArray(13)), box("minf")))

/** A file as MediaRecorder finishes one: whose it is, room kept free, what was recorded, and at the end the tracks, one for each of [handlers]. */
internal fun mpeg4(vararg handlers: String, recorded: ByteArray = ByteArray(32) { it.toByte() }): ByteArray =
    unfinished(recorded).copyOf(MADE.size) + box("mdat", recorded) + box("moov", box("mvhd", ByteArray(100)), *handlers.map(::track).toTypedArray())

/** The same as the process that recorded it left it: the size of what was recorded is not written, and no track is. */
internal fun unfinished(recorded: ByteArray = ByteArray(32) { it.toByte() }): ByteArray = MADE + "????mdat".toByteArray() + recorded

private val MADE = box("ftyp", "mp42".toByteArray(), ByteArray(4), "isommp42".toByteArray()) + box("free", ByteArray(16))
