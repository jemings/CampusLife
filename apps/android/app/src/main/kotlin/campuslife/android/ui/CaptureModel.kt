package campuslife.android.ui

import android.content.ContentResolver
import android.net.Uri
import android.util.Log
import campuslife.android.capture.ContentFiles
import campuslife.android.capture.Photos
import campuslife.android.capture.Shares
import campuslife.android.data.CaptureOutbox
import campuslife.android.record.Recordings
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The capture screen: photos taken in the app (D15) and files picked in the system file picker (decision 14). */
class CaptureModel(
    private val photos: Photos,
    private val shares: Shares,
    recent: Flow<List<CaptureOutbox.Listed>>,
    val recording: StateFlow<Recordings.State>,
    private val resolver: ContentResolver,
    private val scope: CoroutineScope,
) {
    /** The latest Captures and their transfer state, followed only while the screen shows them. */
    val recent: StateFlow<List<CaptureOutbox.Listed>> = recent.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyList())

    /** How the last photo or import ended: true kept, false failed, null nothing yet. */
    private val kept = MutableStateFlow<Boolean?>(null)

    val lastKept: StateFlow<Boolean?> = kept.asStateFlow()

    private val wanted = MutableStateFlow(false)

    /**
     * Whether the user asked for the camera, from this tab or the recording one. It is the app's, not the screen's, so
     * the camera shows over a material that is open, and closing it shows the material again where it was.
     */
    val camera: StateFlow<Boolean> = wanted.asStateFlow()

    fun openCamera() {
        wanted.value = true
    }

    fun closeCamera() {
        wanted.value = false
    }

    /** Taken as the user presses the shutter. */
    fun shutter(): Photos.Shot = photos.shutter()

    /** Keeps the photo CameraX wrote to [file] for [shot], then deletes [file]. */
    fun keepPhoto(shot: Photos.Shot, file: File) {
        scope.launch {
            kept.value = try {
                photos.keep(shot) { file.inputStream() }
                true
            } catch (failure: Exception) {
                Log.w(TAG, "a photo was not kept", failure)
                false
            } finally {
                file.delete()
            }
        }
    }

    fun photoFailed() {
        kept.value = false
    }

    /** Copies the files the system file picker gave into one Capture. */
    fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            kept.value = try {
                shares.keep(Origin(OriginType.IMPORT), null, ContentFiles.shared(resolver, uris, null)) != null
            } catch (failure: Exception) {
                Log.w(TAG, "picked files were not kept", failure)
                false
            }
        }
    }

    private companion object {
        const val TAG = "CaptureModel"
        const val STOP_AFTER_MS = 5_000L
    }
}
