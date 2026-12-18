package io.github.user03715910.dualkey.ime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.CursorAnchorInfo
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.annotation.RequiresApi
import io.github.dualkey.core.Candidate
import io.github.dualkey.core.CandidatePlacement

/** A non-focusable candidate window on the active editor's display. */
internal class HardwareCandidatePanel(
    private val choose: (Candidate) -> Unit,
    private val changeMode: (CandidateMode) -> Unit,
    private val more: () -> Unit,
) {
    private var root: Content?=null
    private data class Anchor(val displayId: Int, val caret: Rect?, val editor: Rect?)
    private data class HostAnchor(val geometry: Anchor, val token: IBinder, val rotation: Int)
    private var anchor: HostAnchor?=null
    private data class Page(val values: List<Candidate>, val selected: Int, val title: String,
        val mode: CandidateMode?, val showTabs: Boolean, val showTitle: Boolean, val dark: Boolean, val canLoadMore: Boolean)
    private var page: Page?=null
    private var frame: Rect?=null
    private var attachedToken: IBinder?=null
    private var attachedManager: WindowManager?=null
    private var attachedDisplayId: Int?=null
    // Read by the existing local diagnostic; no typed text, editor identifier or token is retained.
    private var lastOwnedOutcome=""
    private var lastOwnedAt=0L
    var status="idle"
        private set
        get() = if (field=="idle" && lastOwnedOutcome.isNotEmpty() && SystemClock.uptimeMillis()-lastOwnedAt<=15_000)
            "idle, lastOwned=$lastOwnedOutcome" else field

    private fun ownedOutcome(reason: String) { lastOwnedOutcome=reason; lastOwnedAt=SystemClock.uptimeMillis() }
    private fun rejectOwned(reason: String, displayId: Int?): Anchor? {
        dismiss()
        status="owned editor: $reason, display=${displayId ?: -1}"
        ownedOutcome(reason)
        return null
    }

    private fun Context.dp(value: Int)=(value*resources.displayMetrics.density).toInt()

    private fun projected(bounds: RectF, matrix: Matrix, line: Boolean): Rect? {
        if (!listOf(bounds.left,bounds.top,bounds.right,bounds.bottom).all(Float::isFinite) ||
            bounds.left>bounds.right || bounds.top>=bounds.bottom || !line && bounds.isEmpty) return null
        val mapped=RectF(bounds)
        matrix.mapRect(mapped)
        if (!listOf(mapped.left,mapped.top,mapped.right,mapped.bottom).all { it.isFinite() && kotlin.math.abs(it)<1e7f })
            return null
        return Rect().also {
            mapped.roundOut(it)
            // Exactly horizontal / vertical insertion markers still occupy a pixel after rotation.
            if (line && it.left==it.right) it.right++
            if (line && it.top==it.bottom) it.bottom++
        }.takeUnless { it.isEmpty }
    }

    fun cursor(info: CursorAnchorInfo, window: Window) {
        val host=window.decorView
        val display=host.display
        val token=host.windowToken
        if (!host.isAttachedToWindow || display==null || token==null) { clearCursor(); return }
        val matrix=info.matrix
        val editor=if (Build.VERSION.SDK_INT>=33)
            info.editorBoundsInfo?.editorBounds?.let { projected(it,matrix,false) } else null
        val x=info.insertionMarkerHorizontal
        val caret=if (info.insertionMarkerFlags and CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION!=0)
            projected(RectF(x,info.insertionMarkerTop,x,info.insertionMarkerBottom),matrix,true) else null
        anchor=HostAnchor(Anchor(display.displayId,caret,editor),token,display.rotation)
    }

    // Called only with our *own*, verified focused in-app field. Never fetch text from another app.
    private fun ownEditorAnchor(editor: EditText, host: View, displayId: Int): Anchor? {
        val rejection=when {
            !editor.isAttachedToWindow -> "detached field"
            !editor.hasWindowFocus() -> "unfocused field window"
            !editor.isFocused -> "unfocused field"
            !editor.isShown -> "hidden field"
            editor.display?.displayId!=displayId -> "field display mismatch"
            editor.windowToken==null || editor.windowToken!=host.windowToken -> "field token mismatch"
            editor.rootView!==host.rootView -> "field root mismatch"
            else -> null
        }
        if (rejection!=null) return rejectOwned(rejection,displayId)
        val field=Rect()
        if (!editor.getGlobalVisibleRect(field) || field.isEmpty) return rejectOwned("no visible field bounds",displayId)
        // getGlobalVisibleRect is root-relative, not display-relative (notably in freeform windows).
        val origin=IntArray(2).also(host.rootView::getLocationOnScreen)
        field.offset(origin[0],origin[1])
        val offset=editor.selectionEnd
        val layout=editor.layout
        val caret=if (layout!=null && offset in 0..editor.length() && offset<=layout.text.length) {
            val line=layout.getLineForOffset(offset)
            val x=editor.totalPaddingLeft-editor.scrollX+layout.getPrimaryHorizontal(offset)
            val y=editor.totalPaddingTop-editor.scrollY
            val local=RectF(x,(y+layout.getLineTop(line)).toFloat(),x,(y+layout.getLineBottom(line)).toFloat())
            val transform=Matrix()
            if (Build.VERSION.SDK_INT>=29) editor.transformMatrixToGlobal(transform)
            else {
                val location=IntArray(2).also(editor::getLocationOnScreen)
                transform.setTranslate(location[0].toFloat(),location[1].toFloat())
            }
            projected(local,transform,true)?.takeIf { it.intersect(field) }
        } else null
        return Anchor(displayId,caret,field)
    }

    fun clearCursor() { anchor=null }

    fun dismiss() {
        root?.let { runCatching { attachedManager?.removeViewImmediate(it) } }
        root=null; page=null; frame=null; attachedToken=null
        attachedManager=null; attachedDisplayId=null
        status="idle"
    }

    fun show(window: Window, values: List<Candidate>, selected: Int, title: String, mode: CandidateMode?,
        keyboardTop: Int?, thinHost: Boolean, canLoadMore: Boolean, localEditor: EditText?=null,
        verifiedEditor: Rect?=null, verifiedCaret: Rect?=null,
    ) {
        val host=window.decorView
        val token=host.windowToken
        if (localEditor!=null) {
            val reason=when {
                !host.isAttachedToWindow -> "detached host"
                token==null -> "missing host token"
                host.display==null -> "missing host display"
                else -> null
            }
            if (reason!=null) { rejectOwned(reason,host.display?.displayId); return }
        }
        if (token==null || !host.isAttachedToWindow) { dismiss(); return }
        val display=host.display ?: run { dismiss(); return }
        val displayId=display.displayId
        // A subwindow belongs to this IME window's display and token. Both can
        // change when focus moves between the phone and an external monitor.
        val manager=window.windowManager
        if (attachedToken!=token || attachedManager!==manager || attachedDisplayId!=displayId) dismiss()
        val context=host.context
        fun dp(value: Int)=context.dp(value)
        val visible=Rect().also(host::getWindowVisibleDisplayFrame)
        val origin: Rect
        val safe: Rect
        if (Build.VERSION.SDK_INT>=30) {
            val frame=screenFrame(manager, if (thinHost) null else ViewCompat.getRootWindowInsets(host))
            origin=frame.first
            safe=frame.second
        } else {
            @Suppress("DEPRECATION")
            val size=Point().also(display::getRealSize)
            origin=Rect(0,0,size.x,size.y)
            safe=if (visible.height()>dp(80)) Rect(visible) else Rect(origin)
        }
        if (!thinHost && !visible.isEmpty && !safe.intersect(visible)) safe.setEmpty()
        if (keyboardTop!=null) safe.bottom=minOf(safe.bottom,keyboardTop)
        val current=anchor?.takeIf { it.geometry.displayId==displayId && it.token==token && it.rotation==display.rotation }?.geometry
        val geometry=when {
            localEditor!=null -> ownEditorAnchor(localEditor,host,displayId) ?: return
            verifiedEditor!=null -> {
                // Caller verified this focused field's own display matches the IME. A late cursor
                // update may refer to an earlier field: do not let it override the verified bounds.
                val field=Rect(verifiedEditor)
                if (!field.intersect(safe)) { dismiss(); status="verified editor outside display=$displayId"; return }
                fun inField(rect: Rect?): Rect? = rect?.let { Rect(it).takeIf { hit -> hit.intersect(field) } }
                Anchor(displayId,inField(current?.caret) ?: inField(verifiedCaret),field)
            }
            else -> current
        }
        render(context, manager, displayId, token, WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            origin, safe, geometry, values, selected, title, mode, canLoadMore, if (localEditor!=null) "editor" else "ime",
            allowUnanchored=localEditor==null && verifiedEditor==null)
    }

    @RequiresApi(30)
    fun showExternal(context: Context, editor: ExternalCandidateService.Destination.External, values: List<Candidate>,
        selected: Int, title: String, mode: CandidateMode?, canLoadMore: Boolean) {
        val manager = context.getSystemService(WindowManager::class.java) ?: run { dismiss(); return }
        val displayId = editor.display.displayId
        // Only use the accessibility service's display-bound window manager and its platform-provided
        // accessibility overlay token. An IME token, global manager or another display is not a substitute.
        if (!editor.display.isValid || context.display?.displayId!=displayId) {
            dismiss(); status="unavailable external display"; return
        }
        if (attachedToken != null || attachedManager !== manager || attachedDisplayId != displayId) dismiss()
        val (origin, safe) = screenFrame(manager, null)
        render(context, manager, displayId, null, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            origin, safe, Anchor(displayId, editor.caret, editor.field), values, selected, title, mode, canLoadMore, "external")
    }

    @RequiresApi(30)
    private fun screenFrame(manager: WindowManager, rootInsets: WindowInsetsCompat?): Pair<Rect, Rect> {
        val metrics=manager.currentWindowMetrics
        val origin=metrics.bounds
        val insets=rootInsets ?: WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
        val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val nav=insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
        return origin to Rect(origin.left+maxOf(bars.left,nav.left),origin.top+bars.top,
            origin.right-maxOf(bars.right,nav.right),origin.bottom-maxOf(bars.bottom,nav.bottom))
    }

    private fun render(context: Context, manager: WindowManager, displayId: Int, token: IBinder?, type: Int,
        origin: Rect, safe: Rect, geometry: Anchor?, values: List<Candidate>, selected: Int,
        title: String, mode: CandidateMode?, canLoadMore: Boolean, route: String, allowUnanchored: Boolean=false) {
        fun dp(value: Int)=context.dp(value)
        safe.inset(dp(8),dp(6))

        fun Rect.box()=CandidatePlacement.Box(left,top,right,bottom)
        val plan=CandidatePlacement.place(safe.box(),geometry?.caret?.box(),geometry?.editor?.box(),
            dp(288),dp(80),dp(36),values.size,2*dp(4),if (mode!=null) dp(36) else 0,dp(25),dp(6),
            allowUnanchored=allowUnanchored) ?: run {
                if (route=="editor") {
                    val reason=if (safe.isEmpty || safe.width()<dp(80) || safe.height()<dp(44)) "insufficient safe frame"
                        else if (geometry?.editor?.let { Rect.intersects(safe,it) }!=true) "field outside safe frame"
                        else "no room around field"
                    rejectOwned(reason,displayId)
                } else { dismiss(); status="no space around editor on display=$displayId" }
                return
            }
        val placement=plan.bounds
        val width=placement.width; val height=placement.height
        val bounds=Rect(placement.left,placement.top,placement.right,placement.bottom).apply { offset(-origin.left,-origin.top) }
        val showTabs=plan.showTabs; val showTitle=plan.showTitle
        val dark=context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES
        val nextPage=Page(values,selected,title,mode,showTabs,showTitle,dark,canLoadMore)
        val positionSource=plan.source.name.lowercase(java.util.Locale.ROOT)
        val side=plan.side.name.lowercase(java.util.Locale.ROOT)
        fun describe(panel: View) = "attached=${panel.isAttachedToWindow}, shown=${panel.isShown}, anchor=$positionSource, display=$displayId, bounds=$bounds, route=$route, side=$side"
        fun attached(panel: View) {
            status=describe(panel)
            if (route=="editor") ownedOutcome(if (panel.isShown) "shown" else "added but hidden")
        }
        fun failed(e: RuntimeException) {
            if (route=="editor") rejectOwned(e.javaClass.simpleName,displayId)
            else { dismiss(); status=e.javaClass.simpleName }
        }
        root?.let { if (frame==bounds && page==nextPage) { attached(it); return } }
        val params=WindowManager.LayoutParams(width,height,type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,PixelFormat.TRANSLUCENT).apply {
            this.token=token; gravity=Gravity.TOP or Gravity.LEFT; this.x=bounds.left; this.y=bounds.top
            softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            setTitle("DualKey hardware candidates")
            if (Build.VERSION.SDK_INT>=30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        try {
            val panel=root ?: Content(context)
            if (page!=nextPage) panel.render(nextPage,page)
            if (root==null) manager.addView(panel,params)
            else if (frame!=bounds) manager.updateViewLayout(panel,params)
            root=panel; frame=bounds; page=nextPage; attachedToken=token
            attachedManager=manager; attachedDisplayId=displayId
            attached(panel)
        } catch (e: WindowManager.BadTokenException) {
            failed(e)
        } catch (e: SecurityException) {
            failed(e)
        } catch (e: IllegalArgumentException) {
            failed(e)
        } catch (e: WindowManager.InvalidDisplayException) {
            failed(e)
        }
    }

    private inner class Content(context: Context) : LinearLayout(context) {
        private fun dp(value: Int)=context.dp(value)
        private fun roundedBackground(color: Int)=GradientDrawable().apply { setColor(color); cornerRadius=dp(7).toFloat() }
        private lateinit var current: Page
        private val heading=label(12f)
        private val empty=label(14f).apply { text="この種類の候補はありません" }
        private val list=ListView(context)
        private val tabs=LinearLayout(context)
        private val rowAccessibility=object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host,info)
                info.isSelected=host.isActivated
            }
        }
        private val buttons=CandidateMode.entries.associateWith { mode ->
            label(11f).apply {
                text=mode.label; contentDescription="物理候補の種類：${mode.label}"
                gravity=Gravity.CENTER
                setPadding(0,0,0,0)
                setSingleLine()
                setOnClickListener { changeMode(mode) }
                tabs.addView(this,LayoutParams(0,-1,1f))
            }
        }
        private val rows=object : BaseAdapter() {
            override fun getCount()=current.values.size
            override fun getItem(position: Int)=current.values[position]
            override fun getItemId(position: Int)=position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                ((convertView as? TextView) ?: label(17f).apply {
                    minHeight=dp(36)
                    setPadding(dp(8),dp(4),dp(8),dp(4))
                    accessibilityDelegate=rowAccessibility
                }).apply {
                    val candidate=getItem(position)
                    tag=candidate
                    text=candidate.displayText
                    contentDescription="物理候補：$text"
                    setTextColor(ink(current.dark))
                    highlightRow(this,position)
                }
        }

        init {
            orientation=LinearLayout.VERTICAL; setPadding(dp(5),dp(4),dp(5),dp(4))
            elevation=dp(8).toFloat(); importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription="物理キーボードの候補一覧"
            addView(heading,LayoutParams(-1,dp(25)))
            addView(FrameLayout(context).apply {
                addView(list,FrameLayout.LayoutParams(-1,-1))
                addView(empty,FrameLayout.LayoutParams(-1,-1))
            },LayoutParams(-1,0,1f))
            addView(tabs,LayoutParams(-1,dp(36)))
            list.divider=null
            list.isFocusable=false
            list.setOnItemClickListener { _,row,_,_ -> (row.tag as? Candidate)?.let(choose) }
            list.setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView, scrollState: Int) = Unit
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    if (!::current.isInitialized || !current.canLoadMore || visible==0 || first+visible<total) return
                    val page=current
                    view.post { if (isAttachedToWindow && current===page) more() }
                }
            })
        }

        fun render(page: Page, previous: Page?) {
            current=page
            background=roundedBackground(if (page.dark) Color.rgb(34,47,54) else Color.WHITE)
            heading.text=if (page.selected in page.values.indices) "${page.title}   ${page.selected+1} / ${page.values.size}" else page.title
            heading.visibility=if (page.showTitle) VISIBLE else GONE
            heading.setTextColor(ink(page.dark))
            empty.visibility=if (page.values.isEmpty()) VISIBLE else GONE
            empty.setTextColor(ink(page.dark))
            tabs.visibility=if (page.showTabs) VISIBLE else GONE
            buttons.forEach { (mode,button) ->
                button.isSelected=mode==page.mode
                button.setTextColor(ink(page.dark))
                button.background=if (button.isSelected) roundedBackground(highlight(page.dark)) else null
            }
            if (list.adapter==null) list.adapter=rows
            else if (previous==null || previous.values!=page.values || previous.dark!=page.dark) rows.notifyDataSetChanged()
            else if (previous.selected!=page.selected) {
                // Arrow keys change the highlight without rebinding the scrolling list.
                for (index in 0 until list.childCount) {
                    highlightRow(list.getChildAt(index),list.firstVisiblePosition+index)
                }
                list.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            }
            if (previous?.mode!=page.mode || previous?.title!=page.title) list.setSelection(maxOf(0,page.selected))
            else if (page.selected>=0 && page.selected !in list.firstVisiblePosition..list.lastVisiblePosition)
                list.setSelection(page.selected)
        }

        private fun highlightRow(row: View, position: Int) {
            row.isActivated=position==current.selected
            row.background=if (row.isActivated) roundedBackground(highlight(current.dark)) else null
        }

        private fun label(size: Float)=TextView(context).apply {
            textSize=size; gravity=Gravity.CENTER_VERTICAL
            includeFontPadding=false; setPadding(dp(8),0,dp(8),0)
            isFocusable=false
        }
        private fun ink(dark: Boolean)=if (dark) Color.rgb(235,241,244) else Color.rgb(24,46,54)
        private fun highlight(dark: Boolean)=if (dark) Color.rgb(47,105,121) else Color.rgb(208,234,244)
    }
}
