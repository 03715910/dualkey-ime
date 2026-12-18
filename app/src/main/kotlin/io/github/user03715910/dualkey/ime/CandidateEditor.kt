package io.github.user03715910.dualkey.ime

import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.widget.AppCompatEditText
import java.util.WeakHashMap

/** Same-process hand-off for the app's own test editor. Never trusts a field ID alone or reads text. */
internal class CandidateEditor(activity: Activity) : AppCompatEditText(activity) {
    val editorWindow = activity.window
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs) ?: return null
        val extras = outAttrs.extras ?: Bundle().also { outAttrs.extras=it }
        // A reconnect can create another connection for this same view before the IME
        // receives its new EditorInfo. Do not invalidate its already-issued marker.
        extras.putLong(EXTRA,synchronized(editors) { editors.getOrPut(this) { ++sequence } })
        return connection
    }

    companion object {
        private const val EXTRA="io.github.user03715910.dualkey.OWN_CANDIDATE_EDITOR"
        private var sequence=0L
        private val editors=WeakHashMap<CandidateEditor,Long>()
        @Volatile private var lastStatus="idle"

        private fun reject(reason: String): CandidateEditor? { lastStatus=reason; return null }

        private fun resolve(info: EditorInfo?, ownPackage: String?): CandidateEditor? {
            if (info==null || ownPackage.isNullOrBlank() || info.packageName!=ownPackage) return reject("not_local")
            if (info.fieldId<=0) return reject("invalid_field")
            // Never inspect Views off the UI thread, including in a binder-thread diagnostic.
            if (Looper.myLooper()!=Looper.getMainLooper()) return reject("off_main")
            val extras=info.extras
            val marked=extras?.containsKey(EXTRA)==true
            val tag=if (marked) extras?.getLong(EXTRA,0L) ?: 0L else 0L
            if (marked && tag<=0L) return reject("invalid_marker")
            val candidates=synchronized(editors) { editors.entries.map { it.key to it.value } }.filter { (v,m) ->
                v.context.packageName==ownPackage && v.id==info.fieldId && (!marked || m==tag)
            }
            if (candidates.isEmpty()) return reject(if (marked) "no_marker_match" else "no_field_match")
            var why="no_live_view"
            val ready=candidates.mapNotNull { (v,_) ->
                val root=v.editorWindow.decorView
                val token=v.windowToken
                why=when {
                    !v.isAttachedToWindow -> "detached"
                    !v.isShown -> "hidden"
                    !v.hasWindowFocus() -> "window_unfocused"
                    !v.isFocused -> "view_unfocused"
                    token==null || token!=root.windowToken -> "window_mismatch"
                    v.display?.isValid!=true || v.display?.displayId!=root.display?.displayId -> "display_mismatch"
                    // Without the marker also require the framework IMM associated with
                    // this activity/display to corroborate THIS actual served editor.
                    !marked && v.context.getSystemService(InputMethodManager::class.java)?.isActive(v)!=true -> "not_served"
                    else -> return@mapNotNull v
                }
                null
            }
            if (ready.size!=1) return reject(if (ready.size>1) "ambiguous" else why)
            lastStatus=if (marked) "verified_marker" else "verified_served_view"
            return ready.single()
        }

        fun isTarget(info: EditorInfo?, ownPackage: String): Boolean = resolve(info,ownPackage)!=null
        fun focused(info: EditorInfo): CandidateEditor? = resolve(info,info.packageName)

        /** Last route observation only. No view access, names, IDs, text or logging in dumpsys. */
        fun status(info: EditorInfo?,ownPackage: String): String = when {
            info==null -> "no_editor"
            info.packageName!=ownPackage -> "not_local"
            info.fieldId<=0 -> "invalid_field"
            else -> lastStatus
        }
    }
}
