package dev.wick.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.wick.app.ui.theme.BentoTone
import dev.wick.app.ui.theme.Feel
import dev.wick.app.ui.theme.LocalMotionPreset
import dev.wick.app.ui.theme.WickMotion
import dev.wick.app.ui.theme.kelvinOrbColors
import dev.wick.app.ui.theme.rememberFeel
import dev.wick.app.ui.theme.wickColors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Artefact-style tactile spring press modifier (sinks cleanly under finger and rebounds). */
fun Modifier.springPressable(
    isCard: Boolean = false,
    onClick: () -> Unit,
): Modifier = composed {
    val motion = LocalMotionPreset.current
    val feel = rememberFeel()
    var pressed by remember { mutableStateOf(false) }
    val pressSpec = remember { WickMotion.settle<Float>() }
    val releaseSpec = remember(motion) { WickMotion.pop(motion) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) {
            if (isCard) WickMotion.cardPressScale(motion) else WickMotion.pressScale(motion)
        } else {
            1f
        },
        animationSpec = if (pressed) pressSpec else releaseSpec,
        label = "pressScale",
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .pointerInput(Unit) {
            while (true) {
                awaitPointerEventScope {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        pressed = false
                    }
                }
            }
        }
        .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
        ) {
            feel(Feel.TAP)
            onClick()
        }
}

@Composable
fun GlassCircleButton(
    glyph: WickGlyph,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    containerColor: Color? = null,
    iconTint: Color? = null,
) {
    val c = wickColors
    val bg = containerColor ?: c.chip
    val fg = iconTint ?: c.ink
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, c.glassBorder, CircleShape)
            .springPressable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        WickIcon(glyph = glyph, tint = fg, size = (size * 0.44f))
    }
}

internal data class GlowingOrbCacheKey(
    val widthPx: Int,
    val heightPx: Int,
    val power: Boolean,
    val warmArgb: Int,
    val deepArgb: Int,
    val energyMilli: Int,
    val insetPx: Int,
)

internal class GlowingOrbDrawCache<T>(
    private val builder: (GlowingOrbCacheKey) -> T,
) {
    private var lastKey: GlowingOrbCacheKey? = null
    private var cached: T? = null

    var buildCount: Int = 0
        private set

    fun getOrBuild(key: GlowingOrbCacheKey): T {
        val existing = cached
        if (existing != null && lastKey == key) {
            return existing
        }
        val built = builder(key)
        lastKey = key
        cached = built
        buildCount += 1
        return built
    }

    fun getOrBuild(
        widthPx: Int,
        heightPx: Int,
        power: Boolean,
        warmArgb: Int,
        deepArgb: Int,
        energyMilli: Int,
        insetPx: Int,
    ): T {
        val existing = cached
        val prev = lastKey
        if (existing != null && prev != null &&
            prev.widthPx == widthPx &&
            prev.heightPx == heightPx &&
            prev.power == power &&
            prev.warmArgb == warmArgb &&
            prev.deepArgb == deepArgb &&
            prev.energyMilli == energyMilli &&
            prev.insetPx == insetPx
        ) {
            return existing
        }
        return getOrBuild(
            GlowingOrbCacheKey(
                widthPx = widthPx,
                heightPx = heightPx,
                power = power,
                warmArgb = warmArgb,
                deepArgb = deepArgb,
                energyMilli = energyMilli,
                insetPx = insetPx,
            ),
        )
    }
}

private data class GlowingOrbDrawBundle(
    val center: Offset,
    val radius: Float,
    val auraBrush: Brush? = null,
    val auraRadius: Float = 0f,
    val bodyBrush: Brush? = null,
    val highlightBrush: Brush? = null,
    val highlightCenter: Offset = Offset.Zero,
    val highlightRadius: Float = 0f,
    val rimBrush: Brush? = null,
    val arcTopLeft: Offset = Offset.Zero,
    val arcSize: Size = Size.Zero,
    val offBrush: Brush? = null,
)

@Composable
fun GlowingOrb(
    power: Boolean,
    kelvin: Int,
    modifier: Modifier = Modifier,
    size: Dp = 66.dp,
    rgb: Triple<Int, Int, Int>? = null,
) {
    val (targetWarm, targetDeep) = if (rgb != null) {
        val base = Color(
            red = rgb.first.coerceIn(0, 255),
            green = rgb.second.coerceIn(0, 255),
            blue = rgb.third.coerceIn(0, 255),
        )
        val darkened = Color(
            red = (base.red * 0.58f).coerceIn(0f, 1f),
            green = (base.green * 0.58f).coerceIn(0f, 1f),
            blue = (base.blue * 0.58f).coerceIn(0f, 1f),
            alpha = 1f,
        )
        base to darkened
    } else {
        kelvinOrbColors(kelvin)
    }
    val warm by animateColorAsState(targetWarm, tween(340), label = "orbWarm")
    val deep by animateColorAsState(targetDeep, tween(340), label = "orbDeep")
    val motion = LocalMotionPreset.current
    val density = LocalDensity.current
    val scale by animateFloatAsState(
        targetValue = if (power) 1f else 0.90f,
        animationSpec = WickMotion.pop(motion),
        label = "orbScale",
    )
    val alpha by animateFloatAsState(
        targetValue = if (power) 1f else 0.36f,
        animationSpec = WickMotion.settle(),
        label = "orbAlpha",
    )
    val glowEnergy by animateFloatAsState(
        targetValue = if (power) 1f else 0f,
        animationSpec = WickMotion.settle(),
        label = "orbEnergy",
    )
    val rimStroke = remember(density) {
        Stroke(width = with(density) { 1.6.dp.toPx() }, cap = StrokeCap.Round)
    }
    val insetPx = remember(density) { with(density) { 2.dp.toPx() } }
    val drawCache = remember {
        GlowingOrbDrawCache { key ->
            val wf = key.widthPx.toFloat()
            val hf = key.heightPx.toFloat()
            val center = Offset(wf / 2f, hf / 2f)
            val r = (minOf(wf, hf) / 2f).coerceAtLeast(1f)
            if (key.power) {
                val warmColor = Color(key.warmArgb)
                val deepColor = Color(key.deepArgb)
                val energy = key.energyMilli / 1000f
                val auraRadius = r * (1.54f + 0.10f * energy)
                val highlightCenter = Offset(center.x - r * 0.22f, center.y - r * 0.24f)
                val highlightRadius = r * 0.52f
                val inset = key.insetPx.toFloat()
                val arcSpan = ((r - inset) * 2f).coerceAtLeast(1f)
                GlowingOrbDrawBundle(
                    center = center,
                    radius = r,
                    auraBrush = Brush.radialGradient(
                        colors = listOf(
                            warmColor.copy(alpha = 0.42f + 0.10f * energy),
                            warmColor.copy(alpha = 0.14f),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = auraRadius,
                    ),
                    auraRadius = auraRadius,
                    bodyBrush = Brush.radialGradient(
                        colors = listOf(Color.White, warmColor, deepColor),
                        center = Offset(center.x - r * 0.26f, center.y - r * 0.30f),
                        radius = r * 1.18f,
                    ),
                    highlightBrush = Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.55f + 0.12f * energy),
                            Color.Transparent,
                        ),
                        center = highlightCenter,
                        radius = highlightRadius,
                    ),
                    highlightCenter = highlightCenter,
                    highlightRadius = highlightRadius,
                    rimBrush = Brush.linearGradient(
                        colors = listOf(Color.White.copy(alpha = 0.65f), Color.Transparent),
                        start = Offset(center.x - r * 0.7f, center.y - r * 0.7f),
                        end = Offset(center.x + r * 0.4f, center.y + r * 0.2f),
                    ),
                    arcTopLeft = Offset(center.x - r + inset, center.y - r + inset),
                    arcSize = Size(arcSpan, arcSpan),
                )
            } else {
                GlowingOrbDrawBundle(
                    center = center,
                    radius = r,
                    offBrush = Brush.radialGradient(
                        colors = listOf(Color(0xFF64748B), Color(0xFF273142)),
                        center = Offset(center.x - r * 0.2f, center.y - r * 0.2f),
                        radius = r,
                    ),
                )
            }
        }
    }

    Canvas(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            },
    ) {
        val w = this.size.width.roundToInt()
        val h = this.size.height.roundToInt()
        if (w <= 0 || h <= 0) return@Canvas

        val bundle = drawCache.getOrBuild(
            widthPx = w,
            heightPx = h,
            power = power,
            warmArgb = if (power) warm.toArgb() else 0,
            deepArgb = if (power) deep.toArgb() else 0,
            energyMilli = if (power) (glowEnergy * 1000f).roundToInt() else 0,
            insetPx = insetPx.roundToInt(),
        )
        if (power) {
            bundle.auraBrush?.let { aura ->
                drawCircle(
                    brush = aura,
                    radius = bundle.auraRadius,
                    center = bundle.center,
                )
            }
            bundle.bodyBrush?.let { body ->
                drawCircle(
                    brush = body,
                    radius = bundle.radius,
                    center = bundle.center,
                )
            }
            bundle.highlightBrush?.let { highlight ->
                drawCircle(
                    brush = highlight,
                    radius = bundle.highlightRadius,
                    center = bundle.highlightCenter,
                )
            }
            bundle.rimBrush?.let { rim ->
                drawArc(
                    brush = rim,
                    startAngle = 205f,
                    sweepAngle = 95f,
                    useCenter = false,
                    topLeft = bundle.arcTopLeft,
                    size = bundle.arcSize,
                    style = rimStroke,
                )
            }
        } else {
            bundle.offBrush?.let { off ->
                drawCircle(
                    brush = off,
                    radius = bundle.radius,
                    center = bundle.center,
                )
            }
        }
    }
}

/** Smoothly animated integer readout with tabular numerals (zero jitter during transitions). */
@Composable
fun AnimatedNumberText(
    value: Int,
    suffix: String = "",
    color: Color,
    fontSize: androidx.compose.ui.unit.TextUnit,
    fontWeight: FontWeight = FontWeight.ExtraBold,
    modifier: Modifier = Modifier,
) {
    val animated by animateIntAsState(
        targetValue = value,
        animationSpec = WickMotion.settle(),
        label = "animNum",
    )
    Text(
        text = "$animated$suffix",
        color = color,
        style = TextStyle(fontFeatureSettings = "tnum"),
        fontSize = fontSize,
        fontWeight = fontWeight,
        modifier = modifier,
    )
}

@Composable
fun ExpressiveBentoTile(
    tone: BentoTone,
    glyph: WickGlyph,
    title: String,
    subtitle: String,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 108.dp,
    dimWhenInactive: Boolean = false,
    trailingIndicator: @Composable BoxScope.() -> Unit = {},
) {
    val c = wickColors
    val motion = LocalMotionPreset.current
    val borderColor by animateColorAsState(
        targetValue = if (isActive) tone.accent else tone.border,
        animationSpec = WickMotion.settle(),
        label = "tileBorder",
    )
    val activeGlow by animateFloatAsState(
        targetValue = if (isActive) 1f else 0f,
        animationSpec = WickMotion.settle(),
        label = "tileActiveGlow",
    )
    val badgeScale by animateFloatAsState(
        targetValue = if (isActive) 1.08f else 1f,
        animationSpec = WickMotion.pop(motion),
        label = "tileBadgeScale",
    )
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = modifier
            .heightIn(min = minHeight)
            .alpha(if (dimWhenInactive && !isActive) 0.58f else 1f)
            .clip(shape)
            .background(tone.container)
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        if (c.isDark) Color.White.copy(alpha = 0.05f + 0.05f * activeGlow)
                        else Color.White.copy(alpha = 0.45f),
                        tone.accent.copy(alpha = 0.14f * activeGlow),
                    ),
                ),
            )
            .border(if (isActive) 1.5.dp else 1.dp, borderColor, shape)
            .springPressable(isCard = true, onClick = onClick)
            .padding(14.dp),
    ) {
        // Subtle sculptural corner motif (gently brightens when active)
        WickIcon(
            glyph = glyph,
            tint = tone.accent.copy(alpha = (if (c.isDark) 0.14f else 0.11f) + 0.10f * activeGlow),
            size = 58.dp,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = 10.dp, y = 12.dp)
                .graphicsLayer {
                    rotationZ = -8f + 4f * activeGlow
                    scaleX = 1f + 0.06f * activeGlow
                    scaleY = 1f + 0.06f * activeGlow
                },
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .graphicsLayer {
                            scaleX = badgeScale
                            scaleY = badgeScale
                        }
                        .clip(RoundedCornerShape(11.dp))
                        .background(
                            if (isActive) tone.accent.copy(alpha = if (c.isDark) 0.22f else 0.18f)
                            else if (c.isDark) Color(0x18FFFFFF) else Color(0xB8FFFFFF),
                        )
                        .border(1.dp, if (c.isDark) Color(0x24FFFFFF) else Color(0x140F172A), RoundedCornerShape(11.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    WickIcon(glyph = glyph, tint = tone.accent, size = 19.dp)
                }
                Box { trailingIndicator() }
            }

            Spacer(Modifier.height(12.dp))

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    color = c.ink,
                    fontSize = 15.5.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    color = c.inkSoft,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Full-width horizontal lamp card for 1-lamp rooms or trailing odd lamps (no half-empty grid voids). */
@Composable
fun SingleLampHeroCard(
    tone: BentoTone,
    glyph: WickGlyph,
    title: String,
    subtitle: String,
    isOn: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 92.dp,
) {
    val c = wickColors
    val borderColor by animateColorAsState(
        targetValue = if (isOn) tone.accent else c.cardBorder,
        animationSpec = WickMotion.settle(),
        label = "singleLampBorder",
    )
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .alpha(if (isOn) 1f else 0.68f)
            .clip(shape)
            .background(tone.container)
            .border(1.5.dp, borderColor, shape)
            .springPressable(isCard = true, onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        WickIcon(
            glyph = glyph,
            tint = tone.accent.copy(alpha = if (c.isDark) 0.12f else 0.10f),
            size = 54.dp,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = 8.dp, y = 12.dp),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (c.isDark) Color(0x18FFFFFF) else Color(0xB8FFFFFF))
                    .border(1.dp, if (c.isDark) Color(0x22FFFFFF) else Color(0x140F172A), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                WickIcon(glyph = glyph, tint = tone.accent, size = 22.dp)
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = title,
                        color = c.ink,
                        fontSize = 16.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (isOn) c.mint else Color(0xFF64748B)),
                    )
                }
                Text(
                    text = subtitle,
                    color = c.inkSoft,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            SemanticSwitch(
                checked = isOn,
                activeColor = tone.accent,
                onCheckedChange = { onToggle() },
            )
        }
    }
}

/** Semantic colored toggle switch matching each card's accent color (never uniform blue). */
@Composable
fun SemanticSwitch(
    checked: Boolean,
    activeColor: Color,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = wickColors
    val motion = LocalMotionPreset.current
    val feel = rememberFeel()
    val trackColor by animateColorAsState(
        targetValue = if (checked) activeColor else c.track,
        animationSpec = WickMotion.settle(),
        label = "switchTrack",
    )
    val thumbOffset by animateFloatAsState(
        targetValue = if (checked) 20f else 0f,
        animationSpec = WickMotion.pop(motion),
        label = "switchThumb",
    )
    Box(
        modifier = modifier
            .size(width = 52.dp, height = 44.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Switch,
            ) {
                feel(Feel.TOGGLE)
                onCheckedChange(!checked)
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(50.dp)
                .height(30.dp)
                .clip(CircleShape)
                .background(trackColor)
                .padding(3.dp),
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Color.White),
            )
        }
    }
}

/** High-contrast primary CTA pill (Bone-White on Dark, Obsidian on Light). */
@Composable
fun PrimaryActionPill(
    label: String,
    glyph: WickGlyph,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = wickColors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(50.dp)
            .alpha(if (enabled) 1f else 0.55f)
            .clip(CircleShape)
            .background(c.actionBg)
            .springPressable(onClick = { if (enabled) onClick() }),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WickIcon(glyph = glyph, tint = c.actionInk, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            color = c.actionInk,
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
        )
    }
}

/** Exact 270-degree Bedroom arc dial with tip dot mathematically anchored to sweep end. */
@Composable
fun BrightnessArcDial(
    brightness: Int,
    kelvin: Int,
    power: Boolean,
    modifier: Modifier = Modifier,
    rgb: Triple<Int, Int, Int>? = null,
    onBrightnessChange: ((Int) -> Unit)? = null,
) {
    val c = wickColors
    val feel = rememberFeel()
    val (warm, _) = kelvinOrbColors(kelvin)
    val activeColor = if (rgb != null) {
        Color(
            red = rgb.first.coerceIn(0, 255),
            green = rgb.second.coerceIn(0, 255),
            blue = rgb.third.coerceIn(0, 255),
        )
    } else {
        warm
    }
    val pct = if (power) brightness.coerceIn(0, 100) else 0
    val animatedPct by animateFloatAsState(
        targetValue = pct.toFloat(),
        animationSpec = WickMotion.settle(),
        label = "dialPct",
    )
    val currentOnBrightnessChange by rememberUpdatedState(onBrightnessChange)
    var lastBucket by remember { mutableIntStateOf(brightness.coerceIn(1, 100) / 5) }

    fun handlePointer(pos: Offset, width: Float, height: Float) {
        val dx = pos.x - (width / 2f)
        val dy = pos.y - (height * 0.54f)
        if (dx * dx + dy * dy < 16f) return
        var deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        if (deg < 0f) deg += 360f
        val adjusted = if (deg < 135f) deg + 360f else deg
        val clampedDeg = when {
            adjusted <= 405f -> adjusted
            adjusted < 450f -> 405f
            else -> 135f
        }
        val fraction = ((clampedDeg - 135f) / 270f).coerceIn(0f, 1f)
        val newPct = (fraction * 100f).roundToInt().coerceIn(1, 100)
        val bucket = newPct / 5
        if (bucket != lastBucket) {
            lastBucket = bucket
            feel(Feel.TICK)
        }
        currentOnBrightnessChange?.invoke(newPct)
    }

    val interactiveModifier = if (onBrightnessChange != null) {
        Modifier
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    handlePointer(offset, size.width.toFloat(), size.height.toFloat())
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { offset ->
                        handlePointer(offset, size.width.toFloat(), size.height.toFloat())
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        handlePointer(change.position, size.width.toFloat(), size.height.toFloat())
                    },
                )
            }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(182.dp, 160.dp)
            .then(interactiveModifier),
        contentAlignment = Alignment.Center,
    ) {
        val currentTrackColor = rememberUpdatedState(c.track)
        val currentArcColor = rememberUpdatedState(if (power) activeColor else activeColor.copy(alpha = 0.25f))
        val currentAnimatedPct = rememberUpdatedState(animatedPct)
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val strokePx = 13.dp.toPx()
                    val radius = (size.minDimension / 2f) - strokePx
                    val center = Offset(size.width / 2f, size.height * 0.54f)
                    val topLeft = Offset(center.x - radius, center.y - radius)
                    val arcSize = Size(radius * 2f, radius * 2f)
                    val arcStroke = Stroke(width = strokePx, cap = StrokeCap.Round)
                    val outerDotR = 10.dp.toPx()
                    val innerDotR = 7.dp.toPx()
                    onDrawBehind {
                        val livePct = currentAnimatedPct.value
                        drawArc(
                            color = currentTrackColor.value,
                            startAngle = 135f,
                            sweepAngle = 270f,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = arcStroke,
                        )
                        val sweep = (livePct / 100f * 270f).coerceAtLeast(2f)
                        drawArc(
                            color = currentArcColor.value,
                            startAngle = 135f,
                            sweepAngle = sweep,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = arcStroke,
                        )
                        val rad = Math.toRadians((135f + (livePct / 100f) * 270f).toDouble())
                        val tip = Offset(
                            x = center.x + (radius * cos(rad)).toFloat(),
                            y = center.y + (radius * sin(rad)).toFloat(),
                        )
                        drawCircle(color = Color(0xFF0B0E17), radius = outerDotR, center = tip)
                        drawCircle(color = Color.White, radius = innerDotR, center = tip)
                    }
                },
        )

        Column(
            modifier = Modifier.offset(y = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "${if (power) brightness else 0}%",
                color = c.ink,
                style = TextStyle(fontFeatureSettings = "tnum"),
                fontSize = 36.sp,
                fontWeight = FontWeight.ExtraBold,
            )
            Text(
                text = "$kelvin K",
                color = c.inkSoft,
                style = TextStyle(fontFeatureSettings = "tnum"),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (onBrightnessChange != null) {
                Text(
                    text = "Drag dial",
                    color = c.inkMuted,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
