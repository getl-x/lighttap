package cn.lighttap.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class DashboardPage {
    HOME, PLANS, SPECIAL, SETTINGS, ACTIONS, RULES, READINESS, VISIT_PARAMETERS, VISIT_RECORDS,
    DEBUG; // A saved Activity from the previous build can still contain this enum value.

    val root: DashboardPage get() = when (this) {
        ACTIONS, RULES, DEBUG -> HOME
        READINESS, VISIT_PARAMETERS, VISIT_RECORDS -> SPECIAL
        else -> this
    }
}

internal enum class DashboardGlyph { HOME, LIST, CASE, SETTINGS, TIMER, TARGET, CHECK, HISTORY, HOUSE }

@Composable
fun LightTapTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme(
        primary = Color(0xFFB8C8FF), onPrimary = Color(0xFF172956),
        primaryContainer = Color(0xFF263451), onPrimaryContainer = Color(0xFFDCE5FF),
        secondary = Color(0xFFA4DCC0), tertiary = Color(0xFFF1C77F),
        background = Color(0xFF141923), onBackground = Color(0xFFEEF2FA),
        surface = Color(0xFF1D2330), onSurface = Color(0xFFEEF2FA),
        surfaceVariant = Color(0xFF2B3445), onSurfaceVariant = Color(0xFFBDC8DB),
        surfaceContainer = Color(0xFF232A38), surfaceContainerHigh = Color(0xFF2B3445),
        outline = Color(0xFF8D9AB1), outlineVariant = Color(0xFF3C4960),
        error = Color(0xFFFFB4AA), onError = Color(0xFF5A120D),
    ) else lightColorScheme(
        primary = Color(LightTapColors.PRIMARY), onPrimary = Color.White,
        primaryContainer = Color(0xFFEBF0FF), onPrimaryContainer = Color(0xFF223B85),
        secondary = Color(LightTapColors.SUCCESS), tertiary = Color(0xFF765014),
        background = Color(LightTapColors.CANVAS), onBackground = Color(LightTapColors.INK),
        surface = Color.White, onSurface = Color(LightTapColors.INK),
        surfaceVariant = Color(0xFFF0F3F9), onSurfaceVariant = Color(LightTapColors.MUTED),
        surfaceContainer = Color(0xFFF3F5FA), surfaceContainerHigh = Color(0xFFECF0F7),
        outline = Color(0xFF748198), outlineVariant = Color(0xFFD8E0EF),
        error = Color(LightTapColors.ERROR), onError = Color.White,
    )
    MaterialTheme(
        colorScheme = colors,
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(20.dp)),
        content = content,
    )
}

@Composable
internal fun DashboardHeader(serviceReady: Boolean, onBack: (() -> Unit)?, onBrandTap: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val brandTap by rememberUpdatedState(onBrandTap)
    val brandInteraction = remember { MutableInteractionSource() }
    Surface(color = colors.surface) {
        Column(Modifier.fillMaxWidth().statusBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onBack != null) TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("返回") }
                Row(
                    Modifier.weight(1f).heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(32.dp).background(colors.primaryContainer, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                        DashboardIcon(DashboardGlyph.TARGET, colors.primary, Modifier.size(18.dp))
                    }
                    Text(
                        "轻点",
                        modifier = Modifier.clip(RoundedCornerShape(4.dp))
                            .indication(brandInteraction, ripple(bounded = true, color = colors.primary))
                            .pointerInput(brandInteraction) {
                                awaitEachGesture {
                                    // Compose may target small touch areas from outside their layout bounds.
                                    fun insideTitle(position: Offset) =
                                        position.x >= 0f && position.x < size.width &&
                                            position.y >= 0f && position.y < size.height

                                    val down = awaitFirstDown()
                                    if (!insideTitle(down.position)) return@awaitEachGesture
                                    down.consume()
                                    val press = PressInteraction.Press(down.position)
                                    brandInteraction.tryEmit(press)
                                    var tapped = false
                                    try {
                                        val up = waitForUpOrCancellation()
                                        if (up != null && insideTitle(up.position)) {
                                            up.consume()
                                            tapped = true
                                        }
                                    } finally {
                                        brandInteraction.tryEmit(
                                            if (tapped) PressInteraction.Release(press) else PressInteraction.Cancel(press),
                                        )
                                    }
                                    if (tapped) brandTap()
                                }
                            },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
                val textColor = if (serviceReady) colors.secondary else colors.tertiary
                Row(
                    Modifier.background(colors.surfaceVariant, CircleShape).padding(horizontal = 9.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(6.dp).background(textColor, CircleShape))
                    Text(if (serviceReady) "点击服务已开启" else "点击服务未开启", color = textColor, style = MaterialTheme.typography.labelSmall)
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
}

@Composable
internal fun DashboardNavigation(page: DashboardPage, unlocked: Boolean, navigate: (DashboardPage) -> Unit, debugging: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp).selectableGroup()) {
                DashboardDestination("工作台", DashboardGlyph.HOME, DashboardPage.HOME, page, navigate, Modifier.weight(1f))
                DashboardDestination("方案", DashboardGlyph.LIST, DashboardPage.PLANS, page, navigate, Modifier.weight(1f))
                if (unlocked) DashboardDestination(if (debugging) "调试" else "专用",
                    DashboardGlyph.CASE, DashboardPage.SPECIAL, page, navigate, Modifier.weight(1f))
                DashboardDestination("设置", DashboardGlyph.SETTINGS, DashboardPage.SETTINGS, page, navigate, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DashboardDestination(
    label: String, glyph: DashboardGlyph, destination: DashboardPage, active: DashboardPage,
    navigate: (DashboardPage) -> Unit, modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val selected = active.root == destination
    val ink = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
    Column(
        modifier.heightIn(min = 51.dp).clip(RoundedCornerShape(12.dp))
            .selectable(selected, role = Role.Tab, onClick = { navigate(destination) }).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(width = 44.dp, height = 25.dp).background(if (selected) colors.primaryContainer else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center) { DashboardIcon(glyph, ink) }
        Text(label, color = ink, style = MaterialTheme.typography.labelSmall, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
    }
}

@Composable
internal fun PageHeading(title: String, subtitle: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        if (subtitle != null) Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun DashboardLink(glyph: DashboardGlyph, title: String, detail: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(35.dp).background(colors.surfaceVariant, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            DashboardIcon(glyph, colors.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Text("›", color = colors.onSurfaceVariant, fontSize = 22.sp)
    }
}

@Composable
internal fun RunCard(showTarget: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.primaryContainer,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Box(Modifier.fillMaxWidth()) {
            if (showTarget) Canvas(Modifier.align(Alignment.TopEnd).size(136.dp).padding(end = 16.dp, top = 6.dp)) {
                val center = Offset(size.width * .58f, size.height * .45f)
                for (ring in 1..4) {
                    drawCircle(colors.primary.copy(alpha = .23f - ring * .035f), radius = size.width * .11f * ring, center = center, style = Stroke(1.dp.toPx()))
                }
                drawCircle(colors.primary.copy(alpha = .38f), radius = 3.dp.toPx(), center = center)
            }
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        }
    }
}

@Composable
internal fun RunCardStatus(label: String) {
    val tint = MaterialTheme.colorScheme.onPrimaryContainer
    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(tint, CircleShape))
        Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

@Composable
internal fun DashboardIcon(glyph: DashboardGlyph, color: Color, modifier: Modifier = Modifier.size(18.dp)) {
    Canvas(modifier) {
        val stroke = 1.5.dp.toPx()
        fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
        fun line(x: Float, y: Float, endX: Float, endY: Float) {
            drawLine(color, point(x, y), point(endX, endY), stroke, StrokeCap.Round)
        }
        fun box(x: Float, y: Float, width: Float, height: Float) {
            drawRoundRect(color, point(x, y), Size(size.width * width, size.height * height),
                CornerRadius(stroke), style = Stroke(stroke))
        }
        when (glyph) {
            DashboardGlyph.HOME -> {
                box(.12f, .12f, .27f, .27f); box(.61f, .12f, .27f, .27f)
                box(.12f, .61f, .27f, .27f); box(.61f, .61f, .27f, .27f)
            }
            DashboardGlyph.LIST, DashboardGlyph.SETTINGS -> {
                for (index in 0..2) {
                    val y = .23f + index * .27f
                    if (glyph == DashboardGlyph.LIST) {
                        drawCircle(color, stroke * .66f, point(.16f, y))
                        line(.35f, y, .86f, y)
                    } else {
                        val knob = if (index == 1) .62f else .37f
                        line(.13f, y, knob - .14f, y); line(knob + .14f, y, .87f, y)
                        drawCircle(color, size.width * .12f, point(knob, y), style = Stroke(stroke))
                    }
                }
            }
            DashboardGlyph.CASE -> { box(.12f, .31f, .76f, .52f); box(.38f, .15f, .24f, .16f); line(.14f, .54f, .86f, .54f) }
            DashboardGlyph.TIMER, DashboardGlyph.HISTORY, DashboardGlyph.TARGET -> {
                drawCircle(color, size.width * .36f, style = Stroke(stroke))
                if (glyph == DashboardGlyph.TARGET) drawCircle(color, stroke * 1.45f) else {
                    line(.50f, .31f, .50f, .52f); line(.50f, .52f, .65f, .62f)
                    if (glyph == DashboardGlyph.TIMER) line(.38f, .04f, .62f, .04f)
                }
            }
            DashboardGlyph.CHECK -> { box(.12f, .12f, .76f, .76f); line(.30f, .50f, .44f, .64f); line(.44f, .64f, .71f, .35f) }
            DashboardGlyph.HOUSE -> {
                line(.10f, .47f, .50f, .13f); line(.50f, .13f, .90f, .47f)
                line(.23f, .39f, .23f, .86f); line(.77f, .39f, .77f, .86f); line(.23f, .86f, .77f, .86f)
                box(.44f, .62f, .13f, .24f)
            }
        }
    }
}
