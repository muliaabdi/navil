package com.navil.android.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * LinearLayout bottom sheet with 1:1 finger-tracked vertical expansion ([expansionFraction] 0..1),
 * VelocityTracker flick snapping, and normal tap passthrough to child buttons.
 */
class PullUpSheetLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    var targetExpandedHeightPx: Float = 260f * resources.displayMetrics.density
    var canCollapse: () -> Boolean = { true }
    var onBeforeExpand: (() -> Unit)? = null
    var onExpansionChanged: ((Float) -> Unit)? = null
    var onSettled: ((Boolean) -> Unit)? = null

    var expansionFraction: Float = 0f
        private set

    val isExpanded: Boolean
        get() = expansionFraction >= 0.5f

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val minFlickVelocityPxPerSec = 450f

    private var startRawX = 0f
    private var startRawY = 0f
    private var startFraction = 0f
    private var isDragging = false
    private var expandPrepared = false
    private var animator: ValueAnimator? = null
    private var velocityTracker: VelocityTracker? = null

    fun toggleExpanded() {
        setExpanded(!isExpanded, animate = true)
    }

    fun setExpanded(expanded: Boolean, animate: Boolean = true) {
        val target = if (expanded) 1f else 0f
        if (expanded && expansionFraction <= 0.001f) {
            onBeforeExpand?.invoke()
            expandPrepared = true
        }
        if (!animate) {
            animator?.cancel()
            expansionFraction = target
            expandPrepared = expanded
            onExpansionChanged?.invoke(target)
            onSettled?.invoke(expanded)
            return
        }
        animateTo(target)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetVelocityTracker()
                velocityTracker = VelocityTracker.obtain()
                addScreenSpaceEvent(ev)
                startRawX = ev.rawX
                startRawY = ev.rawY
                startFraction = expansionFraction
                isDragging = false
                expandPrepared = expansionFraction > 0.001f
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                addScreenSpaceEvent(ev)
                val upward = startRawY - ev.rawY
                val downward = ev.rawY - startRawY
                val dx = abs(ev.rawX - startRawX)
                val shouldExpandDrag = expansionFraction < 0.999f && upward > touchSlop && upward > dx
                val shouldCollapseDrag = expansionFraction > 0.001f && downward > touchSlop && downward > dx && canCollapse()
                if (shouldExpandDrag || shouldCollapseDrag) {
                    animator?.cancel()
                    isDragging = true
                    if (shouldExpandDrag && !expandPrepared) {
                        onBeforeExpand?.invoke()
                        expandPrepared = true
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                recycleVelocityTracker()
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        }
        addScreenSpaceEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animator?.cancel()
                startRawX = event.rawX
                startRawY = event.rawY
                startFraction = expansionFraction
                isDragging = false
                expandPrepared = expansionFraction > 0.001f
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                isDragging = true
                val span = targetExpandedHeightPx.coerceAtLeast(1f)
                val upward = startRawY - event.rawY
                val next = (startFraction + upward / span).coerceIn(0f, 1f)
                if (next > 0.001f && !expandPrepared) {
                    onBeforeExpand?.invoke()
                    expandPrepared = true
                }
                if (next != expansionFraction) {
                    expansionFraction = next
                    onExpansionChanged?.invoke(next)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val tracker = velocityTracker
                tracker?.computeCurrentVelocity(1000)
                val yVel = tracker?.yVelocity ?: 0f
                recycleVelocityTracker()
                isDragging = false

                val target = when {
                    yVel < -minFlickVelocityPxPerSec -> 1f
                    yVel > minFlickVelocityPxPerSec -> 0f
                    startFraction < 0.5f -> if (expansionFraction >= 0.35f) 1f else 0f
                    else -> if (expansionFraction <= 0.65f) 0f else 1f
                }
                animateTo(target)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        recycleVelocityTracker()
        super.onDetachedFromWindow()
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        if (abs(expansionFraction - target) < 0.001f) {
            expansionFraction = target
            expandPrepared = target >= 0.5f
            onExpansionChanged?.invoke(target)
            onSettled?.invoke(target >= 0.5f)
            return
        }
        animator = ValueAnimator.ofFloat(expansionFraction, target).apply {
            duration = 220L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { anim ->
                val value = anim.animatedValue as Float
                expansionFraction = value
                onExpansionChanged?.invoke(value)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        val expanded = target >= 0.5f
                        expandPrepared = expanded
                        onSettled?.invoke(expanded)
                    }
                }
            })
            start()
        }
    }

    /** Record screen-space coordinates so resizing the sheet never distorts flick velocity. */
    private fun addScreenSpaceEvent(ev: MotionEvent) {
        val copy = MotionEvent.obtain(ev)
        copy.offsetLocation(ev.rawX - ev.x, ev.rawY - ev.y)
        velocityTracker?.addMovement(copy)
        copy.recycle()
    }

    private fun resetVelocityTracker() {
        velocityTracker?.clear()
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
