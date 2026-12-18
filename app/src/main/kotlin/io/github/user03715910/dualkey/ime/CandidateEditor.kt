package io.github.user03715910.dualkey.ime

import android.app.Activity
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.appcompat.widget.AppCompatEditText
import java.util.WeakHashMap

/** Same-process hand-off for the app's own test editor. Never trusts a field ID alone or reads text. */
internal class CandidateEditor(activity: Activity) : AppCompatEditText(activity) {
    val editorWindow = activity.window
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs) ?: return null
        val extras = outAttrs.extras ?: Bundle().also { outAttrs.extras=it }
        val id=++sequence
        extras.putLong(EXTRA,id)
        editors[this]=id
        return connection
    }

    companion object {
        private const val EXTRA="io.github.user03715910.dualkey.OWN_CANDIDATE_EDITOR"
        private var sequence=0L
        private val editors=WeakHashMap<CandidateEditor,Long>()
        fun isTarget(info: EditorInfo?, ownPackage: String): Boolean =
            info?.packageName==ownPackage && (info.extras?.getLong(EXTRA,0L) ?: 0L)>0L
        fun focused(info: EditorInfo): CandidateEditor? {
            val id=info.extras?.getLong(EXTRA,0L) ?: return null
            return editors.entries.firstOrNull { (view,token) ->
                token==id && view.id==info.fieldId && view.isAttachedToWindow && view.isShown &&
                    view.hasWindowFocus() && view.hasFocus() && view.windowToken!=null &&
                    view.windowToken==view.editorWindow.decorView.windowToken
            }?.key
        }
    }
}
