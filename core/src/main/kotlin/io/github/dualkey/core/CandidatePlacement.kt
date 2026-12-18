package io.github.dualkey.core

/** Placement in *one display's* screen coordinates. Window-origin translation is applied only by the caller. */
object CandidatePlacement {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right-left
        val height get() = bottom-top
        fun clip(to: Box): Box? = Box(maxOf(left,to.left),maxOf(top,to.top),
            minOf(right,to.right),minOf(bottom,to.bottom)).takeIf { it.left<it.right && it.top<it.bottom }
    }
    enum class Source { CARET, EDITOR, FALLBACK }
    enum class Side { ABOVE, BELOW, UNANCHORED }
    data class Plan(val bounds: Box, val source: Source, val side: Side, val showTabs: Boolean, val showTitle: Boolean)

    fun place(safe: Box, caret: Box?, editor: Box?, width: Int, minimumWidth: Int,
        row: Int, rows: Int, chromePadding: Int, tabs: Int, title: Int, gap: Int,
        allowUnanchored: Boolean): Plan? {
        if (safe.width<minimumWidth || safe.height<row+chromePadding || row<=0) return null
        val w=minOf(width,safe.width)
        if (w<minimumWidth) return null
        val field=editor?.clip(safe)
        // Reject a stale caret outside its current editor (e.g. scrolling/rebinding).
        val cursor=if (editor==null) caret?.clip(safe) else field?.let { caret?.clip(it) }
        val min=row+chromePadding
        val body=rows.coerceIn(1,7)*row
        val ideal=body+chromePadding+tabs+title
        val useful=minOf(rows.coerceIn(1,2)*row+chromePadding,ideal)
        fun anchored(box: Box, source: Source): Plan? {
            val above=box.top-safe.top-gap
            val below=safe.bottom-box.bottom-gap
            val side=when {
                above>=useful -> Side.ABOVE
                below>=useful -> Side.BELOW
                above>=min -> Side.ABOVE
                below>=min -> Side.BELOW
                else -> return null
            }
            val available=if (side==Side.ABOVE) above else below
            val showTabs=tabs>0 && available>=min+tabs
            val shownTabs=if (showTabs) tabs else 0
            val showTitle=available>=min+shownTabs+title
            val h=minOf(available,body+chromePadding+shownTabs+(if (showTitle) title else 0))
            val x=(cursor?.left ?: box.left).coerceIn(safe.left,safe.right-w)
            val y=if (side==Side.ABOVE) box.top-gap-h else box.bottom+gap
            return Plan(Box(x,y,x+w,y+h),source,side,showTabs,showTitle)
        }
        // Keep short input boxes legible top-to-bottom; use the insertion x if available.
        if (field!=null && field.height<=3*row)
            anchored(field,if (cursor!=null) Source.CARET else Source.EDITOR)?.let { return it }
        cursor?.let { anchored(it,Source.CARET)?.let { plan -> return plan } }
        field?.let { anchored(it,Source.EDITOR)?.let { plan -> return plan } }
        // Never guess an external position from a phone caret or off-screen bounds.
        if (!allowUnanchored || (caret!=null || editor!=null) && cursor==null && field==null) return null
        val showTabs=tabs>0 && safe.height>=min+tabs
        val shownTabs=if (showTabs) tabs else 0
        val showTitle=safe.height>=min+shownTabs+title
        val h=minOf(safe.height,body+chromePadding+shownTabs+(if (showTitle) title else 0))
        return Plan(Box(safe.left,safe.top,safe.left+w,safe.top+h),Source.FALLBACK,Side.UNANCHORED,showTabs,showTitle)
    }
}
