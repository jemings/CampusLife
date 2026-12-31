package campuslife.owner

import campuslife.wire.textHash
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a Mutation says, once the contract took it: the one check it gets. Its members are there and fit their schemas, so
 * the rules below ask only what the owner's rows can answer. The JSON the owner stores (data, a capture, a value) stays
 * JSON, as a member this version does not know is kept.
 */
internal sealed interface CheckedMutation {
    /** The contract refused it. */
    data class Refused(val reason: Reason) : CheckedMutation

    data class Commit(val capture: CommittedCapture) : CheckedMutation

    data class Create(val ref: Ref, val data: JsonObject) : CheckedMutation

    data class Patch(val ref: Ref, val set: ChangeSet) : CheckedMutation

    data class Delete(val ref: Ref) : CheckedMutation

    data class Restore(val ref: Ref) : CheckedMutation

    /** [set] is null when the user kept what is there. */
    data class Resolve(val record: Ref, val entity: Entity, val set: ChangeSet?) : CheckedMutation
}

/** capture/commit: [json] is the whole of it. */
internal class CommittedCapture(val json: JsonObject) {
    val ref = Ref(Entity.CAPTURE, json.getValue("id").text)
    val attachments: List<JsonObject> = (json.getValue("attachments") as JsonArray).map { it as JsonObject }
    val links: List<JsonObject> = (json.getValue("links") as JsonArray).map { it as JsonObject }

    /** The feed's capture/capture: what is committed with the Capture and is no column of it stays out. */
    fun row(device: String): JsonObject = JsonObject(json - "links" - "attachments" + ("device_id" to JsonPrimitive(device)))
}

/** The set of a patch: what each key was seen as, and what it is to be. [json] is it as it was sent. */
internal class ChangeSet(val json: JsonObject) {
    val changes: Map<String, Change> = json.mapValues { (_, change) -> Change(change as JsonObject) }

    /** Of these keys alone, in the order they were sent, as a ConflictRecord keeps them. */
    fun only(keys: Collection<String>): JsonObject = JsonObject(json.filterKeys { it in keys })
}

internal class Change(private val json: JsonObject) {
    /** What the key is to be; null removes it (A3). */
    val to: JsonElement? get() = json.getValue("to").takeUnless { it is JsonNull }

    /** Whether the user saw [current]: the value itself, or the text_hash of a long text (E7). */
    fun saw(current: JsonElement?): Boolean = if (isOfText) {
        sameValue(json.getValue("from_hash"), current?.let { JsonPrimitive(textHash(it.text)) })
    } else {
        sameValue(json.getValue("from"), current)
    }

    /** A long text arrives with line feeds alone, so that its hash is that of what is stored. */
    val isCanonical: Boolean get() = !isOfText || !hasCarriageReturn(to)

    private val isOfText: Boolean get() = "from_hash" in json
}

internal fun hasCarriageReturn(text: JsonElement?): Boolean = text.textOrNull()?.contains('\r') == true

private const val MUTATION = "mutation/mutation"

internal fun checked(mutation: JsonObject): CheckedMutation {
    val violations = Contract.violations(MUTATION, mutation)
    if (violations.isNotEmpty()) return CheckedMutation.Refused(reasonFor(violations))
    fun ref() = Ref(Entity.ofWire(mutation.getValue("entity").text)!!, mutation.getValue("id").text)
    return when (val op = mutation.getValue("op").text) {
        "capture.commit" -> CheckedMutation.Commit(CommittedCapture(mutation.getValue("capture") as JsonObject))
        "create" -> CheckedMutation.Create(ref(), mutation.getValue("data") as JsonObject)
        "patch" -> CheckedMutation.Patch(ref(), ChangeSet(mutation.getValue("set") as JsonObject))
        "delete" -> CheckedMutation.Delete(ref())
        "restore" -> CheckedMutation.Restore(ref())
        "conflict.resolve" -> CheckedMutation.Resolve(
            record = Ref(Entity.CONFLICT_RECORD, mutation.getValue("conflict_record_id").text),
            entity = Entity.ofWire(mutation.getValue("entity").text)!!,
            set = (mutation["set"] as? JsonObject)?.let(::ChangeSet),
        )
        else -> throw UnsupportedOp(op)
    }
}

/** The first of schema, owner and not_canonical that a violation maps to. */
private fun reasonFor(violations: Set<Violation>): Reason = when {
    violations.any { !(it.isRule && it.code in setOf("owner", "nfc")) } -> Reason.SCHEMA
    violations.any { it.code == "owner" } -> Reason.OWNER
    else -> Reason.NOT_CANONICAL
}

/**
 * Whether an Item is still one a client could create: only the fields its kind has, those it needs, and dates that agree. A
 * patch says one key at a time, so the contract alone cannot see this.
 */
internal fun couldBeCreated(item: JsonObject, mutationId: String): Boolean {
    val create = mapOf(
        "mutation_id" to JsonPrimitive(mutationId), "op" to JsonPrimitive("create"), "entity" to JsonPrimitive(Entity.ITEM.wire),
        "id" to item.getValue("id"), "data" to JsonObject(item.filterKeys { it in ITEM_COLUMNS }),
    )
    return Contract.violations(MUTATION, JsonObject(create)).isEmpty()
}

/** The columns of an Item a client writes. */
private val ITEM_COLUMNS: Set<String> by lazy { mutationSchema("item_data").getValue("properties").let { (it as JsonObject).keys } }

/** The kinds whose fields the contract says; an Item of another cannot be judged, so none is created. */
internal val ITEM_KINDS: Set<String> by lazy { mutationSchema("closed_fields").keys }

/** The long texts of an Item, which a patch names by their hash. */
internal val ITEM_TEXTS: Set<String> by lazy {
    (Contract.file("item/item.json")["properties"] as JsonObject).filterValues { (it as JsonObject)["x-text"] != null }.keys
}

private fun mutationSchema(name: String): JsonObject = Contract.resolve("#/\$defs/$name", "$MUTATION.json").members!!
