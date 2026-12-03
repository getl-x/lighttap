package cn.lighttap.app

import android.content.res.ColorStateList
import android.graphics.Color as NativeColor
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

object LightTapColors {
    const val INK = 0xFF182235.toInt()
    const val PRIMARY = 0xFF2D50C4.toInt()
    const val MUTED = 0xFF4F5D73.toInt()
    const val CANVAS = 0xFFF5F7FB.toInt()
    const val SUCCESS = 0xFF23664D.toInt()
    const val WARNING = 0xFF8A5A00.toInt()
    const val ERROR = 0xFFB42318.toInt()
    const val OVERLAY = 0xFF1E2738.toInt()
    const val OVERLAY_SECONDARY = 0xFF39455D.toInt()
    const val OVERLAY_ACCENT = 0xFFB8C8FF.toInt()
    const val MARKER_ENDPOINT = 0xFF53617D.toInt()
    const val OVERLAY_SUCCESS = 0xFFAFE3C6.toInt()
    const val OVERLAY_WARNING = 0xFFFFD991.toInt()
    const val OVERLAY_ERROR = 0xFFFFBEAA.toInt()
}

fun ComponentActivity.enableLightTapEdgeToEdge() = enableEdgeToEdge(
    statusBarStyle = SystemBarStyle.auto(NativeColor.TRANSPARENT, NativeColor.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.auto(0xF2FFFFFF.toInt(), 0xFF1D2330.toInt()),
)

internal fun Button.applyLightTapStyle(primary: Boolean = false, destructive: Boolean = false) {
    val color = when {
        destructive -> LightTapColors.ERROR
        primary -> LightTapColors.OVERLAY_ACCENT
        else -> LightTapColors.OVERLAY_SECONDARY
    }
    val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
    val fill = ColorStateList(states, intArrayOf(0xFF323D50.toInt(), color))
    backgroundTintList = null
    background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), GradientDrawable().apply {
        cornerRadius = 10 * resources.displayMetrics.density
        setColor(fill)
    }, null)
    setTextColor(ColorStateList(states, intArrayOf(0xFFB9C3D6.toInt(), if (primary && !destructive) LightTapColors.INK else NativeColor.WHITE)))
    minWidth = 0; minimumWidth = 0
    minHeight = kotlin.math.ceil(48 * resources.displayMetrics.density).toInt()
    minimumHeight = minHeight
    setPadding(4, 0, 4, 0)
}
