package com.navil.android.ui

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * LinearLayout container that passes normal taps to child buttons while intercepting upward
 * drags to expand ([onPullUp]) and downward drags to collapse ([onPullDown]) when [canCollapse].
 */
class PullUpSheetLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    var onPullUp: (() -> Unit)? = null
    var onPullDown: (() -> Unit)? = null
    var isExpanded: Boolean = false
    var canCollapse: () -> Boolean = { true }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val triggerThresholdPx = 32f * density
    private val maxVisualDragPx = 36f * density

    private var startRawX = 0f
    private var startRawY = 0f
    private var dragDirection = 0 // 1 = upward (expand), -1 = downward (collapse), 0 = none

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startRawX = ev.rawX
                startRawY = ev.rawY
                dragDirection = 0
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val upward = startRawY - ev.rawY
                val downward = ev.rawY - startRawY
                val dx = abs(ev.rawX - startRawX)
                if (!isExpanded && upward > touchSlop && upward > dx) {
                    dragDirection = 1
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                if (isExpanded && downward > touchSlop && downward > dx && canCollapse()) {
                    dragDirection = -1
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragDirection = 0
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startRawX = event.rawX
                startRawY = event.rawY
                dragDirection = 0
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val upward = startRawY - event.rawY
                val downward = event.rawY - startRawY
                if (!isExpanded && upward > 0f) {
                    dragDirection = 1
                    translationY = (-upward).coerceAtLeast(-maxVisualDragPx)
                } else if (isExpanded && downward > 0f && canCollapse()) {
                    dragDirection = -1
                    translationY = downward.coerceAtMost(maxVisualDragPx)
                } else {
                    translationY = 0f
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val upward = startRawY - event.rawY
                val downward = event.rawY - startRawY
                val dir = dragDirection
                dragDirection = 0
                animate().translationY(0f).setDuration(180L).start()
                if (dir == 1 && upward >= triggerThresholdPx) {
                    onPullUp?.invoke()
                } else if (dir == -1 && downward >= triggerThresholdPx) {
                    onPullDown?.invoke()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragDirection = 0
                animate().translationY(0f).setDuration(180L).start()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
