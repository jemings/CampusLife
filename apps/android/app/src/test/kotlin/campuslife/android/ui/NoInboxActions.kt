package campuslife.android.ui

/** An Inbox drawn from values, of which nothing pressed is looked at. */
internal object NoInboxActions : InboxActions {
    override fun makeItem(captureId: String) = Unit

    override fun type(captureId: String, to: (InboxModel.Make) -> InboxModel.Make) = Unit

    override fun dismissFailed(id: String) = Unit

    override fun forget(id: String) = Unit
}
