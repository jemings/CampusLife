package campuslife.wire

/** Where evidence opens (#16 decision 12, D37). */
sealed interface Jump {
    /** The Blob that opens. */
    val blob: String

    /** The PDF Blob a pdf_page or an annotation cites, itself, at [page] counted from 0: an original PDF or a rendition alike. */
    data class Page(override val blob: String, val page: Int) : Jump

    /**
     * A slide of the presentation [blob]: what that Attachment opens, at the slide's page only when [slidePage] says the
     * rendition's pages are its slides.
     */
    data class Slide(override val blob: String, val slide: Long) : Jump

    /**
     * The timed [blob], an audio, a video or a subtitle file, at [offsetMs] into it: which of them it is, and so what
     * opens it, its media type says.
     */
    data class Media(override val blob: String, val offsetMs: Long) : Jump

    /** A photo, whole: an image_region's box is not drawn. */
    data class Picture(override val blob: String) : Jump

    /** The whole of [blob]: no rule places this kind in what opens. */
    data class Document(override val blob: String) : Jump

    companion object {
        /**
         * Where [locator] opens; [recording] gives a Capture's recording. Null when it names nothing this device can
         * open: a kind it does not know without a Blob, a recording [recording] does not know, or a place its recording does
         * not have.
         */
        fun of(locator: Locator, recording: (capture: String) -> Recording?): Jump? = when (locator) {
            is Locator.PdfPage -> Page(locator.blob, pageFromZero(locator.page))
            is Locator.Annotation -> Page(locator.blob, pageFromZero(locator.page))
            is Locator.Slide -> Slide(locator.blob, locator.slide)
            is Locator.MediaTime -> when (val anchor = locator.anchor) {
                is MediaAnchor.Blob -> Media(anchor.sha256, maxOf(0, locator.startMs))
                is MediaAnchor.Capture -> recording(anchor.id)?.place(locator.startMs)
            }
            is Locator.ImageRegion -> Picture(locator.blob)
            else -> locator.blob?.let(::Document)
        }

        /**
         * The page, from 0, of [slide] in a rendition of [pages] pages, when the deck has [slides] slides and the
         * rendition as many pages: the Hub exports hidden slides too, so then slide N is page N. Null otherwise, and the
         * rendition opens at its start.
         */
        fun slidePage(slide: Long, slides: Long?, pages: Int): Int? =
            if (slides == pages.toLong() && slide in 1..slides) (slide - 1).toInt() else null

        private fun pageFromZero(page: Long): Int = (page.coerceIn(1, Int.MAX_VALUE + 1L) - 1).toInt()
    }
}
