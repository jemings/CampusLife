package campuslife.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import campuslife.android.R
import campuslife.android.campus.Campus
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.MaterialShelf
import campuslife.android.record.Recordings
import campuslife.wire.Material
import campuslife.wire.OriginType
import java.io.File
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** The camera seam: a viewfinder in the [Modifier] whose second argument closes it. */
typealias CameraView = @Composable (Modifier, () -> Unit) -> Unit

/**
 * Photos taken in the app (D15), files picked in the system file picker (decision 14), and "Hub의 자료" (#76 decision
 * 2), with an open material beside them or in their place. The camera, when the user asked for it here or in the recording
 * tab, shows over all of it, an open material too, and Back closes it. The permission is asked once per wish, also across a
 * recreation while the system's dialog is up, and a refusal is said over whatever shows. [onPair] and [onSettings] go to
 * the tabs an open asks for. [camera] stands in for CameraX in tests.
 */
@Composable
fun CaptureScreen(
    layout: AppLayout,
    model: CaptureModel,
    materials: MaterialsModel,
    timetable: Campus.Timetable,
    onPair: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewer: MaterialViewer = PlatformViewer,
    camera: CameraView? = null,
) {
    val context = LocalContext.current
    val recording by model.recording.collectAsState()
    val lastKept by model.lastKept.collectAsState()
    val recent by model.recent.collectAsState()
    val shelf by materials.entries.collectAsStateWithLifecycle()
    val session by materials.session.collectAsStateWithLifecycle()
    val wanted by model.camera.collectAsState()
    var allowed by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var refused by rememberSaveable { mutableStateOf(false) }
    var asking by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        asking = false
        allowed = granted
        refused = !granted
        if (!granted) model.closeCamera()
    }
    LaunchedEffect(wanted, allowed, asking) {
        if (wanted && !allowed && !asking) {
            asking = true
            ask.launch(Manifest.permission.CAMERA)
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), model::import)
    MaterialExport(materials, session)
    if (wanted && allowed) {
        BackHandler(onBack = model::closeCamera)
        Column(modifier.besideHinge(layout.hinge).fillMaxSize()) {
            if (recording is Recordings.State.Recording) Text(stringResource(R.string.capture_recording_photo), Modifier.padding(8.dp))
            val shown = Modifier.weight(1f).fillMaxWidth()
            if (camera != null) camera(shown, model::closeCamera) else PhotoCamera(model, shown, model::closeCamera)
        }
        return
    }
    // Kept here, as one pane has the lists go while a material is open.
    val lists = rememberScrollState()
    val captured = rememberLazyListState()
    val shelved = rememberLazyListState()
    val open = session
    Panes(
        layout,
        detailOpen = open != null,
        modifier,
        detailTitle = open?.let { it.subject.name ?: stringResource(R.string.materials_unnamed) },
        list = {
            ListsUnder(
                lists,
                above = {
                    if (recording is Recordings.State.Recording) Text(stringResource(R.string.capture_recording_photo))
                    Button(onClick = model::openCamera) { Text(stringResource(R.string.capture_photo)) }
                    if (refused) Text(stringResource(R.string.capture_camera_needed))
                    OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.capture_import)) }
                    when (lastKept) {
                        true -> Text(stringResource(R.string.capture_kept))
                        false -> Text(stringResource(R.string.capture_failed))
                        null -> Unit
                    }
                },
                first = { place ->
                    val live = recording as? Recordings.State.Recording
                    Text(stringResource(R.string.capture_recent), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                    CaptureList(recent, shelf, materials::view, place, captured, session?.exporting != true) { id ->
                        if (live != null && live.captureId == id) recordingLine(live, timetable) else stringResource(R.string.capture_open)
                    }
                },
                second = { place ->
                    Text(stringResource(R.string.materials_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                    MaterialList(shelf, materials::view, { materials.export(it) }, place, shelved, open)
                },
            )
        },
        detail = {
            if (open == null) {
                Text(stringResource(R.string.capture_none_open), Modifier.padding(16.dp))
            } else {
                Column(Modifier.fillMaxSize()) {
                    if (refused && !layout.twoPanes) {
                        Text(stringResource(R.string.capture_camera_needed), Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                    val removed by materials.removed.collectAsStateWithLifecycle()
                    MaterialOpen(open, materials, onPair, onSettings, Modifier.weight(1f).fillMaxWidth(), viewer, removed)
                }
            }
        },
    )
}

/** The least a list of [ListsUnder] is given, its heading in it: a row or two at a font scale of 2. */
private val LEAST_LIST = 200.dp

/**
 * Two lists that share what [above] leaves of the pane, each at least [LEAST_LIST] high: a pane too low for both scrolls to
 * them, as [scroll] says. Each gives its rows the place it is told.
 */
@Composable
private fun ListsUnder(
    scroll: ScrollState,
    above: @Composable ColumnScope.() -> Unit,
    first: @Composable ColumnScope.(Modifier) -> Unit,
    second: @Composable ColumnScope.(Modifier) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val room = constraints.maxHeight
    val spaced = Arrangement.spacedBy(8.dp)
    Layout(
        content = {
            Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp), verticalArrangement = spaced, content = above)
            val below = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp)
            Column(below, verticalArrangement = spaced) { first(Modifier.weight(1f).fillMaxWidth()) }
            Column(below, verticalArrangement = spaced) { second(Modifier.weight(1f).fillMaxWidth()) }
        },
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
    ) { (top, one, other), limits ->
        val placed = top.measure(limits.copy(minHeight = 0))
        val share = ((room - placed.height) / 2).coerceAtLeast(LEAST_LIST.roundToPx())
        val lists = listOf(one, other).map { it.measure(Constraints.fixed(limits.maxWidth, share)) }
        layout(limits.maxWidth, placed.height + 2 * share) {
            placed.place(0, 0)
            lists.forEachIndexed { at, list -> list.place(0, placed.height + at * share) }
        }
    }
}

/** The back camera with a shutter: the shot's time is taken as the shutter is pressed, the JPEG kept once written. */
@Composable
private fun PhotoCamera(model: CaptureModel, modifier: Modifier, onClose: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }
    val capture = remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build() }
    DisposableEffect(owner) {
        val preview = Preview.Builder().build().apply { setSurfaceProvider { request = it } }
        val provider = ProcessCameraProvider.getInstance(context)
        var bound = true
        provider.addListener(
            {
                try {
                    if (bound) provider.get().bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                } catch (_: IllegalArgumentException) {
                    // No back camera: nothing to take a photo with.
                    model.photoFailed()
                }
            },
            context.mainExecutor,
        )
        onDispose {
            bound = false
            if (provider.isDone) provider.get().unbind(preview, capture)
        }
    }
    Box(modifier) {
        request?.let { CameraXViewfinder(surfaceRequest = it, modifier = Modifier.fillMaxSize()) }
        Row(
            Modifier.align(Alignment.BottomCenter).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Button(
                onClick = {
                    val shot = model.shutter()
                    val file = File(context.cacheDir, "photo-${UUID.randomUUID()}.jpg")
                    capture.takePicture(
                        ImageCapture.OutputFileOptions.Builder(file).build(),
                        context.mainExecutor,
                        object : ImageCapture.OnImageSavedCallback {
                            override fun onImageSaved(output: ImageCapture.OutputFileResults) = model.keepPhoto(shot, file)

                            override fun onError(exception: ImageCaptureException) {
                                file.delete()
                                model.photoFailed()
                            }
                        },
                    )
                },
            ) { Text(stringResource(R.string.capture_shutter)) }
            OutlinedButton(onClick = onClose) { Text(stringResource(R.string.capture_close)) }
        }
    }
}

/**
 * The Captures of [entries] with where each came from, when, and its transfer state (#3 PR8 review, decision Q1). A Capture
 * whose file the Hub sent back, in [materials], opens it as "Hub의 자료" does (#76 decision 2), and not while an original is
 * being saved, when [opens] is false. [openLine] says of one still open what goes on with it, as the status line does of a
 * recording.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptureList(
    entries: List<CaptureOutbox.Listed>,
    materials: List<MaterialShelf.Entry> = emptyList(),
    onView: (MaterialShelf.Entry) -> Unit = {},
    modifier: Modifier = Modifier,
    list: LazyListState = rememberLazyListState(),
    opens: Boolean = true,
    openLine: @Composable (captureId: String) -> String = { stringResource(R.string.capture_open) },
) {
    if (entries.isEmpty()) {
        Text(stringResource(R.string.capture_none), modifier)
        return
    }
    val files = remember(materials) { materials.filter { it.material is Material.Opens }.groupBy { it.attachment.captureId } }
    // The list follows by its key the row it had first, and one that comes to stand before that row, as a refused one
    // does, would be above the screen. A list at its top stays there.
    DisposableEffect(entries) {
        if (list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0) list.requestScrollToItem(0)
        onDispose {}
    }
    LazyColumn(modifier, list, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(entries, key = { it.id }) { entry ->
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(captureKindOf(entry.origin.type)))
                Text(SHOWN_TIME.format(entry.createdAt))
                Text(entry.transfer?.let { stringResource(stateOf(it)) } ?: openLine(entry.id))
                for (material in files[entry.id].orEmpty()) {
                    val named = stringResource(R.string.materials_open_named, material.attachment.originalFilename ?: stringResource(R.string.materials_unnamed))
                    OutlinedButton(onClick = { onView(material) }, modifier = Modifier.semantics { contentDescription = named }, enabled = opens) {
                        Text(stringResource(R.string.materials_open_capture))
                    }
                }
            }
        }
    }
}

/** What a Capture came from, as the user reads it. */
internal fun captureKindOf(type: OriginType): Int = when (type) {
    OriginType.RECORD -> R.string.capture_kind_record
    OriginType.CAMERA -> R.string.capture_kind_camera
    OriginType.SHARE -> R.string.capture_kind_share
    OriginType.IMPORT -> R.string.capture_kind_import
    else -> R.string.capture_kind_other
}

private fun stateOf(transfer: CaptureOutbox.CaptureTransfer): Int = when (transfer) {
    CaptureOutbox.CaptureTransfer.PENDING -> R.string.capture_transfer_pending
    CaptureOutbox.CaptureTransfer.UPLOADING -> R.string.capture_transfer_uploading
    CaptureOutbox.CaptureTransfer.RETRY_WAIT -> R.string.capture_transfer_retry_wait
    CaptureOutbox.CaptureTransfer.COMMITTED -> R.string.capture_transfer_committed
    CaptureOutbox.CaptureTransfer.NEEDS_ATTENTION -> R.string.capture_transfer_needs_attention
    CaptureOutbox.CaptureTransfer.PREVIOUS_HUB -> R.string.capture_transfer_previous_hub
}

/** When a Capture was made, in the display zone. */
private val SHOWN_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("M/d HH:mm").withZone(ZoneId.of(Campus.DISPLAY_ZONE))
