package campuslife.android

import campuslife.android.data.CachedRow

/** Rows as the Hub sends them, each told from the others by its number. */
internal object HubRows {
    fun suggestion(at: Int, title: String, state: String = "open", rev: Long = 1) = CachedRow(
        "suggestion",
        id(at),
        rev,
        """{"id":"${id(at)}","source_artifact_id":"${id(900)}","action":"create_item",
            "proposed":{"kind":"note","title":"$title","fields":{}},"evidence":[],"fingerprint":"${"ab".repeat(32)}","state":"$state"}""",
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

    fun id(at: Int) = "%08x-0000-4000-8000-%012x".format(at, at)

    private fun item(at: Int, kind: String, title: String, fields: String, deleted: Boolean): CachedRow {
        val rev = if (deleted) 2L else 1L
        val end = if (deleted) ""","deleted_at":"2026-03-03T00:00:00.000Z"""" else ""
        return CachedRow("item", id(at), rev, """{"id":"${id(at)}","kind":"$kind","schema_version":1,"title":"$title","fields":$fields,"rev":$rev$end}""")
    }
}
