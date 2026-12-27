package dev.wick.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import dev.wick.app.ui.theme.WickMotion
import dev.wick.app.ui.theme.wickColors
import kotlin.math.roundToInt

internal data class SkyHaloCacheKey(
    val widthPx: Int,
    val heightPx: Int,
    val ambientArgb: Int,
    val intensityMilli: Int,
    val isDark: Boolean,
)

internal class SkyHaloBrushCache<T>(
    private val builder: (SkyHaloCacheKey) -> T,
) {
    private var lastKey: SkyHaloCacheKey? = null
    private var cached: T? = null

    var buildCount: Int = 0
        private set

    fun getOrBuild(key: SkyHaloCacheKey): T {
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
        ambientArgb: Int,
        intensityMilli: Int,
        isDark: Boolean,
    ): T {
        val existing = cached
        val prev = lastKey
        if (existing != null && prev != null &&
            prev.widthPx == widthPx &&
            prev.heightPx == heightPx &&
            prev.ambientArgb == ambientArgb &&
            prev.intensityMilli == intensityMilli &&
            prev.isDark == isDark
        ) {
            return existing
        }
        return getOrBuild(
            SkyHaloCacheKey(
                widthPx = widthPx,
                heightPx = heightPx,
                ambientArgb = ambientArgb,
                intensityMilli = intensityMilli,
                isDark = isDark,
            ),
        )
    }
}

internal fun skyAmbientIntensityTarget(
    ambientPower: Boolean,
    ambientBrightness: Int,
): Float = if (ambientPower) {
    0.45f + 0.55f * (ambientBrightness.coerceIn(0, 100) / 100f)
} else {
    0f
}

private data class SkyHaloDrawData(
    val brush: Brush?,
    val center: Offset,
    val radius: Float,
)

/**
 * Living obsidian/daylight ground with a state-driven ambient lamp halo and concentric
 * light-wave architectural rings. Smoothly expands and settles on power, color, kelvin,
 * or brightness transitions — then rests cleanly at 0 FPS when idle so LTPO panels and
 * the Liquid Glass backdrop layer incur zero idle GPU burn.
 */
@Composable
fun SkyBackground(
    modifier: Modifier = Modifier,
    ambientColor: Color? = null,
    ambientPower: Boolean = false,
    ambientBrightness: Int = 100,
    content: @Composable BoxScope.() -> Unit,
) {
    val c = wickColors
    val animatedAmbient by animateColorAsState(
        targetValue = if (ambientPower && ambientColor != null) ambientColor else Color.Transparent,
        animationSpec = tween(durationMillis = 520),
        label = "skyAmbientHalo",
    )
    val ambientIntensity by animateFloatAsState(
        targetValue = skyAmbientIntensityTarget(ambientPower, ambientBrightness),
        animationSpec = WickMotion.settle(),
        label = "skyAmbientIntensity",
    )

    // Hoisted draw primitives: zero Stroke / PathEffect / Brush allocations during steady-state draws
    val strokeThin = remember { Stroke(width = 1.2f) }
    val strokeDashed = remember {
        Stroke(width = 1.1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 14f)))
    }
    val haloCache = remember {
        SkyHaloBrushCache { key ->
            val wf = key.widthPx.toFloat()
            val hf = key.heightPx.toFloat()
            val intensity = key.intensityMilli / 1000f
            val ambient = Color(key.ambientArgb)
            val peakAlpha = (if (key.isDark) 0.16f else 0.10f) *
                (0.86f + 0.14f * intensity) *
                ambient.alpha
            val haloCenter = Offset(wf * 0.5f, hf * 0.13f)
            val haloRadius = wf * (0.86f + 0.06f * intensity)
            val brush = if (peakAlpha > 0.001f && haloRadius > 0.5f) {
                Brush.radialGradient(
                    colors = listOf(
                        ambient.copy(alpha = peakAlpha),
                        ambient.copy(alpha = peakAlpha * 0.35f),
                        Color.Transparent,
                    ),
                    center = haloCenter,
                    radius = haloRadius,
                )
            } else {
                null
            }
            SkyHaloDrawData(brush = brush, center = haloCenter, radius = haloRadius)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(c.ground),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width.roundToInt()
            val h = size.height.roundToInt()
            if (w <= 0 || h <= 0) return@Canvas

            val intensity = ambientIntensity
            val halo = haloCache.getOrBuild(
                widthPx = w,
                heightPx = h,
                ambientArgb = animatedAmbient.toArgb(),
                intensityMilli = (intensity * 1000f).roundToInt(),
                isDark = c.isDark,
            )
            halo.brush?.let { brush ->
                drawCircle(
                    brush = brush,
                    radius = halo.radius,
                    center = halo.center,
                )
            }

            val origin = Offset(size.width * 0.30f, size.height * 0.26f)
            val secondary = Offset(size.width * 0.84f, size.height * 0.80f)
            val ringScale = 1f + 0.018f * intensity
            val ringTint = if (intensity > 0.01f && animatedAmbient.alpha > 0.05f) {
                c.motifStroke.copy(alpha = c.motifStroke.alpha * (1f + 0.35f * intensity))
            } else {
                c.motifStroke
            }

            drawCircle(ringTint, radius = size.width * 0.26f * ringScale, center = origin, style = strokeThin)
            drawCircle(ringTint.copy(alpha = ringTint.alpha * 0.72f), radius = size.width * 0.48f * ringScale, center = origin, style = strokeDashed)
            drawCircle(ringTint.copy(alpha = ringTint.alpha * 0.52f), radius = size.width * 0.72f * ringScale, center = origin, style = strokeThin)
            drawCircle(ringTint.copy(alpha = ringTint.alpha * 0.35f), radius = size.width * 0.98f * ringScale, center = origin, style = strokeDashed)

            drawCircle(c.motifStroke.copy(alpha = c.motifStroke.alpha * 0.45f), radius = size.width * 0.36f, center = secondary, style = strokeThin)
            drawCircle(c.motifStroke.copy(alpha = c.motifStroke.alpha * 0.25f), radius = size.width * 0.60f, center = secondary, style = strokeThin)

            drawLine(c.motifStroke.copy(alpha = c.motifStroke.alpha * 0.28f), Offset(0f, origin.y), Offset(size.width, origin.y), strokeWidth = 1f)
            drawLine(c.motifStroke.copy(alpha = c.motifStroke.alpha * 0.28f), Offset(origin.x, 0f), Offset(origin.x, size.height), strokeWidth = 1f)
        }
        content()
    }
}
