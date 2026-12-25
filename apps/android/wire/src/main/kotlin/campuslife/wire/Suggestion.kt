package campuslife.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * suggestion/suggestion: a proposal the Hub made from an Artifact (D10), decided by suggestion.accept or
 * suggestion.dismiss. The Hub writes every member. proposed and evidence stay as the Hub sent them, so a cache keeps
 * members a newer Hub adds; [proposal] and [locators] read them.
 */
@Serializable
data class Suggestion(
    val id: String,
    @SerialName("source_artifact_id") val sourceArtifactId: String,
    val action: SuggestionAction,
    val proposed: JsonObject,
    val evidence: List<JsonObject>,
    val fingerprint: String,
    val state: SuggestionState,
    /** Other open Suggestions that contradict this one; the user decides each (#64 decision 4). */
    @SerialName("conflicts_with") val conflictsWith: List<String>? = null,
    /** The Item accepting a create_item made (#9). */
    @SerialName("created_item_id") val createdItemId: String? = null,
) {
    fun proposal(): Proposal = Proposal.read(action, proposed)

    fun locators(): List<Locator> = evidence.map(Locator::read)

    /** Whether this build can accept it: of a known action, with evidence it can show. Otherwise it is only dismissed. */
    fun acceptable(): Boolean = proposal() !is Proposal.Unknown && locators().none { it is Locator.Unknown }
}

/** The user's decision as the Hub recorded it. */
@Serializable
enum class SuggestionState {
    @SerialName("open") OPEN,
    @SerialName("accepted") ACCEPTED,
    @SerialName("dismissed") DISMISSED,
    @SerialName("superseded") SUPERSEDED,
}

/** What accepting a Suggestion does, read for its action; an action this build does not know is [Unknown]. */
sealed interface Proposal {
    /** create_item: the Item accepting creates. The Hub picks its id and writes it to created_item_id. */
    data class NewItem(val item: ItemData) : Proposal

    /** patch_item: a compare-and-set patch of an existing Item (D18); its set keys are the contract's columns. */
    data class ItemPatch(val id: String, val set: Map<String, SetEntry>) : Proposal

    /** add_relation: the Relation accepting creates. */
    data class NewRelation(val relation: Relation) : Proposal

    /** carry_ink: the Hub copies the handwriting drawn on the PDF Blob [from] to the same pages of the PDF Blob [to] (#17). */
    data class InkCarry(val from: String, val to: String) : Proposal

    /** Shown, and decided only by dismissing it. */
    data class Unknown(val action: SuggestionAction, val json: JsonObject) : Proposal

    fun toJson(): JsonObject = when (this) {
        is NewItem -> wireJson.encodeToJsonElement(ItemData.serializer(), item).jsonObject
        is ItemPatch -> JsonObject(
            mapOf(
                "entity" to JsonPrimitive(ITEM_ENTITY),
                "id" to JsonPrimitive(id),
                "set" to wireJson.encodeToJsonElement(patchSet, set),
            ),
        )
        is NewRelation -> wireJson.encodeToJsonElement(Relation.serializer(), relation).jsonObject
        is InkCarry -> JsonObject(mapOf("from" to JsonPrimitive(from), "to" to JsonPrimitive(to)))
        is Unknown -> json
    }

    companion object {
        /** [Unknown] too for a known action whose members do not read, so that one row does not close the Inbox. */
        fun read(action: SuggestionAction, proposed: JsonObject): Proposal = try {
            known(action, proposed)
        } catch (_: IllegalArgumentException) {
            null
        } ?: Unknown(action, proposed)

        /** Null, or an IllegalArgumentException as each decoder throws, for one that does not read. */
        private fun known(action: SuggestionAction, proposed: JsonObject): Proposal? = when (action) {
            SuggestionAction.CREATE_ITEM -> NewItem(wireJson.decodeFromJsonElement(ItemData.serializer(), proposed))
            SuggestionAction.PATCH_ITEM -> {
                val set = proposed["set"]?.let { wireJson.decodeFromJsonElement(patchSet, it) }
                text(proposed["id"])?.let { id -> set?.let { ItemPatch(id, it) } }
            }
            SuggestionAction.ADD_RELATION -> NewRelation(wireJson.decodeFromJsonElement(Relation.serializer(), proposed))
            SuggestionAction.CARRY_INK -> text(proposed["from"])?.let { from -> text(proposed["to"])?.let { to -> InkCarry(from, to) } }
            else -> null
        }

        private fun text(member: JsonElement?): String? = (member as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

private const val ITEM_ENTITY = "item"

private val patchSet = MapSerializer(String.serializer(), SetEntry.serializer())
