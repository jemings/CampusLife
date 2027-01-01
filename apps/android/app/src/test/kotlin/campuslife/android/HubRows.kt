package campuslife.android

import campuslife.android.data.CachedRow

/** Rows as the Hub sends them, each told from the others by its number. */
internal object HubRows {
    fun suggestion(at: Int, title: String, state: String = "open", rev: Long = 1, evidence: String = "[]") = CachedRow(
        "suggestion",
        id(at),
        rev,
        """{"id":"${id(at)}","source_artifact_id":"${id(900)}","action":"create_item",
            "proposed":{"kind":"note","title":"$title","fields":{}},"evidence":$evidence,"fingerprint":"${"ab".repeat(32)}","state":"$state"}""",
    )

    fun capture(at: Int, note: String) = CachedRow(
        "capture",
        id(at),
        1,
        """{"id":"${id(at)}","device_id":"${id(901)}","created_at":"2026-03-02T00:00:00.000Z","origin":{"type":"manual"},"user_note":"$note"}""",
    )

    fun material(at: Int, name: String) = CachedRow(
        "attachment",
        id(at),
        at.toLong(),
        """{"id":"${id(at)}","capture_id":"${id(902)}","blob_sha256":"${"%02x".format(at).repeat(32)}","role":"file",
            "cloud_policy":"local_only","detected_mime":"application/pdf","original_filename":"$name"}""",
    )

    fun term(at: Int, title: String, deleted: Boolean = false) = item(
        at,
        "term",
        title,
        """{"year":2026,"semester":"first","starts_on":{"date":"2026-03-02","tz":"Asia/Seoul"},"ends_on":{"date":"2026-06-19","tz":"Asia/Seoul"}}""",
        deleted,
    )

    fun course(at: Int, title: String, deleted: Boolean = false) = item(
        at,
        "course",
        title,
        """{"schedule_slots":[{"weekdays":[1,3],"start":"09:00","end":"10:15","tz":"Asia/Seoul",
            "from_date":"2026-03-02","until_date":"2026-06-19"}]}""",
        deleted,
    )

    /** A card of the course numbered [course]; [mcq] and [refs] are its fields' JSON. */
    fun flashcard(
        at: Int,
        front: String,
        course: Int? = null,
        explanation: String? = null,
        mcq: String? = null,
        refs: String? = null,
        deleted: Boolean = false,
    ): CachedRow {
        val fields = listOfNotNull(course?.let { """"course_id":"${id(it)}"""" }, mcq?.let { """"mcq":$it""" }, refs?.let { """"refs":$it""" })
        return item(at, "flashcard", front, fields.joinToString(",", "{", "}"), deleted, explanation?.let { ""","body":"$it"""" }.orEmpty())
    }

    /** An exam of the course numbered [course], at [startsAt], an instant, or with no date yet. */
    fun task(at: Int, title: String) = item(at, "task", title, """{"progress":"planned"}""", deleted = false)

    fun exam(at: Int, title: String, course: Int, startsAt: String? = null) =
        item(at, "exam", title, """{"course_id":"${id(course)}"}""", deleted = false, startsAt?.let { ""","starts_at":"$it"""" }.orEmpty())

    /** A lecture session of the course numbered [course]; [summary] is the processing_summary's JSON. */
    fun lecture(at: Int, title: String, course: Int? = null, date: String = "2026-03-02", summary: String? = null, deleted: Boolean = false): CachedRow {
        val fields = listOfNotNull(course?.let { """"course_id":"${id(it)}"""" }, """"date":{"date":"$date","tz":"Asia/Seoul"}""")
        return item(at, "lecture_session", title, fields.joinToString(",", "{", "}"), deleted, summary?.let { ""","processing_summary":$it""" }.orEmpty())
    }

    /** A lecture_note of the session numbered [session], whose body is the Blob [body]. */
    fun note(at: Int, session: Int, body: String, on: String = "2026-03-02T05:00:00.000Z") = artifact(at, "lecture_note", "item:${id(session)}", body, on)

    /** An Artifact of [subject], whose content is the Blob [content]. */
    fun artifact(at: Int, type: String, subject: String, content: String, on: String = "2026-03-02T05:00:00.000Z") = CachedRow(
        "artifact",
        id(at),
        at.toLong(),
        """{"id":"${id(at)}","artifact_type":"$type","subject_ref":"$subject","job_key":"${"%02x".format(at % 256).repeat(32)}",
            "pipeline_version":"1","input_hashes":[],"content_blob":"$content","created_at":"$on"}""",
    )

    /** What the Capture numbered [capture] holds: the Blob [blob] in [role]. */
    fun attachment(at: Int, capture: Int, blob: String, role: String, name: String? = null, mime: String? = null, more: String = "") = CachedRow(
        "attachment",
        id(at),
        at.toLong(),
        """{"id":"${id(at)}","capture_id":"${id(capture)}","blob_sha256":"$blob","role":"$role","cloud_policy":"local_only"""" +
            name?.let { ""","original_filename":"$it"""" }.orEmpty() + mime?.let { ""","detected_mime":"$it"""" }.orEmpty() + more + "}",
    )

    fun captured(at: Int, on: String, origin: String = "record", timeline: String? = null) = CachedRow(
        "capture",
        id(at),
        1,
        """{"id":"${id(at)}","device_id":"${id(901)}","created_at":"$on","origin":{"type":"$origin"}${timeline?.let { ""","timeline":$it""" }.orEmpty()}}""",
    )

    /** The timeline of a recording whose parts begin at [starts], in ms, and which stopped at [end]. */
    fun timeline(vararg starts: Long, end: Long): String {
        fun event(type: String, ms: Long) = """{"type":"$type","mono_ns":${ms * 1_000_000},"media_pos_ms":$ms}"""
        val events = starts.map { event("segment_open", it) } + event("stop", end)
        return """{"boot_id":"boot","anchors":[],"events":[${events.joinToString(",")}]}"""
    }

    /** Part [seq] of the recording [capture]. */
    fun part(at: Int, capture: Int, blob: String, seq: Int) = attachment(at, capture, blob, "audio_segment", more = ""","seq":$seq""")

    /** A Relation between two refs, as "attachment:<id>" is one. */
    fun relation(from: String, type: String, to: String): CachedRow {
        val id = "$from|$type|$to"
        return CachedRow("relation", id, 1, """{"id":"$id","from":"$from","type":"$type","to":"$to"}""")
    }

    /** The handwriting [strokes] on page [page], from 1, of the PDF Blob [pdf]; with [ink] false all of it was erased. */
    fun layer(at: Int, pdf: String, page: Int, strokes: String, ink: Boolean = true, conflictOf: Int? = null, adoptedBy: Int? = null) = CachedRow(
        "annotation_layer",
        id(at),
        at.toLong(),
        """{"id":"${id(at)}","target_blob_sha256":"$pdf","page_number":$page,"author_device_id":"${id(901)}","rev":1,
            "drawing_blob":"${"dd".repeat(32)}","strokes_blob":"$strokes","has_ink":$ink""" +
            conflictOf?.let { ""","conflict_of":"${id(it)}"""" }.orEmpty() + adoptedBy?.let { ""","adopted_by":"${id(it)}"""" }.orEmpty() + "}",
    )

    /** What the Hub drew of [strokes]. */
    fun overlay(at: Int, strokes: String, content: String, on: String = "2026-03-02T05:00:00.000Z") = artifact(at, "overlay", "blob:$strokes", content, on)

    fun recall(at: Int, card: Int, rating: String, on: String) =
        CachedRow("recall", id(at), 1, """{"id":"${id(at)}","item_id":"${id(card)}","rating":"$rating","at":"$on"}""")

    fun id(at: Int) = "%08x-0000-4000-8000-%012x".format(at, at)

    private fun item(at: Int, kind: String, title: String, fields: String, deleted: Boolean, more: String = ""): CachedRow {
        val rev = if (deleted) 2L else 1L
        val end = if (deleted) ""","deleted_at":"2026-03-03T00:00:00.000Z"""" else ""
        return CachedRow("item", id(at), rev, """{"id":"${id(at)}","kind":"$kind","schema_version":1,"title":"$title","fields":$fields,"rev":$rev$end$more}""")
    }
}
