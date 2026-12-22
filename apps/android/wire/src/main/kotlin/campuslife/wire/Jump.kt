package campuslife.wire

/** Where evidence opens (#16 decision 12, D37). */
sealed interface Jump {
    /** The Blob that opens. */
    val blob: String

    /** The PDF Blob a pdf_page cites, itself, at [page] counted from 0: an original PDF or a rendition alike. */
    data class Page(override val blob: String, val page: Int) : Jump

    /**
     * A slide of the presentation [blob]: what that Attachment opens, at the slide's page only when [slidePage] says the
     * rendition's pages are its slides.
     */
    data class Slide(override val blob: String, val slide: Long) : Jump

    /** The audio [blob] at [offsetMs] into it. */
    data class Media(override val blob: String, val offsetMs: Long) : Jump

    /** A photo, whole: an image_region's box is not drawn. */
    data class Picture(override val blob: String) : Jump

    /** The whole of [blob]: no rule places this kind in what opens. */
    data class Document(override val blob: String) : Jump

    companion object {
        /**
         * Where [locator] opens; [recording] gives a Capture's recording. Null when it names nothing this device can
         * open: a kind it does not know without a Blob, or a place its recording does not have.
         */
        fun of(locator: Locator, recording: (capture: String) -> Recording?): Jump? = null

        /**
         * The page, from 0, of [slide] in a rendition of [pages] pages, when the deck has [slides] slides and the
         * rendition as many pages: the Hub exports hidden slides too, so then slide N is page N. Null otherwise, and the
         * rendition opens at its start.
         */
        fun slidePage(slide: Long, slides: Long?, pages: Int): Int? = null
    }
}
