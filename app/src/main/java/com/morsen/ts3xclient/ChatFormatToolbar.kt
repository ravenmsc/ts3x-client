package com.morsen.ts3xclient

import android.graphics.Rect as AndroidRect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

internal enum class ChatFormat(val tag: String, val label: Int) {
    BOLD("b", R.string.chat_bold),
    ITALIC("i", R.string.chat_italic),
    UNDERLINE("u", R.string.chat_underline),
    STRIKE("s", R.string.chat_strike)
}

/** Wire-format BBCode, not HTML. The selection stays inside the inserted tags. */
internal fun applyChatFormat(value: TextFieldValue, format: ChatFormat): TextFieldValue {
    val start = value.selection.min
    val end = value.selection.max
    val open = "[" + format.tag + "]"
    val close = "[/" + format.tag + "]"
    val text = value.text.substring(0, start) + open +
        value.text.substring(start, end) + close + value.text.substring(end)
    return TextFieldValue(text, TextRange(start + open.length, end + open.length))
}

/** Android's selection action mode with ordinary clipboard actions plus BBCode. */
private class ChatSelectionToolbar(
    private val view: View,
    private val onFormat: (ChatFormat) -> Unit
) : TextToolbar {
    private var actionMode: ActionMode? = null
    override val status: TextToolbarStatus
        get() = if (actionMode == null) TextToolbarStatus.Hidden else TextToolbarStatus.Shown

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?
    ) {
        hide()
        val normalActions = listOf(
            android.R.string.cut to onCutRequested,
            android.R.string.copy to onCopyRequested,
            android.R.string.paste to onPasteRequested,
            android.R.string.selectAll to onSelectAllRequested
        )
        actionMode = view.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                normalActions.forEachIndexed { index, (label, action) ->
                    if (action != null) menu.add(0, index + 1, index, label)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                }
                if (onCopyRequested != null || onCutRequested != null) {
                    ChatFormat.entries.forEachIndexed { index, format ->
                        menu.add(0, 100 + index, 100 + index, format.label)
                            .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                    }
                }
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val id = item.itemId
                if (id in 1..normalActions.size) normalActions[id - 1].second?.invoke()
                else ChatFormat.entries.getOrNull(id - 100)?.let(onFormat) ?: return false
                mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                if (actionMode === mode) actionMode = null
            }
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: AndroidRect) {
                outRect.set(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
            }
        }, ActionMode.TYPE_FLOATING)
    }

    override fun hide() {
        val mode = actionMode
        actionMode = null
        mode?.finish()
    }
}

@Composable
internal fun rememberChatSelectionToolbar(onFormat: (ChatFormat) -> Unit): TextToolbar {
    val view = LocalView.current
    val callback = rememberUpdatedState(onFormat)
    val toolbar = remember(view) { ChatSelectionToolbar(view) { callback.value(it) } }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    return toolbar
}
