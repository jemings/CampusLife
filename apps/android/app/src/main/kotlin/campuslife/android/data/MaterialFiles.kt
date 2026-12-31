package campuslife.android.data

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** The file a screen opens for a Blob (#76 decision 5): on the owner it is in [originals] or nowhere (D50). */
class MaterialFiles(private val originals: BlobFiles) {
    /** Where opening a Blob stands; the flow ends with [Ready], [Unavailable] or [Large]. */
    sealed interface Opened {
        /** The Blob is [file]. A purge may take it before it is read; a reader that finds it gone opens again. */
        data class Ready(val file: File) : Opened

        /** [bytes] of the Blob's [of] are here. */
        data class Progress(val bytes: Long, val of: Long) : Opened

        data class Unavailable(val reason: Reason) : Opened

        /** Over a metered network, [bytes] of the Blob were still to come, past the large size. */
        data class Large(val bytes: Long) : Opened
    }

    /** Why a Blob does not open. The owner gives [NOT_HERE], [DAMAGED] and [CLEARED]; the rest are of a device that fetches it. */
    enum class Reason {
        /** Nothing is paired to fetch from. */
        NOT_PAIRED,

        /** No answer. */
        OFFLINE,

        /** The Blob is not kept, as after a purge. */
        NOT_HERE,

        /** The token was refused. */
        UNAUTHORIZED,

        /** Another than the one paired answered. */
        OTHER_HUB,

        /** What was asked for is no Blob, or its bytes are not those of its sha256. */
        DAMAGED,

        /** The volume lacks room for the Blob. */
        NO_ROOM,

        /** The file went as it was read; opening again tells whether it is there. */
        CLEARED,
    }

    /** What came of asking for the overlay of a page's handwriting. */
    sealed interface Overlay {
        /** The overlay is [file], which may go before it is read as [Opened.Ready] tells. */
        data class Here(val file: File) : Overlay

        /** It is larger than a page's handwriting may be: none of it was kept. */
        data object TooMuch : Overlay

        data class Unavailable(val reason: Reason) : Overlay
    }

    /** Opens [sha256]. It is always here or not, so [large], the yes to fetch much over a metered network, changes nothing. */
    fun open(sha256: String, @Suppress("UNUSED_PARAMETER") large: Boolean = false): Flow<Opened> = flow {
        emit(
            when {
                !isSha256(sha256) -> Opened.Unavailable(Reason.DAMAGED)
                originals.has(sha256) -> Opened.Ready(originals.file(sha256))
                else -> Opened.Unavailable(Reason.NOT_HERE)
            },
        )
    }.flowOn(Dispatchers.IO)
}
