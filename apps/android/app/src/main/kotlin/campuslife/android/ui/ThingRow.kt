package campuslife.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import campuslife.android.R
import campuslife.android.data.EntityRef
import campuslife.android.data.MaterialShelf
import campuslife.android.data.beginningOf
import campuslife.android.data.shownName
import campuslife.android.lectures.Citable
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.OpensAs
import campuslife.android.lectures.Thing
import campuslife.android.lectures.holds
import campuslife.android.lectures.isSharedText
import campuslife.android.ui.MaterialsModel.Session
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.MutableEntity

/** What a list does with what it shows; [binding] is null in one that binds nothing to a lecture. */
class OnThing(val open: (Thing) -> Unit, val save: (MaterialShelf.Entry) -> Unit, val binding: BindingModel? = null)

/** [OnThing] of a list whose things open beside it. */
internal fun EvidenceActions.onThing(binding: BindingModel? = null) = OnThing(
    open = { thing ->
        when (thing) {
            is Thing.File -> view(thing.entry)
            is Thing.Photo -> see(thing.photo)
            is Thing.Sound -> listen(thing.recording)
            is Thing.Words -> Unit
        }
    },
    save = { export(it) },
    binding = binding,
)

/** What [thing] is called: a file by its name, and what has none by what it is and when it was taken in. */
@Composable
internal fun titleOf(thing: Thing): String = when (thing) {
    is Thing.File -> thing.entry.attachment.shownName
        ?: if (thing.entry.isSharedText) stringResource(R.string.things_text, takenAt(thing.at)) else stringResource(R.string.materials_unnamed)
    is Thing.Photo -> stringResource(R.string.lectures_photo, takenAt(thing.at))
    is Thing.Sound -> stringResource(R.string.lectures_recording, takenAt(thing.at))
    is Thing.Words -> stringResource(R.string.things_text, takenAt(thing.at))
}

/** What each of [things], those of one Capture, is called there, by its id, and no two the same: of one name each has a number after it that makes a name none has. */
@Composable
internal fun titlesOf(things: List<Thing>): Map<String, String> {
    val titles = things.map { it.id to titleOf(it) }
    val times = titles.groupingBy { it.second }.eachCount()
    val taken = times.keys.toHashSet()
    val last = HashMap<String, Int>()
    return titles.associate { (id, title) ->
        if (times.getValue(title) == 1) return@associate id to title
        var name: String
        do {
            val number = last.getOrDefault(title, 0) + 1
            last[title] = number
            name = stringResource(R.string.things_same, title, number)
        } while (!taken.add(name))
        id to name
    }
}

/** Every original of these rows. */
internal val Citable.originals: List<Thing> get() = files.map(Thing::File) + photos.map(Thing::Photo) + recordings.map(Thing::Sound)

/** What [original], one of these rows, is called beside the others of its Capture. */
@Composable
internal fun Citable.nameOf(original: Thing): String = titlesOf(originals.filter { it.capture == original.capture }).getValue(original.id)

/**
 * [thing] in a list, with what can be done with it there. The one [open] shows as selected, and while an original is being saved
 * nothing takes its place. [of] are the lectures it is of, which it says when it [tells], and [name] what it is called there.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ThingRow(
    thing: Thing,
    on: OnThing,
    open: Session?,
    modifier: Modifier = Modifier,
    of: List<Lecture> = emptyList(),
    tells: Boolean = false,
    name: String = titleOf(thing),
) {
    val free = open?.exporting != true
    val shown = if (open != null && thing.isOpen(open.subject.key)) {
        Modifier.background(MaterialTheme.colorScheme.secondaryContainer).semantics { selected = true }
    } else {
        Modifier
    }
    Column(modifier.fillMaxWidth().then(shown), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.bodyLarge)
        if (thing is Thing.Words) Text(remember(thing) { beginningOf(thing.text, TOLD) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (thing is Thing.File && thing.opens == null) {
            Text(stringResource(if (thing.entry.attachment.detectedMime in UNKNOWN) R.string.materials_unknown else R.string.materials_unsupported))
        }
        if (tells && of.isNotEmpty()) Text(stringResource(R.string.bind_of, of.joinToString { it.title }), style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OpensHere(thing, name, free, on.open)
            if (thing is Thing.File) {
                val save = stringResource(R.string.materials_save_named, name)
                OutlinedButton({ on.save(thing.entry) }, Modifier.semantics { contentDescription = save }, free) { Text(stringResource(R.string.materials_save)) }
            }
            // The one open keeps the name it was opened under until it is closed.
            if (thing is Thing.File) Renames(name, EntityRef(MutableEntity.ATTACHMENT, thing.entry.attachment.id), free && open?.let { thing.isOpen(it.subject.key) } != true)
            // A tie of their whole Capture would hold its files too: those are bound each by itself.
            if (on.binding != null && !(thing is Thing.Words && thing.hasFiles)) BindsThing(thing, name, of, on.binding)
            DeletesThing(thing, name, free)
        }
    }
}

/** The button that opens [thing], which the list calls [name], here or else in another app. */
@Composable
internal fun OpensHere(thing: Thing, name: String, enabled: Boolean, onOpen: (Thing) -> Unit) {
    if (thing.opens != null) OpensThing(thing, name, enabled, onOpen) else if (thing is Thing.File) OpensElsewhere(Original.of(thing.entry), enabled, name)
}

/** The button that opens [thing]; words, which are in no file, show over the screen. */
@Composable
private fun OpensThing(thing: Thing, name: String, enabled: Boolean, onOpen: (Thing) -> Unit) {
    val (label, named) = when (thing.opens) {
        OpensAs.SOUND -> R.string.lectures_listen to R.string.lectures_listen_named
        else -> R.string.materials_open to R.string.materials_open_named
    }
    val description = stringResource(named, name)
    var reading by rememberSaveable(thing.id) { mutableStateOf(false) }
    Button({ if (thing is Thing.Words) reading = true else onOpen(thing) }, Modifier.semantics { contentDescription = description }, enabled) {
        Text(stringResource(label))
    }
    if (reading && thing is Thing.Words) WholeText(thing.text) { reading = false }
}

/** Whether it is what is open under [key] ([Subject.key]). */
internal fun Thing.isOpen(key: String): Boolean {
    val blob = Subject.Cited.blobOf(key)
    return when (this) {
        is Thing.File -> entry.attachment.id == key || entry.attachment.blobSha256 == blob
        is Thing.Photo -> photo.blob == blob
        is Thing.Sound -> blob != null && recording.holds(blob)
        is Thing.Words -> false
    }
}

/** The detected_mime of a file whose bytes show nothing known: a damaged one has none. */
private val UNKNOWN = setOf(null, "application/octet-stream")

/** The characters of a text a row reads, of which it shows two lines. */
private const val TOLD = 200
