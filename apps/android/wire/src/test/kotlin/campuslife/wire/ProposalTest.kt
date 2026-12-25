package campuslife.wire

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.ZoneOffset
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.reflect.KClass
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProposalTest {
    private val fixtures = Paths.get(System.getProperty("campuslife.contract.fixtures"))

    private fun suggestion(path: Path): Suggestion = wireJson.decodeFromString(Suggestion.serializer(), path.readText())

    private fun suggestions(kind: String): List<Path> =
        Files.list(fixtures.resolve(kind).resolve("suggestion/suggestion")).use { paths -> paths.iterator().asSequence().sorted().toList() }

    private val proposalOf: Map<String, KClass<out Proposal>> = mapOf(
        "create_item" to Proposal.NewItem::class,
        "patch_item" to Proposal.ItemPatch::class,
        "add_relation" to Proposal.NewRelation::class,
        "carry_ink" to Proposal.InkCarry::class,
    )

    @Test
    fun `each valid and forward suggestion of a known action reads as its typed proposal`() {
        val read = (suggestions("valid") + suggestions("forward")).mapNotNull { path ->
            val suggestion = suggestion(path)
            proposalOf[suggestion.action.value]?.let { expected -> Triple(path.name, expected, suggestion.proposal()::class) }
        }

        assertTrue(read.size >= 10)
        read.forEach { (name, expected, actual) -> assertEquals(name, expected, actual) }
    }

    /** The Hub sends an action only once the apps that know it are out: one it accepts is not to be dismissed alone here. */
    @Test
    fun `each action the contract knows can be accepted`() {
        suggestions("valid").forEach { path -> assertTrue(path.name, suggestion(path).acceptable()) }
    }

    @Test
    fun `an action this build does not know reads as Unknown and keeps what was proposed`() {
        val suggestion = suggestion(fixtures.resolve("forward/suggestion/suggestion/action_unknown.json"))

        assertEquals(Proposal.Unknown(SuggestionAction("merge_items"), suggestion.proposed), suggestion.proposal())
    }

    /** One card more that is only dismissed, and not an Inbox that does not open. */
    @Test
    fun `a proposal of a known action that does not read is Unknown and only dismissed`() {
        val carry = suggestion(fixtures.resolve("valid/suggestion/suggestion/carry_ink.json"))
        val broken = listOf(
            carry.copy(proposed = JsonObject(carry.proposed - "to")),
            carry.copy(proposed = JsonObject(carry.proposed + ("from" to JsonPrimitive(7)))),
            carry.copy(proposed = JsonObject(carry.proposed + ("from" to JsonNull))),
        ) + listOf("create_item", "patch_item", "add_relation").map {
            carry.copy(action = SuggestionAction(it), proposed = JsonObject(mapOf("kind" to JsonPrimitive("synthetic"))))
        }

        broken.forEach {
            assertEquals(Proposal.Unknown(it.action, it.proposed), it.proposal())
            assertFalse(it.acceptable())
            assertNull(AcceptForm.of(it, ZoneOffset.UTC))
        }
    }

    @Test
    fun `a carry reads both PDFs and has nothing to change`() {
        val carry = suggestion(fixtures.resolve("valid/suggestion/suggestion/carry_ink.json"))
        val (from, to) = listOf("from", "to").map { carry.proposed.getValue(it).jsonPrimitive.content }

        assertNotEquals(from, to)
        assertEquals(Proposal.InkCarry(from, to), carry.proposal())
        assertEquals(carry.proposed, carry.proposal().toJson())
        assertEquals(emptyList<Cell>(), AcceptForm.of(carry, ZoneOffset.UTC)!!.cells)
    }

    @Test
    fun `a patch proposal reads its item and set keys, a create its kind`() {
        val patch = suggestion(fixtures.resolve("valid/suggestion/suggestion/patch_due_date.json")).proposal()
        val create = suggestion(fixtures.resolve("valid/suggestion/suggestion/create_assignment.json")).proposal()

        assertEquals("16fd2706-8baf-433b-82eb-8c7fada847da", (patch as Proposal.ItemPatch).id)
        assertEquals(setOf("due_at"), patch.set.keys)
        assertEquals(JsonPrimitive("2026-03-23T14:59:00.000Z"), patch.set.getValue("due_at").to)
        assertEquals(ItemKind.ASSIGNMENT, (create as Proposal.NewItem).item.kind)
    }
}
