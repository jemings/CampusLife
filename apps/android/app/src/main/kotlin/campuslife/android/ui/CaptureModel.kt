package campuslife.android.ui

import android.content.ContentResolver
import android.net.Uri
import android.util.Log
import campuslife.android.capture.ContentFiles
import campuslife.android.capture.Photos
import campuslife.android.capture.Shares
import campuslife.android.data.Captures
import campuslife.android.record.Recordings
import campuslife.wire.Origin
import campuslife.wire.OriginType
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
    recent: Flow<List<Captures.Listed>>,
    val recording: StateFlow<Recordings.State>,
    private val resolver: ContentResolver,
    private val scope: CoroutineScope,
) {
    /** The latest Captures, followed only while the screen shows them. */
    val recent: StateFlow<List<Captures.Listed>> = recent.stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyList())

    /**
     * How a photo or an import ended. [NOT_WRITTEN] is a photo whose file could not be written, as on a full disk, and [PART_STAYS]
     * one of which the camera left something, perhaps not all. [PHOTO_STAYS] was written and could not be stored. What stays is
     * stored later.
     */
    enum class End { KEPT, NO_CAMERA, NO_PHOTO, NOT_WRITTEN, PART_STAYS, PHOTO_STAYS, NOT_IMPORTED }

    private val ended = MutableStateFlow<End?>(null)

    /** How the last photo or import ended; null before the first. */
    val lastEnd: StateFlow<End?> = ended.asStateFlow()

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

    /** Keeps the photo CameraX wrote for [shot]. */
    fun keepPhoto(shot: Photos.Shot) {
        scope.launch {
            ended.value = try {
                photos.keep(shot)
                End.KEPT
            } catch (failure: Exception) {
                Log.w(TAG, "a photo was not stored", failure)
                if (photos.missed(shot)) End.PHOTO_STAYS else End.NOT_WRITTEN
            }
        }
    }

    /** There is no camera to take a photo with. */
    fun noCamera() {
        ended.value = End.NO_CAMERA
    }

    /** CameraX failed the photo of [shot], and it was the file of it that failed when [fileFailed]. */
    fun photoFailed(shot: Photos.Shot, fileFailed: Boolean = false) {
        scope.launch {
            ended.value = when {
                photos.missed(shot) -> End.PART_STAYS
                fileFailed -> End.NOT_WRITTEN
                else -> End.NO_PHOTO
            }
        }
    }

    /** Copies the files the system file picker gave into one Capture. */
    fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            ended.value = try {
                shares.keep(Origin(OriginType.IMPORT), null, ContentFiles.shared(resolver, uris, null))
                End.KEPT
            } catch (failure: Exception) {
                Log.w(TAG, "picked files were not kept", failure)
                End.NOT_IMPORTED
            }
        }
    }

    private companion object {
        const val TAG = "CaptureModel"
        const val STOP_AFTER_MS = 5_000L
    }
}
