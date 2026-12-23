package campuslife.wire

import kotlinx.serialization.json.JsonObject

object NoteCards {
    fun dataOf(block: JsonObject, artifactId: String, courseId: String?): ItemData? = null

    fun madeOf(blocks: List<JsonObject>, artifactId: String, cards: List<JsonObject>): Set<String> = emptySet()
}
