package campuslife.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * annotation_layer/strokes (strokes.v1): the file a layer's strokes_blob holds. Coordinates are fractions of the page as
 * displayed, its box and rotation applied, origin top left, and may lie outside it (D12, D42).
 */
@Serializable
data class Strokes(
    val v: Long,
    @SerialName("page_box") val pageBox: PageBox,
    /** In the order drawn; empty when everything was erased. */
    val strokes: List<Stroke>,
)

/** The size in points (1/72 inch) the page is displayed at, and the clockwise [rotation] that size already has. */
@Serializable
data class PageBox(val w: Double, val h: Double, val rotation: Long)

@Serializable
data class Stroke(
    val ink: Ink,
    /** #rrggbbaa in sRGB, as it looks in light mode. */
    val color: String,
    /** In points of the [PageBox], for the points that have none of their own. */
    val width: Double,
    /** Points on the curve, joined by straight segments; one point is a dot. */
    val points: List<StrokePoint>,
)

/** Its [width] in place of the stroke's, and how much of the color's own alpha is left: all of it without [opacity]. */
@Serializable
data class StrokePoint(val x: Double, val y: Double, val width: Double? = null, val opacity: Double? = null)
