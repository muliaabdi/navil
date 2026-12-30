package com.navil.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.navil.android.R

/**
 * Floating pill bottom navigation bar: icon + label per tab, with a solid ink pill that slides
 * behind the active tab (Band | Navigate | Settings).
 */
class PillNavBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var onTabSelected: ((Int) -> Unit)? = null

    var selectedTabId: Int = R.id.menu_home
        private set

    private class Tab(val id: Int, val view: LinearLayout, val icon: ImageView, val label: TextView)

    private val dp = resources.displayMetrics.density
    private fun d(value: Float): Int = (value * dp).toInt()

    private val inkColor = ContextCompat.getColor(context, R.color.navil_ink)
    private val onInkColor = ContextCompat.getColor(context, R.color.navil_on_ink)

    private val indicator = View(context).apply { background = pill(inkColor) }
    private val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val tabs = listOf(
        createTab(R.id.menu_home, R.drawable.ic_nav_band, R.string.nav_home),
        createTab(R.id.menu_navigation, R.drawable.ic_nav_map, R.string.nav_map),
        createTab(R.id.menu_band, R.drawable.ic_nav_settings, R.string.nav_settings)
    )

    init {
        clipChildren = false
        clipToPadding = false
        setPadding(d(20f), d(8f), d(20f), d(8f))

        val bar = FrameLayout(context).apply {
            background = pill(ContextCompat.getColor(context, R.color.navil_navbar_fill)).apply {
                setStroke(d(4f), ContextCompat.getColor(context, R.color.navil_navbar_ring))
            }
            elevation = d(6f).toFloat()
            setPadding(d(8f), d(8f), d(8f), d(8f))
        }
        tabs.forEach { row.addView(it.view, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)) }
        bar.addView(indicator, LayoutParams(0, LayoutParams.MATCH_PARENT))
        bar.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, d(64f)))

        // Tab widths are only known after layout, and change when the center tab is hidden.
        row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { placeIndicator(animate = false) } }
        updateTabVisuals()
    }

    fun selectTab(tabId: Int, notify: Boolean = false) {
        val tab = tabs.firstOrNull { it.id == tabId } ?: return
        if (tab.view.visibility != View.VISIBLE) return
        val changed = selectedTabId != tabId
        selectedTabId = tabId
        updateTabVisuals()
        if (changed) placeIndicator(animate = true)
        if (notify) onTabSelected?.invoke(tabId)
    }

    fun setCenterTabVisible(visible: Boolean) {
        val center = tabs.first { it.id == R.id.menu_navigation }
        center.view.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible && selectedTabId == R.id.menu_navigation) {
            selectedTabId = R.id.menu_home
        }
        updateTabVisuals()
    }

    private fun placeIndicator(animate: Boolean) {
        val target = tabs.first { it.id == selectedTabId }.view
        if (target.width == 0) return
        if (indicator.layoutParams.width != target.width) {
            indicator.layoutParams = indicator.layoutParams.apply { width = target.width }
        }
        indicator.animate().cancel()
        if (animate) {
            indicator.animate()
                .translationX(target.left.toFloat())
                .setDuration(260L)
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
        } else {
            indicator.translationX = target.left.toFloat()
        }
    }

    private fun updateTabVisuals() {
        tabs.forEach { tab ->
            val active = tab.id == selectedTabId
            val color = if (active) onInkColor else inkColor
            tab.view.isSelected = active
            tab.icon.imageTintList = ColorStateList.valueOf(color)
            tab.label.setTextColor(color)
        }
    }

    private fun createTab(tabId: Int, iconRes: Int, labelRes: Int): Tab {
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val label = TextView(context).apply {
            setText(labelRes)
            // Font scale is capped so three labels still fit side by side.
            val scale = resources.configuration.fontScale.coerceAtMost(1.15f)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f * scale)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        val view = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            addView(icon, LinearLayout.LayoutParams(d(20f), d(20f)).apply { marginEnd = d(6f) })
            addView(label)
            setOnClickListener { selectTab(tabId, notify = true) }
        }
        return Tab(tabId, view, icon, label)
    }

    private fun pill(fill: Int) = GradientDrawable().apply {
        cornerRadius = 999f * dp
        setColor(fill)
    }
}
