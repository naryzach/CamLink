package com.naryzach.camlink.edit

/** The way back and forth through the changes to a photo. */
class EditHistory(start: EditSettings) {
    var now: EditSettings = start
        private set
    private val past = ArrayDeque<EditSettings>()
    private val undone = ArrayDeque<EditSettings>()

    /** How it was when the change that is still going on began. */
    private var before: EditSettings? = null

    val canUndo: Boolean get() = past.isNotEmpty() || (before != null && before != now)
    val canRedo: Boolean get() = undone.isNotEmpty()

    /** A slider changes the settings many times until it is let go: all of that is one step, which [finish] ends. */
    fun change(next: EditSettings, finished: Boolean) {
        if (before == null) before = now
        now = next
        if (finished) finish()
    }

    fun finish() {
        val start = before ?: return
        before = null
        if (start == now) return
        past.addLast(start)
        if (past.size > MOST) past.removeFirst()
        undone.clear()
    }

    fun undo() {
        finish()
        undone.addLast(now)
        now = past.removeLastOrNull() ?: undone.removeLast()
    }

    fun redo() {
        finish()
        val next = undone.removeLastOrNull() ?: return
        past.addLast(now)
        now = next
    }

    private companion object {
        const val MOST = 100
    }
}
