package io.github.user03715910.dualkey.ime

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.animation.Animation
import android.view.animation.TranslateAnimation
import android.widget.ViewFlipper
import kotlin.math.abs

/** Swipes between two history lists while leaving vertical drags to the open list. */
internal class ClipboardPager(context: Context): ViewFlipper(context) {
    private enum class Axis { UNDECIDED, HORIZONTAL, VERTICAL }
    private val touchSlop=ViewConfiguration.get(context).scaledTouchSlop
    private var axis=Axis.UNDECIDED
    private var downX=0f
    private var downY=0f
    var onPageSelected: (Int)->Unit={}

    init {
        // An empty history page still accepts a swipe.
        isClickable=true
        setAnimateFirstView(false)
    }

    fun selectPage(index: Int) {
        if (index !in 0 until childCount || index==displayedChild) return
        val direction=if (index>displayedChild) 1f else -1f
        inAnimation=slide(direction,0f)
        outAnimation=slide(0f,-direction)
        displayedChild=index
        onPageSelected(index)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                axis=Axis.UNDECIDED
                downX=event.x
                downY=event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (axis==Axis.UNDECIDED) {
                    val dx=abs(event.x-downX)
                    val dy=abs(event.y-downY)
                    if (dx>touchSlop || dy>touchSlop) {
                        axis=if (dx>dy) Axis.HORIZONTAL else Axis.VERTICAL
                        if (axis==Axis.HORIZONTAL) {
                            // Cancel the row's pending tap before consuming the horizontal drag.
                            MotionEvent.obtain(event).also { cancel ->
                                cancel.action=MotionEvent.ACTION_CANCEL
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                            }
                        }
                    }
                }
                if (axis==Axis.HORIZONTAL) return true
            }
            MotionEvent.ACTION_UP -> if (axis==Axis.HORIZONTAL) {
                val dx=event.x-downX
                if (abs(dx)>=maxOf(touchSlop*2,width/8)) {
                    selectPage(displayedChild+if (dx<0) 1 else -1)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> if (axis==Axis.HORIZONTAL) return true
        }
        return super.dispatchTouchEvent(event)
    }

    private fun slide(from: Float,to: Float) =
        TranslateAnimation(Animation.RELATIVE_TO_SELF,from,Animation.RELATIVE_TO_SELF,to,
            Animation.RELATIVE_TO_SELF,0f,Animation.RELATIVE_TO_SELF,0f).apply { duration=180L }
}
