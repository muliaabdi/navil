package com.navil.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.navil.android.R

/**
 * Floating rounded pill bottom navigation bar with a dynamically sliding cubic-Bezier concave
 * cradle notch, elevated circular primary FAB displaying the active tab icon in white, and a
 * 5dp active dot indicator tracking the active tab (Band | Navigate | Settings).
 */
class CradledNavBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var onTabSelected: ((Int) -> Unit)? = null

    var selectedTabId: Int = R.id.menu_home
        private set

    private var centerTabVisible: Boolean = true
    private var indicatorPos: Float = 0f // 0f = Band (left), 0.5f = Navigate (center), 1f = Settings (right)
    private var animator: ValueAnimator? = null
    private var hasLaidOut: Boolean = false

    private val dp = resources.displayMetrics.density
    private fun d(value: Float): Float = value * dp

    private val barMarginH = d(24f)
    private val barBottomPad = d(8f)
    private val barHeightPx = d(64f)
    private val barRadiusPx = d(32f)
    private val fabSizePx = d(56f).toInt()
    private val fabGapPx = d(6f)
    private val fabIconSizePx = d(24f).toInt()
    private val slotButtonSizePx = d(48f).toInt()

    private val primaryColor = ContextCompat.getColor(context, R.color.navil_primary)
    private val mutedColor = ContextCompat.getColor(context, R.color.navil_muted)
    private val surfaceColor = ContextCompat.getColor(context, R.color.navil_surface)
    private val borderColor = ContextCompat.getColor(context, R.color.navil_border)

    private val barPath = Path()
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = surfaceColor
        setShadowLayer(d(12f), 0f, d(4f), Color.argb(38, 0, 0, 0))
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = d(1f)
        color = borderColor
    }

    private val barSurfaceView: View
    private val bandButton: ImageView
    private val navButton: ImageView
    private val settingsButton: ImageView
    private val activeFab: FrameLayout
    private val activeFabIcon: ImageView

    init {
        clipChildren = false
        clipToPadding = false
        setWillNotDraw(true)

        barSurfaceView = object : View(context) {
            init {
                setLayerType(LAYER_TYPE_SOFTWARE, null)
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return
                val barTop = h - barHeightPx - barBottomPad
                val barBottom = h - barBottomPad
                val left = barMarginH
                val right = w - barMarginH
                val cx = indicatorCenterX(w)

                buildBarPath(barPath, left, barTop, right, barBottom, cx)
                canvas.drawPath(barPath, barPaint)
                canvas.drawPath(barPath, strokePaint)
            }
        }
        addView(barSurfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        bandButton = createTabButton(
            iconRes = android.R.drawable.stat_sys_data_bluetooth,
            descRes = R.string.nav_home,
            tabId = R.id.menu_home
        )
        addView(bandButton, LayoutParams(slotButtonSizePx, slotButtonSizePx))

        navButton = createTabButton(
            iconRes = android.R.drawable.ic_dialog_map,
            descRes = R.string.nav_map,
            tabId = R.id.menu_navigation
        )
        addView(navButton, LayoutParams(slotButtonSizePx, slotButtonSizePx))

        settingsButton = createTabButton(
            iconRes = android.R.drawable.ic_menu_preferences,
            descRes = R.string.nav_settings,
            tabId = R.id.menu_band
        )
        addView(settingsButton, LayoutParams(slotButtonSizePx, slotButtonSizePx))

        activeFabIcon = ImageView(context).apply {
            setImageResource(iconResForTab(selectedTabId))
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        activeFab = FrameLayout(context).apply {
            contentDescription = descForTab(selectedTabId)
            isClickable = true
            isFocusable = true
            elevation = d(6f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(primaryColor)
            }
            addView(activeFabIcon, LayoutParams(fabIconSizePx, fabIconSizePx, Gravity.CENTER))
            setOnClickListener { selectTab(selectedTabId, notify = true) }
        }
        addView(activeFab, LayoutParams(fabSizePx, fabSizePx))

        indicatorPos = targetPosForTab(selectedTabId)
        updateTabIconVisuals()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = d(102f).toInt()
        val hSpec = MeasureSpec.makeMeasureSpec(desiredHeight, MeasureSpec.EXACTLY)
        super.onMeasure(widthMeasureSpec, hSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = (right - left).toFloat()
        val h = (bottom - top).toFloat()
        if (w <= 0f || h <= 0f) return

        val barTop = h - barHeightPx - barBottomPad
        val barCenterY = barTop + barHeightPx * 0.5f - d(2f)
        val halfBtn = slotButtonSizePx * 0.5f

        val leftCx = tabCenterX(w, 0f)
        val midCx = tabCenterX(w, 0.5f)
        val rightCx = tabCenterX(w, 1f)

        bandButton.layout(
            (leftCx - halfBtn).toInt(),
            (barCenterY - halfBtn).toInt(),
            (leftCx + halfBtn).toInt(),
            (barCenterY + halfBtn).toInt()
        )
        navButton.layout(
            (midCx - halfBtn).toInt(),
            (barCenterY - halfBtn).toInt(),
            (midCx + halfBtn).toInt(),
            (barCenterY + halfBtn).toInt()
        )
        settingsButton.layout(
            (rightCx - halfBtn).toInt(),
            (barCenterY - halfBtn).toInt(),
            (rightCx + halfBtn).toInt(),
            (barCenterY + halfBtn).toInt()
        )

        positionFab(w, h)
        hasLaidOut = true
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    fun selectTab(tabId: Int, notify: Boolean = false) {
        if (tabId == R.id.menu_navigation && !centerTabVisible) return
        val changed = selectedTabId != tabId
        selectedTabId = tabId
        val target = targetPosForTab(tabId)

        if (!hasLaidOut || width == 0) {
            animator?.cancel()
            indicatorPos = target
            updateTabIconVisuals()
            barSurfaceView.invalidate()
        } else if (changed || kotlin.math.abs(indicatorPos - target) > 0.001f) {
            animateTo(target)
        } else {
            updateTabIconVisuals()
        }

        if (notify) onTabSelected?.invoke(tabId)
    }

    fun setCenterTabVisible(visible: Boolean) {
        if (centerTabVisible == visible) return
        centerTabVisible = visible
        navButton.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible && selectedTabId == R.id.menu_navigation) {
            selectedTabId = R.id.menu_home
            indicatorPos = 0f
        }
        updateTabIconVisuals()
        if (hasLaidOut && width > 0) {
            positionFab(width.toFloat(), height.toFloat())
        }
        barSurfaceView.invalidate()
    }

    private fun animateTo(targetPos: Float) {
        animator?.cancel()
        updateTabIconVisuals()
        animator = ValueAnimator.ofFloat(indicatorPos, targetPos).apply {
            duration = 260L
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                indicatorPos = anim.animatedValue as Float
                if (width > 0 && height > 0) {
                    positionFab(width.toFloat(), height.toFloat())
                }
                barSurfaceView.invalidate()
            }
            start()
        }
    }

    private fun positionFab(w: Float, h: Float) {
        val cx = indicatorCenterX(w)
        val halfFab = fabSizePx * 0.5f
        val barTop = h - barHeightPx - barBottomPad
        // Elevate FAB so it cradles cleanly inside the concave notch above the bar.
        val fabBottom = barTop + d(38f)
        val fabTop = fabBottom - fabSizePx
        activeFab.layout(
            (cx - halfFab).toInt(),
            fabTop.toInt(),
            (cx + halfFab).toInt(),
            fabBottom.toInt()
        )
    }

    private fun updateTabIconVisuals() {
        activeFabIcon.setImageResource(iconResForTab(selectedTabId))
        activeFab.contentDescription = descForTab(selectedTabId)

        // Hide the in-bar icon directly under the elevated active FAB; keep inactive icons muted.
        bandButton.alpha = if (selectedTabId == R.id.menu_home) 0f else 1f
        navButton.alpha = if (!centerTabVisible || selectedTabId == R.id.menu_navigation) 0f else 1f
        settingsButton.alpha = if (selectedTabId == R.id.menu_band) 0f else 1f

        bandButton.imageTintList = ColorStateList.valueOf(mutedColor)
        navButton.imageTintList = ColorStateList.valueOf(mutedColor)
        settingsButton.imageTintList = ColorStateList.valueOf(mutedColor)
    }

    private fun targetPosForTab(tabId: Int): Float = when (tabId) {
        R.id.menu_home -> 0f
        R.id.menu_band -> 1f
        else -> 0.5f
    }

    private fun indicatorCenterX(w: Float): Float = tabCenterX(w, indicatorPos)

    private fun tabCenterX(w: Float, pos: Float): Float {
        val left = barMarginH
        val right = w - barMarginH
        val barWidth = right - left
        val r = barRadiusPx.coerceAtMost(barHeightPx * 0.5f)
        val notchRadius = fabSizePx * 0.5f + fabGapPx
        val shoulder = notchRadius * 1.38f
        // Leave full symmetric shoulder clearance inside the flat top edge on both sides.
        val minOffset = (r + shoulder).coerceAtMost(barWidth * 0.30f)
        val leftCx = left + minOffset
        val rightCx = right - minOffset
        return leftCx + (rightCx - leftCx) * pos.coerceIn(0f, 1f)
    }

    private fun buildBarPath(
        path: Path,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cx: Float
    ) {
        path.reset()
        val r = barRadiusPx.coerceAtMost((bottom - top) * 0.5f)
        val notchRadius = fabSizePx * 0.5f + fabGapPx
        val notchDepth = notchRadius * 0.86f
        val shoulder = notchRadius * 1.38f

        // Clamp notch span inside the flat top segment so rounded pill corners never kink.
        val flatLeft = left + r
        val flatRight = right - r
        val notchLeft = (cx - shoulder).coerceAtLeast(flatLeft)
        val notchRight = (cx + shoulder).coerceAtMost(flatRight)

        path.moveTo(flatLeft, top)
        if (notchLeft > flatLeft) {
            path.lineTo(notchLeft, top)
        }
        // Smooth concave cubic-Bezier cradle curving around the active FAB.
        path.cubicTo(
            notchLeft + (cx - notchLeft) * 0.34f, top,
            cx - notchRadius * 0.88f, top + notchDepth,
            cx, top + notchDepth
        )
        path.cubicTo(
            cx + notchRadius * 0.88f, top + notchDepth,
            notchRight - (notchRight - cx) * 0.34f, top,
            notchRight, top
        )
        if (notchRight < flatRight) {
            path.lineTo(flatRight, top)
        }
        path.quadTo(right, top, right, top + r)
        path.lineTo(right, bottom - r)
        path.quadTo(right, bottom, right - r, bottom)
        path.lineTo(flatLeft, bottom)
        path.quadTo(left, bottom, left, bottom - r)
        path.lineTo(left, top + r)
        path.quadTo(left, top, flatLeft, top)
        path.close()
    }

    private fun createTabButton(iconRes: Int, descRes: Int, tabId: Int): ImageView =
        ImageView(context).apply {
            setImageResource(iconRes)
            contentDescription = context.getString(descRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isClickable = true
            isFocusable = true
            val pad = d(12f).toInt()
            setPadding(pad, pad, pad, pad)
            setOnClickListener { selectTab(tabId, notify = true) }
        }

    private fun iconResForTab(tabId: Int): Int = when (tabId) {
        R.id.menu_home -> android.R.drawable.stat_sys_data_bluetooth
        R.id.menu_band -> android.R.drawable.ic_menu_preferences
        else -> android.R.drawable.ic_dialog_map
    }

    private fun descForTab(tabId: Int): String = context.getString(
        when (tabId) {
            R.id.menu_home -> R.string.nav_home
            R.id.menu_band -> R.string.nav_settings
            else -> R.string.nav_map
        }
    )
}
