package io.github.dualkey.core

/** Metadata from one live accessibility snapshot; never use window titles or input text. */
object DisplayRouteDecider {
    enum class Owner { EDITOR, OTHER, UNKNOWN }
    data class Window(val id: Int, val display: Int, val owner: Owner,
        val inputFocused: Boolean, val safeField: Boolean)

    /** [systemEditorWindow] is findFocus(FOCUS_INPUT)'s window **of this IME editor package**.
     * Do not substitute touch/accessibility focus, display order, or last-known coordinates. */
    fun select(windows: List<Window>, systemEditorWindow: Int?): Window? {
        if (systemEditorWindow!=null) {
            val focused=windows.singleOrNull { it.id==systemEditorWindow } ?: return null
            return focused.takeIf { it.owner==Owner.EDITOR && it.safeField }
        }
        // A still-unidentified focused app may be another instance of the same editor.
        // In particular, a blocked/password field is not evidence that another window is correct.
        return windows.filter { it.inputFocused && it.owner!=Owner.OTHER }.singleOrNull()
            ?.takeIf { it.owner==Owner.EDITOR && it.safeField }
    }
}
