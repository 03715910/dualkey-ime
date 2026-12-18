package io.github.user03715910.dualkey.ime

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import io.github.dualkey.core.DisplayRouteDecider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Optional bridge for hardware conversion when Android hosts the IME on a different screen. */
class ExternalCandidateService : AccessibilityService() {
    internal sealed interface Destination {
        data object Ime : Destination
        data class OnImeDisplay(val field: Rect, val caret: Rect?) : Destination
        data object Unresolved : Destination
        data class External(val display: Display, val field: Rect, val caret: Rect?) : Destination
    }

    companion object {
        internal var active: ExternalCandidateService? = null
            private set
        private val revision = MutableStateFlow(0)
        internal val changes = revision.asStateFlow()
    }

    // Single in-memory diagnostic only; labels/counts/booleans, never identifiers or input.
    @Volatile internal var routeStatus: String = "idle"
        private set
    private fun unresolved(reason: String): Destination {
        routeStatus=reason
        return Destination.Unresolved
    }

    private var overlayContext: Context? = null
    private var overlayDisplay: Display? = null
    private val displays get() = getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { revision.update { it + 1 } }
        override fun onDisplayChanged(displayId: Int) { revision.update { it + 1 } }
        override fun onDisplayRemoved(displayId: Int) {
            if (overlayDisplay?.displayId==displayId) { overlayDisplay=null; overlayContext=null }
            revision.update { it + 1 }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Build.VERSION.SDK_INT >= 30 && active !== this) {
            active = this
            displays?.registerDisplayListener(displayListener, null)
            revision.update { it + 1 }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // An overlay's own changes do not move the app's text input focus.
        if (event.packageName?.toString() != packageName || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            revision.update { it + 1 }
        }
    }

    override fun onInterrupt() = Unit

    private fun disconnect() {
        if (active === this) {
            displays?.unregisterDisplayListener(displayListener)
            active = null
            revision.update { it + 1 }
        }
        routeStatus="disconnected"
        overlayContext = null
        overlayDisplay = null
    }

    override fun onUnbind(intent: Intent?): Boolean { disconnect(); return super.onUnbind(intent) }
    override fun onDestroy() { disconnect(); super.onDestroy() }

    private data class EditorField(val node: AccessibilityNodeInfo, val bounds: Rect)

    private fun protectedField(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || (Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive)

    /** Only inspect the focused field of the current IME's editor. Never read its text. */
    private fun editorField(node: AccessibilityNodeInfo?, editorPackage: String, window: AccessibilityWindowInfo,
        rejected: (String)->Unit): EditorField? {
        if (node==null) { rejected("no_node"); return null }
        if (node.windowId!=window.id || node.packageName?.toString()!=editorPackage) { rejected("wrong_owner"); return null }
        if (protectedField(node) || !node.isFocused || !node.isEditable || !node.isVisibleToUser) {
            rejected("focused=${node.isFocused}/editable=${node.isEditable}/visible=${node.isVisibleToUser}/password=${node.isPassword}/private=${Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive}")
            return null
        }
        val frame=Rect().also(window::getBoundsInScreen)
        val field=Rect().also(node::getBoundsInScreen)
        if (frame.isEmpty || field.isEmpty || !field.intersect(frame)) { rejected("no_bounds"); return null }
        return EditorField(node,field)
    }

    @RequiresApi(30)
    internal fun destination(editorPackage: String, imeDisplayId: Int): Destination {
        routeStatus="lookup"
        if (editorPackage.isBlank()) return unresolved("no_editor")
        if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked!=false) return unresolved("locked")
        val manager=displays ?: return unresolved("no_manager")
        routeStatus="windows_lookup"
        val windows=windowsOnAllDisplays
        if (imeDisplayId<0 || manager.getDisplay(imeDisplayId)?.isValid!=true) return unresolved("invalid_host")
        // Some displays are visible through accessibility but absent from getDisplays().
        // Do not default to the handset if such a display owns a focused app.
        val otherScreen=manager.displays.any { it.displayId!=imeDisplayId && it.isValid && it.state==Display.STATE_ON } ||
            (0 until windows.size()).any { i -> windows.keyAt(i)!=imeDisplayId &&
                windows.valueAt(i).any { it.type==AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused } }
        if (!otherScreen) { routeStatus="single"; return Destination.Ime }

        routeStatus="focus_lookup"
        val systemFocus=findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (systemFocus!=null && protectedField(systemFocus))
            return unresolved(if (systemFocus.isPassword) "global_password" else "global_sensitive")
        val systemEditorWindow=systemFocus?.takeIf { it.packageName?.toString()==editorPackage }?.windowId
        val choices=ArrayList<DisplayRouteDecider.Window>()
        val fields=HashMap<Pair<Int,Int>,EditorField>()
        var fieldReject="none"
        routeStatus="editor_lookup"
        for (index in 0 until windows.size()) {
            val displayId=windows.keyAt(index)
            for (window in windows.valueAt(index)) {
                val id=window.id
                if (window.type!=AccessibilityWindowInfo.TYPE_APPLICATION ||
                    (systemEditorWindow!=null && id!=systemEditorWindow) ||
                    (!window.isFocused && id!=systemEditorWindow)) continue
                // Global input focus is stronger than touch-active. With multiple focused windows
                // of the same package only the system's corroborated editor may break the tie.
                val owner: DisplayRouteDecider.Owner
                val field: EditorField?
                if (id==systemEditorWindow) {
                    owner=DisplayRouteDecider.Owner.EDITOR
                    field=editorField(systemFocus,editorPackage,window) { fieldReject=it }
                } else {
                    val root=if (Build.VERSION.SDK_INT>=33) window.getRoot(0) else window.root
                    owner=when (root?.packageName?.toString()) {
                        null -> DisplayRouteDecider.Owner.UNKNOWN
                        editorPackage -> DisplayRouteDecider.Owner.EDITOR
                        else -> DisplayRouteDecider.Owner.OTHER
                    }
                    field=if (owner==DisplayRouteDecider.Owner.EDITOR) {
                        val node=root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: root?.takeIf { it.isFocused }
                        editorField(node,editorPackage,window) { fieldReject=it }
                    } else null
                }
                val verified=field!=null && id>=0 && window.displayId==displayId
                choices+=DisplayRouteDecider.Window(id,displayId,owner,window.isFocused,verified)
                if (verified && field!=null) fields[displayId to id]=field
            }
        }
        val selected=DisplayRouteDecider.select(choices,systemEditorWindow) ?: return unresolved(
            "no_match/global=${systemEditorWindow!=null}/windows=${choices.size}/owner=${choices.count { it.owner==DisplayRouteDecider.Owner.EDITOR }}/safe=${choices.count { it.safeField }}/field=$fieldReject")
        val display=manager.getDisplay(selected.display)?.takeIf { it.isValid && it.state==Display.STATE_ON }
            ?: return unresolved("display_unavailable")
        val field=fields[selected.display to selected.id] ?: return unresolved("no_field")
        routeStatus="geometry_lookup"
        val anchor=caret(field.node,field.bounds)
        if (display.displayId==imeDisplayId) {
            routeStatus="selected_local/caret=${anchor!=null}"; return Destination.OnImeDisplay(field.bounds,anchor)
        }
        routeStatus="selected_external/caret=${anchor!=null}"
        return Destination.External(display,field.bounds,anchor)
    }

    private fun caret(node: AccessibilityNodeInfo, field: Rect): Rect? {
        val offset = node.textSelectionEnd
        val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
        if (offset < 0 || key !in node.availableExtraData) return null
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, (offset - 1).coerceAtLeast(0))
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, 1)
        }
        if (!node.refreshWithExtraData(key, args)) return null
        @Suppress("DEPRECATION")
        val character = node.extras.getParcelableArray(key)?.firstOrNull() as? RectF ?: return null
        if (!character.left.isFinite() || !character.right.isFinite() ||
            !character.top.isFinite() || !character.bottom.isFinite()) return null
        val x = (if (offset == 0) character.left else character.right).toInt()
        val marker = Rect(x, character.top.toInt(), x + 1, kotlin.math.ceil(character.bottom).toInt())
        return marker.takeIf { it.intersect(field) }
    }

    @RequiresApi(30)
    internal fun overlayOn(display: Display): Context {
        val current = overlayContext
        if (current != null && overlayDisplay?.displayId == display.displayId && overlayDisplay?.isValid == true) return current
        // R sets the secondary display's accessibility token on the display context's
        // WindowManager. Wrapping it in another WindowContext there loses that token.
        // S+ supports a typed, display-bound WindowContext directly on the service.
        val ctx=if (Build.VERSION.SDK_INT>=31)
            createWindowContext(display,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,null)
        else createDisplayContext(display)
        return ctx.also {
            overlayDisplay = display
            overlayContext = it
        }
    }
}
