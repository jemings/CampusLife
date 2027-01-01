package campuslife.android.ui

import android.os.Bundle
import campuslife.android.data.EntityRef
import campuslife.android.data.UserData
import campuslife.android.data.isTooLong
import campuslife.android.data.nfc
import campuslife.wire.MutableEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * The one question that names a lecture or a file (D55), on whichever screen it is asked. A file's name is the `title` of its
 * Attachment, which is shown in place of the name it came with; that stays, as does the file. The writes go in [scope].
 */
class RenamingModel(private val data: UserData, scope: CoroutineScope) {
    /** [typed] is the name without the [ending] of a file, which stays as it came; [received] is what the file was called then. */
    data class Asked(
        val of: EntityRef,
        val typed: String,
        val drawn: UserData.Drawn,
        val ending: String = "",
        val received: String? = null,
        /** The last save was not stored. */
        val failed: Boolean = false,
    ) {
        /** What is saved: null for a file called as it came. */
        internal val name: String?
            get() {
                val typed = typed.trim()
                val bare = if (ending.isNotEmpty() && typed.endsWith(ending, ignoreCase = true)) typed.dropLast(ending.length).trim() else typed
                return (bare + ending).takeIf { bare.isNotEmpty() && nfc(it) != received }
            }

        /** One emptied is called as it came, and what came with no name has to have one typed. */
        val isSavable: Boolean get() = (name ?: received) != null && !isTooLong(typed)
    }

    private val now = MutableStateFlow<Asked?>(null)
    private val inOrder = InOrder(scope)

    /** What is being named; null while nothing is. */
    val asked: StateFlow<Asked?> = now.asStateFlow()

    fun lecture(id: String) = ask(EntityRef(MutableEntity.ITEM, id))

    fun file(id: String) = ask(EntityRef(MutableEntity.ATTACHMENT, id))

    fun type(text: String) = now.update { it?.copy(typed = text, failed = false) }

    fun close() {
        now.value = null
    }

    /** Closes the name of what is not here any more: it is of what was deleted for good. */
    fun forgetGone() = inOrder.add {
        val asked = now.value ?: return@add
        if (data.drawn(asked.of, setOf(TITLE)) == null) now.update { if (it?.of == asked.of) null else it }
    }

    fun save() {
        val asked = now.value?.takeIf { it.isSavable } ?: return
        inOrder.add {
            val stored = written { data.patch(asked.of, asked.drawn) { mapOf(TITLE to (asked.name?.let(::JsonPrimitive) ?: JsonNull)) } } == Written.STORED
            now.update { if (it != asked) it else if (stored) null else it.copy(failed = true) }
        }
    }

    /** What is half typed, for a process the system kills to leave behind ([restore]); null for nothing, or for more than the system keeps. */
    fun saved(): Bundle? = now.value?.takeIf { it.typed.length <= SAVED_CHARS }?.let { asked ->
        Bundle().apply {
            putString(ENTITY, asked.of.entity.name)
            putString(ID, asked.of.id)
            putString(TYPED, asked.typed)
        }
    }

    fun restore(saved: Bundle) {
        val entity = MutableEntity.entries.find { it.name == saved.getString(ENTITY) } ?: return
        ask(EntityRef(entity, saved.getString(ID) ?: return), saved.getString(TYPED))
    }

    private fun ask(of: EntityRef, typed: String? = null) = inOrder.add {
        val row = data.drawn(of, setOf(TITLE, RECEIVED)) ?: return@add
        val received = textOf(row, RECEIVED)
        val ending = received?.let(::endingOf).orEmpty()
        val shown = textOf(row, TITLE) ?: received.orEmpty()
        now.value = Asked(of, typed ?: shown.removeSuffix(ending), row.copy(values = row.values - RECEIVED), ending, received)
    }

    private fun textOf(row: UserData.Drawn, key: String): String? = (row.values.getValue(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The dot and what is after it, as of a file's type ([ENDING]); none where a dot is a part of the name, as in "3. 트리". */
    private fun endingOf(name: String): String = ENDING.find(name)?.value.orEmpty()

    private companion object {
        val ENDING = Regex("(?<=.)\\.[A-Za-z0-9]{1,8}$")
        const val TITLE = "title"
        const val RECEIVED = "original_filename"
        const val SAVED_CHARS = 10_000
        const val ENTITY = "entity"
        const val ID = "id"
        const val TYPED = "typed"
    }
}
