package dev.wick.app.ui.components

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.wick.app.ui.theme.LocalSolidGlass
import kotlin.math.roundToInt

internal const val LIQUID_GLASS_FLAT_BEND_EPSILON = 0.001f
internal const val LIQUID_GLASS_TOP_LIGHT_X = -0.3192189f
internal const val LIQUID_GLASS_TOP_LIGHT_Y = -0.9476810f
internal const val LIQUID_GLASS_BOTTOM_BOUNCE_X = 0.2495761f
internal const val LIQUID_GLASS_BOTTOM_BOUNCE_Y = 0.9683552f
internal const val LIQUID_GLASS_UNIFORMS_PER_BUILD = 9
internal const val LIQUID_GLASS_NATIVE_EFFECTS_PER_BUILD = 3

/**
 * Quantized immutable key governing when a native [RenderEffect] + AGSL [RuntimeShader]
 * uniform chain must be rebuilt. Steady-state redraws and scrolls reuse the cached chain
 * with zero native allocations and zero JNI uniform calls.
 */
internal data class LiquidGlassEffectKey(
    val widthPx: Int,
    val heightPx: Int,
    val cornerPx: Float,
    val blurPx: Float,
    val tintArgb: Int,
    val isDark: Boolean,
    val bezelPx: Float = 0f,
    val refractionPx: Float = 0f,
    val chromaticPx: Float = 0f,
    val rimWidthPx: Float = 0f,
    val vibrancy: Float = 1.24f,
)

/**
 * Single-entry memoization cache for a [liquidGlassSurface]'s native RenderEffect chain.
 * Generic over [T] so pure JVM tests can verify hit/miss counts and invalidation without JNI.
 */
internal class LiquidGlassEffectCache<T>(
    private val builder: (LiquidGlassEffectKey) -> T,
) {
    private var lastKey: LiquidGlassEffectKey? = null
    private var cachedEffect: T? = null

    var buildCount: Int = 0
        private set

    fun getOrBuild(key: LiquidGlassEffectKey): T {
        val existing = cachedEffect
        if (existing != null && lastKey == key) {
            return existing
        }
        val built = builder(key)
        lastKey = key
        cachedEffect = built
        buildCount += 1
        return built
    }

    /** Zero-allocation fast path checking primitive fields before allocating a [LiquidGlassEffectKey]. */
    fun getOrBuild(
        widthPx: Int,
        heightPx: Int,
        cornerPx: Float,
        blurPx: Float,
        tintArgb: Int,
        isDark: Boolean,
        bezelPx: Float = 0f,
        refractionPx: Float = 0f,
        chromaticPx: Float = 0f,
        rimWidthPx: Float = 0f,
        vibrancy: Float = 1.24f,
    ): T {
        val existing = cachedEffect
        val prev = lastKey
        if (existing != null && prev != null &&
            prev.widthPx == widthPx &&
            prev.heightPx == heightPx &&
            prev.cornerPx == cornerPx &&
            prev.blurPx == blurPx &&
            prev.tintArgb == tintArgb &&
            prev.isDark == isDark &&
            prev.bezelPx == bezelPx &&
            prev.refractionPx == refractionPx &&
            prev.chromaticPx == chromaticPx &&
            prev.rimWidthPx == rimWidthPx &&
            prev.vibrancy == vibrancy
        ) {
            return existing
        }
        return getOrBuild(
            LiquidGlassEffectKey(
                widthPx = widthPx,
                heightPx = heightPx,
                cornerPx = cornerPx,
                blurPx = blurPx,
                tintArgb = tintArgb,
                isDark = isDark,
                bezelPx = bezelPx,
                refractionPx = refractionPx,
                chromaticPx = chromaticPx,
                rimWidthPx = rimWidthPx,
                vibrancy = vibrancy,
            ),
        )
    }

    fun invalidate() {
        lastKey = null
        cachedEffect = null
    }
}

internal fun shouldRecordBackdrop(
    sdkInt: Int,
    isHardwareAccelerated: Boolean,
    widthPx: Float,
    heightPx: Float,
    enabled: Boolean,
    hasActiveConsumers: Boolean,
): Boolean =
    enabled &&
        hasActiveConsumers &&
        sdkInt >= Build.VERSION_CODES.TIRAMISU &&
        isHardwareAccelerated &&
        widthPx >= 1f &&
        heightPx >= 1f

@Stable
class LiquidBackdropState(val layer: GraphicsLayer) {
    var rootOrigin by mutableStateOf(Offset.Zero)
    private var activeConsumerCount by mutableIntStateOf(0)

    val hasActiveConsumers: Boolean
        get() = activeConsumerCount > 0

    internal fun registerConsumer() {
        activeConsumerCount += 1
    }

    internal fun unregisterConsumer() {
        activeConsumerCount = (activeConsumerCount - 1).coerceAtLeast(0)
    }
}

val LocalLiquidBackdrop = compositionLocalOf<LiquidBackdropState?> { null }

@Composable
fun rememberLiquidBackdropState(): LiquidBackdropState {
    val layer = rememberGraphicsLayer()
    return remember(layer) { LiquidBackdropState(layer) }
}

/**
 * Records the live screen content into a single hardware [GraphicsLayer] with zero double-draw
 * overhead so floating glass controls above it can sample, blur, and optically refract it.
 * Automatically bypasses offscreen FBO recording when disabled, on API 28-32, on software canvases,
 * or when no [liquidGlassSurface] consumer is currently active in the composition.
 */
fun Modifier.liquidBackdropSource(
    state: LiquidBackdropState,
    enabled: Boolean = true,
): Modifier = this
    .onGloballyPositioned { coords ->
        val pos = coords.positionInRoot()
        if (state.rootOrigin != pos) {
            state.rootOrigin = pos
        }
    }
    .drawWithContent {
        if (shouldRecordBackdrop(
                sdkInt = Build.VERSION.SDK_INT,
                isHardwareAccelerated = drawContext.canvas.nativeCanvas.isHardwareAccelerated,
                widthPx = size.width,
                heightPx = size.height,
                enabled = enabled,
                hasActiveConsumers = state.hasActiveConsumers,
            )
        ) {
            state.layer.record {
                this@drawWithContent.drawContent()
            }
            drawLayer(state.layer)
        } else {
            drawContent()
        }
    }

/**
 * Real Android 13+ (API 33+) AGSL Liquid Glass lens refraction + Rec.709 vibrancy + top-lit
 * Fresnel specular rim. Automatically respects [LocalSolidGlass] and gracefully falls back to
 * clean translucent surfaces on API 28-32 or software canvases.
 */
fun Modifier.liquidGlassSurface(
    cornerRadius: Dp,
    tint: Color,
    isDark: Boolean,
    blurRadius: Dp = 18.dp,
    refractionAmount: Dp = 14.dp,
    bezelWidth: Dp = 20.dp,
    chromaticDispersion: Dp = 1.6.dp,
    vibrancy: Float = 1.24f,
    fallbackColor: Color = tint,
): Modifier = composed {
    val backdrop = LocalLiquidBackdrop.current
    val solidGlass = LocalSolidGlass.current
    val density = LocalDensity.current

    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || solidGlass || backdrop == null) {
        return@composed this.drawWithContent {
            drawRect(fallbackColor)
            drawContent()
        }
    }

    DisposableEffect(backdrop) {
        backdrop.registerConsumer()
        onDispose { backdrop.unregisterConsumer() }
    }

    val glassLayer = rememberGraphicsLayer()
    val shader = remember { RuntimeShader(LIQUID_GLASS_AGSL) }
    val effectCache = remember(shader) {
        LiquidGlassEffectCache { key -> buildLiquidGlassEffect(shader, key) }
    }
    var surfaceOrigin by remember { mutableStateOf(Offset.Zero) }

    val blurPx = with(density) { blurRadius.toPx() }
    val refractPx = with(density) { refractionAmount.toPx() }
    val bezelPx = with(density) { bezelWidth.toPx() }
    val chromaPx = with(density) { chromaticDispersion.toPx() }
    val rimWidthPx = with(density) { 2.4.dp.toPx() }
    val cornerPxRequested = with(density) { cornerRadius.toPx() }
    val tintArgb = tint.toArgb()

    this
        .onGloballyPositioned { coords ->
            val pos = coords.positionInRoot()
            if (surfaceOrigin != pos) {
                surfaceOrigin = pos
            }
        }
        .drawWithContent {
            val w = size.width.roundToInt()
            val h = size.height.roundToInt()
            if (w <= 1 || h <= 1 || !drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                drawRect(fallbackColor)
                drawContent()
                return@drawWithContent
            }

            val wf = w.toFloat()
            val hf = h.toFloat()
            val minDim = minOf(wf, hf)
            val effect = effectCache.getOrBuild(
                widthPx = w,
                heightPx = h,
                cornerPx = cornerPxRequested.coerceAtMost(minDim * 0.5f),
                blurPx = blurPx.coerceAtLeast(1f),
                tintArgb = tintArgb,
                isDark = isDark,
                bezelPx = bezelPx.coerceAtMost(minDim * 0.45f),
                refractionPx = refractPx,
                chromaticPx = chromaPx,
                rimWidthPx = rimWidthPx,
                vibrancy = vibrancy,
            )
            glassLayer.clip = true
            if (glassLayer.renderEffect !== effect) {
                glassLayer.renderEffect = effect
            }

            val offsetX = surfaceOrigin.x - backdrop.rootOrigin.x
            val offsetY = surfaceOrigin.y - backdrop.rootOrigin.y
            glassLayer.record(size = IntSize(w, h)) {
                translate(left = -offsetX, top = -offsetY) {
                    drawLayer(backdrop.layer)
                }
            }
            drawLayer(glassLayer)
            drawContent()
        }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun buildLiquidGlassEffect(
    shader: RuntimeShader,
    key: LiquidGlassEffectKey,
): androidx.compose.ui.graphics.RenderEffect {
    val tint = Color(key.tintArgb)
    shader.setFloatUniform("uSize", key.widthPx.toFloat(), key.heightPx.toFloat())
    shader.setFloatUniform("uCornerRadius", key.cornerPx)
    shader.setFloatUniform("uBezelWidth", key.bezelPx)
    shader.setFloatUniform("uRefraction", key.refractionPx)
    shader.setFloatUniform("uChromatic", key.chromaticPx)
    shader.setFloatUniform("uRimWidth", key.rimWidthPx)
    shader.setFloatUniform("uVibrancy", key.vibrancy)
    shader.setFloatUniform("uTint", tint.red, tint.green, tint.blue, tint.alpha)
    shader.setFloatUniform(
        "uRimSpec",
        if (key.isDark) 0.09f else 0.22f,  // ambient rim floor
        if (key.isDark) 0.36f else 0.72f,  // top-left studio specular peak
        if (key.isDark) 0.14f else 0.28f,  // subtle bottom-right bounce
    )

    val blurEffect = RenderEffect.createBlurEffect(
        key.blurPx,
        key.blurPx,
        Shader.TileMode.CLAMP,
    )
    val lensEffect = RenderEffect.createRuntimeShaderEffect(shader, "content")
    return RenderEffect.createChainEffect(lensEffect, blurEffect).asComposeRenderEffect()
}

/**
 * AGSL Optical Liquid Glass shader:
 * - Exact rounded-box / capsule SDF and analytical outward normal
 * - Flat-interior fast-path (bend < 0.001): 1 content.eval() instead of 3 identical fetches
 * - Spherical bezel refraction bending live background pixels along the curved lip
 * - Subtle edge-only chromatic dispersion (R/B split strictly inside the curved bezel)
 * - Rec.709 chroma vibrancy boost so blurred colors stay luminous rather than muddy
 * - Pre-normalized constant studio light vectors + rim-guarded Fresnel specular lip
 */
internal const val LIQUID_GLASS_AGSL = """
uniform shader content;
uniform float2 uSize;
uniform float uCornerRadius;
uniform float uBezelWidth;
uniform float uRefraction;
uniform float uChromatic;
uniform float uRimWidth;
uniform float uVibrancy;
uniform float4 uTint;
uniform float3 uRimSpec;

// Pre-normalized unit studio light vectors (avoids 2x per-pixel normalize() in AGSL)
const float2 kTopLightDir = float2(-0.3192189, -0.9476810);
const float2 kBottomBounceDir = float2(0.2495761, 0.9683552);

float sdRoundedBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

float2 sdNormal(float2 p, float2 b, float r) {
    float2 s = float2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
    float2 q = abs(p) - b + float2(r);
    if (q.x > 0.0 && q.y > 0.0) {
        return s * normalize(q);
    }
    return (q.x > q.y) ? float2(s.x, 0.0) : float2(0.0, s.y);
}

half4 sampleClamped(float2 pos) {
    float2 safe = clamp(pos, float2(1.0), max(uSize - float2(1.0), float2(1.0)));
    return content.eval(safe);
}

half4 main(float2 coord) {
    float2 halfSize = uSize * 0.5;
    float2 p = coord - halfSize;
    float sd = sdRoundedBox(p, halfSize, uCornerRadius);
    float d = max(-sd, 0.0);

    // Smooth spherical bevel curvature: strongest at lip, 0 in center so icons stay razor-sharp
    float edgeT = 1.0 - clamp(d / max(uBezelWidth, 1.0), 0.0, 1.0);
    float bend = edgeT * edgeT * (3.0 - 2.0 * edgeT);

    float2 n = float2(0.0);
    bool hasNormal = false;
    float3 rgb;
    if (bend < 0.001) {
        // Flat interior fast-path: zero displacement & dispersion -> single texture fetch
        rgb = sampleClamped(coord).rgb;
    } else {
        n = sdNormal(p, halfSize, uCornerRadius);
        hasNormal = true;
        float2 disp = -n * (bend * uRefraction);
        // Subtle optical chromatic dispersion strictly inside curved edge bezel
        float2 chromaShift = n * (bend * uChromatic);
        half4 cR = sampleClamped(coord + disp + chromaShift);
        half4 cG = sampleClamped(coord + disp);
        half4 cB = sampleClamped(coord + disp - chromaShift);
        rgb = float3(cR.r, cG.g, cB.b);
    }

    // Rec.709 vibrancy expansion so frosted glass stays jewel-like instead of washed-out grey
    float luma = dot(rgb, float3(0.2126, 0.7152, 0.0722));
    rgb = clamp(float3(luma) + uVibrancy * (rgb - float3(luma)), 0.0, 1.0);

    // Apply smoked/frosted material tint + gentle top-to-bottom depth gradient
    float topGrad = 1.0 - clamp(coord.y / max(uSize.y, 1.0), 0.0, 1.0);
    rgb = mix(rgb, uTint.rgb, uTint.a);
    rgb += float3(1.0) * (topGrad * topGrad * 0.055);

    // Dual-directional Fresnel specular lip (evaluated strictly within uRimWidth)
    if (d < uRimWidth) {
        if (!hasNormal) {
            n = sdNormal(p, halfSize, uCornerRadius);
        }
        float rim = smoothstep(uRimWidth, 0.0, d);
        float topLight = clamp(dot(n, kTopLightDir) * 0.5 + 0.5, 0.0, 1.0);
        float bottomBounce = clamp(dot(n, kBottomBounceDir), 0.0, 1.0);
        float spec = mix(uRimSpec.x, uRimSpec.y, topLight * topLight) + bottomBounce * uRimSpec.z;
        rgb += float3(1.0) * (rim * spec);
    }

    return half4(half3(clamp(rgb, 0.0, 1.0)), 1.0);
}
"""
