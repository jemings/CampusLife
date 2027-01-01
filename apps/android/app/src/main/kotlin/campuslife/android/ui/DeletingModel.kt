package campuslife.android.ui

import campuslife.android.data.Deleting
import campuslife.android.lectures.Thing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The one question before an original is deleted for good (D53), whichever screen it is asked on: the screens name the original,
 * and what goes is what [deleting] answers and the user then says yes to. [deleted] follows a deletion.
 */
class DeletingModel(private val deleting: Deleting, scope: CoroutineScope, private val deleted: () -> Unit = {}) {
    /** Asked about [thing], called [name] where it was pressed: of the Items made of it those of [together] go too. */
    data class Asked(
        val thing: Thing,
        val name: String,
        val plan: Deleting.Plan,
        val together: Set<String>,
        /** The user said yes, and what goes had changed since they were asked. */
        val again: Boolean = false,
    )

    enum class Why { UNFINISHED, GONE, FILES_LEFT, FAILED }

    /** [name] is null once the thing is gone, as it may be its words; [isCapture] when it was a Capture with all that is in it. */
    data class Told(val why: Why, val name: String?, val isCapture: Boolean = false)

    data class State(val asked: Asked? = null, val told: Told? = null)

    private val now = MutableStateFlow(State())
    private val inOrder = InOrder(scope)

    val state: StateFlow<State> = now.asStateFlow()

    fun ask(thing: Thing, name: String) {
        now.value = State()
        work(thing, name) { show(thing, name, deleting.plan(thing)) }
    }

    /** Whether the Item [id] goes with the original or stays. */
    fun choose(id: String, goes: Boolean) = now.update { state ->
        state.copy(asked = state.asked?.let { it.copy(together = if (goes) it.together + id else it.together - id) })
    }

    fun close() = now.update { it.copy(asked = null) }

    /** The user said yes to what is asked. */
    fun confirm() {
        val asked = now.value.asked ?: return
        close()
        work(asked.thing, asked.name) {
            when (val outcome = deleting.delete(asked.thing, asked.plan, asked.together)) {
                is Deleting.Outcome.Changed -> show(asked.thing, asked.name, outcome.answer, asked)
                is Deleting.Outcome.Deleted -> {
                    if (outcome.filesLeft) tell(Why.FILES_LEFT, asked.thing, name = null)
                    deleted()
                }
            }
        }
    }

    fun dismissTold() = now.update { it.copy(told = null) }

    /**
     * Shows [answer]. Chosen beforehand are the Items that may say what the original says, as what goes unasked cannot be brought
     * back; of those the user was asked about [before], what they chose.
     */
    private fun show(thing: Thing, name: String, answer: Deleting.Answer, before: Asked? = null) = when (answer) {
        Deleting.Answer.Unfinished -> tell(Why.UNFINISHED, thing, name)
        Deleting.Answer.Gone -> tell(Why.GONE, thing, name = null)
        is Deleting.Answer.Ask -> {
            val asked = before?.plan?.made.orEmpty().mapTo(HashSet()) { it.id }
            val together = answer.plan.made.filter { if (it.id in asked) it.id in before!!.together else it.mayHoldIt }.mapTo(HashSet()) { it.id }
            now.update { it.copy(asked = Asked(thing, name, answer.plan, together, again = before != null)) }
        }
    }

    private fun tell(why: Why, thing: Thing, name: String?) = now.update { it.copy(told = Told(why, name, isCapture = thing is Thing.Words)) }

    private fun work(thing: Thing, name: String, step: () -> Unit) = inOrder.add { if (written(step) != Written.STORED) tell(Why.FAILED, thing, name) }
}
