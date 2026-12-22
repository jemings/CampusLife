package campuslife.android.ui

import campuslife.wire.Cell
import campuslife.wire.CellValue
import campuslife.wire.ItemKind

/** An Inbox drawn from values, of which nothing pressed is looked at. */
internal object NoInboxActions : InboxActions {
    override fun accept(suggestionId: String, changes: Map<Cell, CellValue>) = Unit

    override fun dismiss(suggestionId: String) = Unit

    override fun makeItem(captureId: String, title: String, kind: ItemKind) = Unit

    override fun edit(suggestionId: String, name: String) = Unit

    override fun change(to: (InboxModel.Edit) -> InboxModel.Edit) = Unit

    override fun close() = Unit

    override fun decideAgain(suggestionId: String) = Unit

    override fun type(captureId: String, to: InboxModel.Make) = Unit

    override fun dismissFailed(id: String) = Unit

    override fun forget(id: String) = Unit
}
