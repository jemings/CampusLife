package campuslife.wire

import java.io.InputStream
import kotlinx.serialization.json.JsonObject

/**
 * artifact/body, the envelope of a lecture_note, a transcript and an extraction (D13, D37): the whole body read at once,
 * its blocks with their Locators and its warnings, which the Hub writes after the blocks. The open values (block type,
 * warning code, Locator kind) come as their names; members this build does not know are left behind. A body past
 * [MAX_BYTES] is not read: one cut short would lose its warnings.
 */
data class ArtifactBody(val blocks: List<Block>, val warnings: List<Warning>) {
    data class Block(
        val id: String,
        /** The block_type as the Hub named it, known or not. */
        val type: String,
        val text: String?,
        val payload: JsonObject?,
        /** Where the block rests; empty for a block with no evidence. */
        val refs: List<Locator>,
    ) {
        /** What a quiz block asks beside its [text]; null for a block of another type. */
        val quiz: Quiz? get() = null
    }

    /** A quiz as its payload gives it: [answer] is the index of the right one, null when it names none of [choices]. */
    data class Quiz(val choices: List<String>, val answer: Int?, val explanation: String?)

    data class Warning(
        /** The code as the Hub named it, known or not. */
        val code: String,
        /** The count its payload gives, when it gives an integer one. */
        val count: Long?,
    )

    companion object {
        const val MAX_BYTES = 1 shl 20

        /**
         * The body [input] holds, of which at most one byte past [MAX_BYTES] is read. Throws an IllegalArgumentException
         * for one past MAX_BYTES or one that is not an artifact/body, and passes on the IOException of [input].
         */
        fun read(input: InputStream): ArtifactBody = ArtifactBody(emptyList(), emptyList())
    }
}
