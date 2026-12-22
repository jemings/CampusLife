package campuslife.android.ui

/** An Inbox drawn from values, of which nothing pressed is looked at. */
internal object NoInboxActions : InboxActions {
    override fun accept(suggestionId: String) = Unit

    override fun dismiss(suggestionId: String) = Unit

    override fun makeItem(captureId: String) = Unit

    override fun edit(suggestionId: String, name: String) = Unit

    override fun change(to: (InboxModel.Edit) -> InboxModel.Edit) = Unit

    override fun close() = Unit

    override fun decideAgain(suggestionId: String) = Unit

    override fun type(captureId: String, to: (InboxModel.Make) -> InboxModel.Make) = Unit

    override fun dismissFailed(id: String) = Unit

    override fun forget(id: String) = Unit
}
