package campuslife.android.data

import android.util.Log
import campuslife.wire.AnnotationLayer
import campuslife.wire.Artifact
import campuslife.wire.ArtifactType
import campuslife.wire.EntityName
import campuslife.wire.currentArtifact
import campuslife.wire.wireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Page [page] of a PDF, from 0, which has handwriting: its [layers] lie one over the other, the last on top. In [conflict]
 * two versions of it wait for the user's choice, which is made on the iPad.
 */
data class WrittenPage(val page: Int, val layers: List<WrittenLayer>, val conflict: Boolean)

/** A layer with ink; [overlay] is the PDF Blob the Hub drew of it as it is now, null while there is none. */
data class WrittenLayer(val id: String, val overlay: String?)

/**
 * The handwriting on a PDF as the Hub sent it (#17 decisions 3 and 14; HARNESS "overlay"), read from entity_cache alone:
 * the layers drawn, siblings among them and adopted originals not, that have ink. The current overlay of a layer's strokes
 * is what is drawn of it.
 */
class Handwriting(private val db: CampusLifeDatabase) {
    /** The pages of the PDF Blob [pdf] with handwriting, again each time the cache changes them; computed on [Dispatchers.IO]. */
    fun observe(pdf: String): Flow<List<WrittenPage>> =
        db.cache().observeLayersOn(pdf).map(::pagesOf).conflate().distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun pagesOf(rows: List<CachedRow>): List<WrittenPage> {
        val drawn = layersIn(rows).filter { it.adoptedBy == null && it.pageNumber in 1..Int.MAX_VALUE }
        val overlays = db.cache().artifactsOf(item = "", drawn.filter { it.hasInk }.map(::subjectOf)).mapNotNull(::parse)
        return drawn.groupBy { it.pageNumber }.mapNotNull { (number, on) ->
            val inked = on.filter { it.hasInk }.let { all -> if (on.any { it.conflictOf != null }) all.sortedBy { it.id } else all.sortedByDescending { it.id } }.map { WrittenLayer(it.id, overlayOf(it, overlays)) }
            if (inked.isEmpty()) null else WrittenPage((number - 1).toInt(), inked, on.any { it.conflictOf != null })
        }.sortedBy { it.page }
    }

    private fun overlayOf(layer: AnnotationLayer, overlays: List<JsonObject>): String? = try {
        currentArtifact(overlays, subjectOf(layer), ArtifactType.OVERLAY.value)?.let { Artifact.read(it).contentBlob }
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "the current overlay of layer ${layer.id} cannot be read", unreadable)
        null
    }

    private fun parse(row: CachedRow): JsonObject? = try {
        wireJson.parseToJsonElement(row.data).jsonObject
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "a cached ${row.entity} ${row.id} is not a JSON object", unreadable)
        null
    }

    private fun subjectOf(layer: AnnotationLayer) = "blob:${layer.strokesBlob}"

    companion object {
        private const val TAG = "Handwriting"

        /** The layers among [rows]; one that does not decode is left out. */
        internal fun layersIn(rows: List<CachedRow>): List<AnnotationLayer> =
            rows.filter { it.entity == EntityName.ANNOTATION_LAYER.value }.mapNotNull { row ->
                try {
                    wireJson.decodeFromString(AnnotationLayer.serializer(), row.data)
                } catch (unreadable: IllegalArgumentException) {
                    Log.w(TAG, "a cached ${row.entity} ${row.id} cannot be read", unreadable)
                    null
                }
            }
    }
}
