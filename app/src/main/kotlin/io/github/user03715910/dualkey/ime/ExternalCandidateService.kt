package io.github.user03715910.dualkey.ime

import android.accessibilityservice.AccessibilityService
import android.content.Context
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Optional bridge for hardware conversion when Android hosts the IME on a different screen. */
class ExternalCandidateService : AccessibilityService() {
    internal sealed interface Destination {
        data object Ime : Destination
        data object Unresolved : Destination
        data class External(val display: Display, val field: Rect, val caret: Rect?) : Destination
    }

    companion object {
        internal var active: ExternalCandidateService? = null
            private set
        private val revision = MutableStateFlow(0)
        internal val changes = revision.asStateFlow()
    }

    private var overlayContext: Context? = null
    private var overlayDisplay: Display? = null
    private val displays get() = getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { revision.update { it + 1 } }
        override fun onDisplayChanged(displayId: Int) { revision.update { it + 1 } }
        override fun onDisplayRemoved(displayId: Int) { revision.update { it + 1 } }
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

    override fun onDestroy() {
        if (active === this) {
            displays?.unregisterDisplayListener(displayListener)
            active = null
            revision.update { it + 1 }
        }
        overlayContext = null
        overlayDisplay = null
        super.onDestroy()
    }

    @RequiresApi(30)
    internal fun destination(editorPackage: String, imeDisplayId: Int): Destination {
        val displays = displays ?: return Destination.Ime
        if (displays.displays.none { it.displayId != imeDisplayId && it.state == Display.STATE_ON }) return Destination.Ime
        val windows = windowsOnAllDisplays
        val focused = buildList {
            for (index in 0 until windows.size()) {
                windows.valueAt(index).filterTo(this) { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
            }
        }
        // Some desktop systems retain a focused window per display. The active
        // app identifies the current screen when more than one remains focused.
        val window = focused.singleOrNull { it.isActive } ?: focused.singleOrNull() ?: return Destination.Unresolved
        val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
        if (root?.packageName?.toString() != editorPackage) return Destination.Unresolved
        if (window.displayId == imeDisplayId) return Destination.Ime
        val display = displays.getDisplay(window.displayId)?.takeIf { it.state == Display.STATE_ON }
            ?: return Destination.Unresolved
        val frame = Rect().also(window::getBoundsInScreen)
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node?.isPassword == true) return Destination.Unresolved
        if (node == null || !node.isEditable || !node.isVisibleToUser) return Destination.External(display, frame, null)
        val field = Rect().also(node::getBoundsInScreen)
        if (!field.intersect(frame)) return Destination.External(display, frame, null)
        return Destination.External(display, field, caret(node, field))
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
        return createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            .also {
                overlayDisplay = display
                overlayContext = it
            }
    }
}
