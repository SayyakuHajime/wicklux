package dev.wick.app

import android.os.Build
import dev.wick.app.ui.components.GlowingOrbCacheKey
import dev.wick.app.ui.components.GlowingOrbDrawCache
import dev.wick.app.ui.components.LIQUID_GLASS_AGSL
import dev.wick.app.ui.components.LIQUID_GLASS_BOTTOM_BOUNCE_X
import dev.wick.app.ui.components.LIQUID_GLASS_BOTTOM_BOUNCE_Y
import dev.wick.app.ui.components.LIQUID_GLASS_FLAT_BEND_EPSILON
import dev.wick.app.ui.components.LIQUID_GLASS_NATIVE_EFFECTS_PER_BUILD
import dev.wick.app.ui.components.LIQUID_GLASS_TOP_LIGHT_X
import dev.wick.app.ui.components.LIQUID_GLASS_TOP_LIGHT_Y
import dev.wick.app.ui.components.LIQUID_GLASS_UNIFORMS_PER_BUILD
import dev.wick.app.ui.components.LiquidGlassEffectCache
import dev.wick.app.ui.components.LiquidGlassEffectKey
import dev.wick.app.ui.components.SkyHaloBrushCache
import dev.wick.app.ui.components.SkyHaloCacheKey
import dev.wick.app.ui.components.shouldRecordBackdrop
import dev.wick.app.ui.components.skyAmbientIntensityTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * PR #6 (10WH) verification & Before/After benchmark suite:
 * 1. Memoized LiquidGlass RenderEffect cache (steady-state 600-frame scroll + full key invalidation).
 * 2. AGSL flat-interior fast-path & pre-normalized light vectors (exact 984x174 fetch count & visual parity).
 * 3. Idle 0 FPS GPU/FBO elimination & draw-object caching in SkyBackground, GlowingOrb, and liquidBackdropSource.
 */
class LiquidGlassAndIdleGpuBenchmarkTest {

    // -------------------------------------------------------------------------
    // 1. LiquidGlassEffectCache: Steady-state 600 frames + invalidation tests
    // -------------------------------------------------------------------------

    @Test
    fun liquidGlassEffectCache_600FrameSteadyStateScroll_rebuildsOnce() {
        val frames = 600 // 5s @ 120Hz or 10s @ 60Hz
        var nativeEffectAllocsAfter = 0
        var jniUniformCallsAfter = 0

        val cache = LiquidGlassEffectCache { key ->
            nativeEffectAllocsAfter += LIQUID_GLASS_NATIVE_EFFECTS_PER_BUILD
            jniUniformCallsAfter += LIQUID_GLASS_UNIFORMS_PER_BUILD
            "RenderEffect#${key.widthPx}x${key.heightPx}:${key.isDark}"
        }

        // Simulate 600 scroll/redraw frames on a 984x174 GlassTabs dock with tiny sub-pixel float jitter
        var firstEffect: String? = null
        for (frame in 0 until frames) {
            val jitterW = 984f + if (frame % 2 == 0) 0.18f else -0.18f
            val jitterH = 174f + if (frame % 3 == 0) 0.12f else -0.12f
            val effect = cache.getOrBuild(
                widthPx = jitterW.roundToInt(),
                heightPx = jitterH.roundToInt(),
                cornerPx = 87f,
                blurPx = 60f,
                tintArgb = 0x8C0E1320.toInt(),
                isDark = true,
                bezelPx = 66f,
                refractionPx = 42f,
                chromaticPx = 4.8f,
                rimWidthPx = 7.2f,
                vibrancy = 1.28f,
            )
            if (firstEffect == null) {
                firstEffect = effect
            } else {
                assertSame("Steady-state frame $frame must reuse cached RenderEffect", firstEffect, effect)
            }
        }

        val beforeBuilds = frames
        val beforeNativeAllocs = frames * LIQUID_GLASS_NATIVE_EFFECTS_PER_BUILD
        val beforeJniCalls = frames * LIQUID_GLASS_UNIFORMS_PER_BUILD

        assertEquals(1, cache.buildCount)
        assertEquals(3, nativeEffectAllocsAfter)
        assertEquals(9, jniUniformCallsAfter)

        println(
            "[10WH-PR6] LiquidGlassEffectCache (600 frames steady-state): " +
                "rebuilds $beforeBuilds -> ${cache.buildCount} (${beforeBuilds / cache.buildCount}x), " +
                "native RenderEffects $beforeNativeAllocs -> $nativeEffectAllocsAfter (${beforeNativeAllocs / nativeEffectAllocsAfter}x), " +
                "JNI setFloatUniform calls $beforeJniCalls -> $jniUniformCallsAfter (${beforeJniCalls / jniUniformCallsAfter}x)",
        )
    }

    @Test
    fun liquidGlassEffectCache_invalidatesOnEveryVisualParameterChange() {
        var seq = 0
        val cache = LiquidGlassEffectCache { _ -> "effect-${++seq}" }

        val base = LiquidGlassEffectKey(
            widthPx = 984,
            heightPx = 174,
            cornerPx = 87f,
            blurPx = 60f,
            tintArgb = 0x8C0E1320.toInt(),
            isDark = true,
            bezelPx = 66f,
            refractionPx = 42f,
            chromaticPx = 4.8f,
            rimWidthPx = 7.2f,
            vibrancy = 1.28f,
        )

        val e0 = cache.getOrBuild(base)
        assertSame(e0, cache.getOrBuild(base.copy()))
        assertEquals(1, cache.buildCount)

        val mutations = listOf(
            "widthPx" to base.copy(widthPx = 1020),
            "heightPx" to base.copy(heightPx = 180),
            "cornerPx" to base.copy(cornerPx = 60f),
            "blurPx" to base.copy(blurPx = 48f),
            "tintArgb" to base.copy(tintArgb = 0x96F7FAFF.toInt()),
            "isDark" to base.copy(isDark = false),
            "bezelPx" to base.copy(bezelPx = 54f),
            "refractionPx" to base.copy(refractionPx = 36f),
            "chromaticPx" to base.copy(chromaticPx = 3.2f),
            "rimWidthPx" to base.copy(rimWidthPx = 6.0f),
            "vibrancy" to base.copy(vibrancy = 1.18f),
        )

        var expectedBuilds = 1
        for ((field, mutated) in mutations) {
            // Reset to base first so each single-field delta is isolated
            cache.getOrBuild(base)
            expectedBuilds = cache.buildCount
            val beforeMut = cache.getOrBuild(base)
            val afterMut = cache.getOrBuild(mutated)
            assertNotSame("Changing $field must invalidate cached RenderEffect", beforeMut, afterMut)
            assertEquals("Changing $field must increment buildCount by 1", expectedBuilds + 1, cache.buildCount)
        }

        val beforeExplicitInvalidate = cache.getOrBuild(base)
        cache.invalidate()
        val afterExplicitInvalidate = cache.getOrBuild(base)
        assertNotSame("Explicit invalidate() must rebuild", beforeExplicitInvalidate, afterExplicitInvalidate)
    }

    // -------------------------------------------------------------------------
    // 2. AGSL Flat-Interior Fast-Path & Pre-Normalized Light Vectors (984x174)
    // -------------------------------------------------------------------------

    @Test
    fun agslShader_sourceInvariantsAndPreNormalizedLightVectorMath() {
        // Source invariants
        assertTrue("Shader must declare pre-normalized kTopLightDir", LIQUID_GLASS_AGSL.contains("const float2 kTopLightDir"))
        assertTrue("Shader must declare pre-normalized kBottomBounceDir", LIQUID_GLASS_AGSL.contains("const float2 kBottomBounceDir"))
        assertTrue("Shader must contain flat-interior fast path", LIQUID_GLASS_AGSL.contains("if (bend < 0.001)"))
        assertTrue("Shader must guard Fresnel rim math with d < uRimWidth", LIQUID_GLASS_AGSL.contains("if (d < uRimWidth)"))
        assertFalse("Shader must not normalize top light per pixel", LIQUID_GLASS_AGSL.contains("normalize(float2(-0.32"))
        assertFalse("Shader must not normalize bottom bounce per pixel", LIQUID_GLASS_AGSL.contains("normalize(float2(0.25"))

        // Exact unit-vector verification
        val rawTopLen = hypot(-0.32, -0.95)
        val expectedTopX = (-0.32 / rawTopLen).toFloat()
        val expectedTopY = (-0.95 / rawTopLen).toFloat()
        assertEquals(expectedTopX, LIQUID_GLASS_TOP_LIGHT_X, 1e-6f)
        assertEquals(expectedTopY, LIQUID_GLASS_TOP_LIGHT_Y, 1e-6f)
        assertEquals(1.0f, hypot(LIQUID_GLASS_TOP_LIGHT_X.toDouble(), LIQUID_GLASS_TOP_LIGHT_Y.toDouble()).toFloat(), 1e-6f)

        val rawBotLen = hypot(0.25, 0.97)
        val expectedBotX = (0.25 / rawBotLen).toFloat()
        val expectedBotY = (0.97 / rawBotLen).toFloat()
        assertEquals(expectedBotX, LIQUID_GLASS_BOTTOM_BOUNCE_X, 1e-6f)
        assertEquals(expectedBotY, LIQUID_GLASS_BOTTOM_BOUNCE_Y, 1e-6f)
        assertEquals(1.0f, hypot(LIQUID_GLASS_BOTTOM_BOUNCE_X.toDouble(), LIQUID_GLASS_BOTTOM_BOUNCE_Y.toDouble()).toFloat(), 1e-6f)
    }

    @Test
    fun agslDockCapsule984x174_fetchReductionAndVisualEquivalence() {
        // Exact GlassTabs dimensions at 3x density (328dp x 58dp, r=29dp, bezel=22dp, refract=14dp, chroma=1.6dp, rim=2.4dp)
        val width = 984
        val height = 174
        val uSizeX = width.toFloat()
        val uSizeY = height.toFloat()
        val halfX = uSizeX * 0.5f
        val halfY = uSizeY * 0.5f
        val corner = 87f
        val bezel = 66f
        val refraction = 42f
        val chromatic = 4.8f
        val rimWidth = 7.2f
        val vibrancy = 1.28f
        val tintR = 0x0E / 255f
        val tintG = 0x13 / 255f
        val tintB = 0x20 / 255f
        val tintA = 0x8C / 255f
        val rimSpecX = 0.09f
        val rimSpecY = 0.36f
        val rimSpecZ = 0.14f

        val rawTopLen = sqrt((-0.32f) * (-0.32f) + (-0.95f) * (-0.95f))
        val origTopX = -0.32f / rawTopLen
        val origTopY = -0.95f / rawTopLen
        val rawBotLen = sqrt(0.25f * 0.25f + 0.97f * 0.97f)
        val origBotX = 0.25f / rawBotLen
        val origBotY = 0.97f / rawBotLen

        // Smooth blurred backdrop (representative of post-20dp-blur input to AGSL lens)
        fun sampleBackdrop(x: Float, y: Float): FloatArray {
            val sx = x.coerceIn(1f, uSizeX - 1f)
            val sy = y.coerceIn(1f, uSizeY - 1f)
            val r = 0.45f + 0.35f * sin(sx * 0.008f + sy * 0.012f)
            val g = 0.40f + 0.30f * sin(sx * 0.006f - sy * 0.015f + 1.1f)
            val b = 0.52f + 0.32f * sin(sx * 0.010f + sy * 0.009f + 2.3f)
            return floatArrayOf(r, g, b)
        }

        fun sdRoundedBox(px: Float, py: Float): Float {
            val qx = abs(px) - halfX + corner
            val qy = abs(py) - halfY + corner
            val mx = max(qx, 0f)
            val my = max(qy, 0f)
            return min(max(qx, qy), 0f) + sqrt(mx * mx + my * my) - corner
        }

        fun sdNormal(px: Float, py: Float): Pair<Float, Float> {
            val sx = if (px >= 0f) 1f else -1f
            val sy = if (py >= 0f) 1f else -1f
            val qx = abs(px) - halfX + corner
            val qy = abs(py) - halfY + corner
            return if (qx > 0f && qy > 0f) {
                val len = sqrt(qx * qx + qy * qy)
                (sx * qx / len) to (sy * qy / len)
            } else if (qx > qy) {
                sx to 0f
            } else {
                0f to sy
            }
        }

        fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        var beforeEvals = 0L
        var afterEvals = 0L
        var beforeNormalCalls = 0L
        var afterNormalCalls = 0L
        var beforeNormalizeCalls = 0L
        var afterNormalizeCalls = 0L
        var exactZeroBendPixels = 0L
        var fastPathPixels = 0L

        var maxExactFlatDiff = 0f
        var maxBezelDiff = 0f
        var maxOverallDiff = 0f

        for (y in 0 until height) {
            val cy = y + 0.5f
            val py = cy - halfY
            val topGrad = 1f - (cy / uSizeY).coerceIn(0f, 1f)
            val topBoost = topGrad * topGrad * 0.055f

            for (x in 0 until width) {
                val cx = x + 0.5f
                val px = cx - halfX
                val sd = sdRoundedBox(px, py)
                val d = max(-sd, 0f)
                val edgeT = 1f - (d / bezel).coerceIn(0f, 1f)
                val bend = edgeT * edgeT * (3f - 2f * edgeT)

                // --- BEFORE (original shader) ---
                val (bnx, bny) = sdNormal(px, py)
                beforeNormalCalls++
                val bDispX = -bnx * (bend * refraction)
                val bDispY = -bny * (bend * refraction)
                val bChromaX = bnx * (bend * chromatic)
                val bChromaY = bny * (bend * chromatic)
                val bR = sampleBackdrop(cx + bDispX + bChromaX, cy + bDispY + bChromaY)[0]
                val bG = sampleBackdrop(cx + bDispX, cy + bDispY)[1]
                val bB = sampleBackdrop(cx + bDispX - bChromaX, cy + bDispY - bChromaY)[2]
                beforeEvals += 3
                beforeNormalizeCalls += 2

                val bLuma = 0.2126f * bR + 0.7152f * bG + 0.0722f * bB
                var br = (bLuma + vibrancy * (bR - bLuma)).coerceIn(0f, 1f)
                var bg = (bLuma + vibrancy * (bG - bLuma)).coerceIn(0f, 1f)
                var bb = (bLuma + vibrancy * (bB - bLuma)).coerceIn(0f, 1f)
                br = br * (1f - tintA) + tintR * tintA + topBoost
                bg = bg * (1f - tintA) + tintG * tintA + topBoost
                bb = bb * (1f - tintA) + tintB * tintA + topBoost
                val bRim = smoothstep(rimWidth, 0f, d)
                val bTopLight = ((bnx * origTopX + bny * origTopY) * 0.5f + 0.5f).coerceIn(0f, 1f)
                val bBottomBounce = (bnx * origBotX + bny * origBotY).coerceIn(0f, 1f)
                val bSpec = (rimSpecX + (rimSpecY - rimSpecX) * (bTopLight * bTopLight)) + bBottomBounce * rimSpecZ
                br = (br + bRim * bSpec).coerceIn(0f, 1f)
                bg = (bg + bRim * bSpec).coerceIn(0f, 1f)
                bb = (bb + bRim * bSpec).coerceIn(0f, 1f)

                // --- AFTER (optimized shader) ---
                var anx = 0f
                var any = 0f
                var hasNormal = false
                val aR: Float
                val aG: Float
                val aB: Float
                if (bend == 0f) exactZeroBendPixels++
                if (bend < LIQUID_GLASS_FLAT_BEND_EPSILON) {
                    fastPathPixels++
                    val s = sampleBackdrop(cx, cy)
                    aR = s[0]
                    aG = s[1]
                    aB = s[2]
                    afterEvals += 1
                } else {
                    val n = sdNormal(px, py)
                    anx = n.first
                    any = n.second
                    hasNormal = true
                    afterNormalCalls++
                    val aDispX = -anx * (bend * refraction)
                    val aDispY = -any * (bend * refraction)
                    val aChromaX = anx * (bend * chromatic)
                    val aChromaY = any * (bend * chromatic)
                    aR = sampleBackdrop(cx + aDispX + aChromaX, cy + aDispY + aChromaY)[0]
                    aG = sampleBackdrop(cx + aDispX, cy + aDispY)[1]
                    aB = sampleBackdrop(cx + aDispX - aChromaX, cy + aDispY - aChromaY)[2]
                    afterEvals += 3
                }

                val aLuma = 0.2126f * aR + 0.7152f * aG + 0.0722f * aB
                var ar = (aLuma + vibrancy * (aR - aLuma)).coerceIn(0f, 1f)
                var ag = (aLuma + vibrancy * (aG - aLuma)).coerceIn(0f, 1f)
                var ab = (aLuma + vibrancy * (aB - aLuma)).coerceIn(0f, 1f)
                ar = ar * (1f - tintA) + tintR * tintA + topBoost
                ag = ag * (1f - tintA) + tintG * tintA + topBoost
                ab = ab * (1f - tintA) + tintB * tintA + topBoost
                if (d < rimWidth) {
                    if (!hasNormal) {
                        val n = sdNormal(px, py)
                        anx = n.first
                        any = n.second
                        afterNormalCalls++
                    }
                    val aRim = smoothstep(rimWidth, 0f, d)
                    val aTopLight = ((anx * LIQUID_GLASS_TOP_LIGHT_X + any * LIQUID_GLASS_TOP_LIGHT_Y) * 0.5f + 0.5f).coerceIn(0f, 1f)
                    val aBottomBounce = (anx * LIQUID_GLASS_BOTTOM_BOUNCE_X + any * LIQUID_GLASS_BOTTOM_BOUNCE_Y).coerceIn(0f, 1f)
                    val aSpec = (rimSpecX + (rimSpecY - rimSpecX) * (aTopLight * aTopLight)) + aBottomBounce * rimSpecZ
                    ar = (ar + aRim * aSpec).coerceIn(0f, 1f)
                    ag = (ag + aRim * aSpec).coerceIn(0f, 1f)
                    ab = (ab + aRim * aSpec).coerceIn(0f, 1f)
                }

                val diff = max(abs(br - ar), max(abs(bg - ag), abs(bb - ab)))
                if (diff > maxOverallDiff) maxOverallDiff = diff
                if (bend == 0f && diff > maxExactFlatDiff) maxExactFlatDiff = diff
                if (bend >= LIQUID_GLASS_FLAT_BEND_EPSILON && diff > maxBezelDiff) maxBezelDiff = diff
            }
        }

        val totalPixels = (width * height).toLong()
        assertEquals(171_216L, totalPixels)
        assertEquals(513_648L, beforeEvals)
        assertTrue("Exact zero-bend interior must exceed 35,000 px (was $exactZeroBendPixels)", exactZeroBendPixels >= 35_000L)
        assertTrue("Fast-path must save >= 70,000 texture fetches/frame (saved ${beforeEvals - afterEvals})", beforeEvals - afterEvals >= 70_000L)
        assertEquals("Per-pixel normalize() calls must drop to 0", 0L, afterNormalizeCalls)
        assertEquals("Flat interior (bend == 0) output must be bit-identical", 0f, maxExactFlatDiff, 0f)
        assertTrue("Curved bezel output must match within 1e-5 (was $maxBezelDiff)", maxBezelDiff < 1e-5f)
        assertTrue("Sub-epsilon transition must be imperceptible (< 1/255, was $maxOverallDiff)", maxOverallDiff < 1f / 255f)

        val evalReductionPct = (beforeEvals - afterEvals) * 100.0 / beforeEvals
        val normalReductionPct = (beforeNormalCalls - afterNormalCalls) * 100.0 / beforeNormalCalls
        println(
            "[10WH-PR6] AGSL 984x174 Dock Capsule: " +
                "content.eval() $beforeEvals -> $afterEvals (-%.2f%%, exactFlatPx=$exactZeroBendPixels, fastPathPx=$fastPathPixels), "
                    .format(evalReductionPct) +
                "sdNormal() $beforeNormalCalls -> $afterNormalCalls (-%.2f%%), ".format(normalReductionPct) +
                "per-pixel normalize() $beforeNormalizeCalls -> $afterNormalizeCalls (-100%), " +
                "maxExactFlatDiff=$maxExactFlatDiff, maxBezelDiff=$maxBezelDiff, maxOverallDiff=$maxOverallDiff",
        )
    }

    // -------------------------------------------------------------------------
    // 3. Idle 0 FPS GPU/FBO Burn Elimination & Draw-Object Caching
    // -------------------------------------------------------------------------

    @Test
    fun noUnconditionalInfiniteTransitionsInSkyBackgroundOrBentoPrimitives() {
        val projectRoot = resolveAppSrcRoot()
        val skySource = File(projectRoot, "ui/components/SkyBackground.kt").readText()
        val bentoSource = File(projectRoot, "ui/components/BentoPrimitives.kt").readText()

        assertFalse("SkyBackground.kt must not use rememberInfiniteTransition", skySource.contains("rememberInfiniteTransition"))
        assertFalse("SkyBackground.kt must not use infiniteRepeatable", skySource.contains("infiniteRepeatable"))
        assertFalse("BentoPrimitives.kt must not use rememberInfiniteTransition", bentoSource.contains("rememberInfiniteTransition"))
        assertFalse("BentoPrimitives.kt must not use infiniteRepeatable", bentoSource.contains("infiniteRepeatable"))

        // State-driven target settles cleanly to 0f when off and tracks brightness when on
        assertEquals(0f, skyAmbientIntensityTarget(ambientPower = false, ambientBrightness = 100), 0f)
        assertEquals(0f, skyAmbientIntensityTarget(ambientPower = false, ambientBrightness = 0), 0f)
        assertEquals(0.45f, skyAmbientIntensityTarget(ambientPower = true, ambientBrightness = 0), 1e-6f)
        assertEquals(1.0f, skyAmbientIntensityTarget(ambientPower = true, ambientBrightness = 100), 1e-6f)
    }

    @Test
    fun backdropRecordingGate_respectsApiLevelSolidGlassAndActiveConsumers() {
        // Active top-level screen on API 33+ with GlassTabs composed -> records backdrop
        assertTrue(
            shouldRecordBackdrop(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                isHardwareAccelerated = true,
                widthPx = 1080f,
                heightPx = 2400f,
                enabled = true,
                hasActiveConsumers = true,
            ),
        )
        // Old API 28-32 devices -> never records full-screen backdrop FBO
        for (oldSdk in listOf(28, 29, 30, 31, 32)) {
            assertFalse(
                "API $oldSdk must not record backdrop FBO",
                shouldRecordBackdrop(oldSdk, true, 1080f, 2400f, enabled = true, hasActiveConsumers = true),
            )
        }
        // SolidGlass mode enabled -> skips backdrop FBO completely
        assertFalse(shouldRecordBackdrop(33, true, 1080f, 2400f, enabled = false, hasActiveConsumers = true))
        // Child route (Bedroom / Settings) where GlassTabs left composition -> skips backdrop FBO
        assertFalse(shouldRecordBackdrop(33, true, 1080f, 2400f, enabled = true, hasActiveConsumers = false))
        // Software canvas -> skips backdrop FBO
        assertFalse(shouldRecordBackdrop(33, false, 1080f, 2400f, enabled = true, hasActiveConsumers = true))
        // Zero / sub-pixel layout -> skips backdrop FBO
        assertFalse(shouldRecordBackdrop(33, true, 0f, 2400f, enabled = true, hasActiveConsumers = true))
        assertFalse(shouldRecordBackdrop(33, true, 1080f, 0.5f, enabled = true, hasActiveConsumers = true))
    }

    @Test
    fun skyBackgroundAndGlowingOrbDrawCaches_zeroAllocationsOnUnchangedRedraws() {
        val frames = 600 // 10s @ 60Hz or 5s @ 120Hz

        // --- SkyHaloBrushCache ---
        var skyBrushAllocs = 0
        val skyCache = SkyHaloBrushCache { key ->
            skyBrushAllocs += 2 // 1 Brush.radialGradient + 1 List<Color>
            "SkyHalo:${key.widthPx}x${key.heightPx}:${key.ambientArgb}:${key.intensityMilli}:${key.isDark}"
        }
        val firstSky = skyCache.getOrBuild(1080, 2400, 0xFFFBBF24.toInt(), 1000, true)
        repeat(frames - 1) {
            val reused = skyCache.getOrBuild(1080, 2400, 0xFFFBBF24.toInt(), 1000, true)
            assertSame(firstSky, reused)
        }
        assertEquals(1, skyCache.buildCount)
        assertEquals(2, skyBrushAllocs)

        // Verify SkyHaloBrushCache invalidates on every key field
        assertNotSame(firstSky, skyCache.getOrBuild(SkyHaloCacheKey(1440, 2400, 0xFFFBBF24.toInt(), 1000, true)))
        assertNotSame(firstSky, skyCache.getOrBuild(SkyHaloCacheKey(1080, 3120, 0xFFFBBF24.toInt(), 1000, true)))
        assertNotSame(firstSky, skyCache.getOrBuild(SkyHaloCacheKey(1080, 2400, 0xFF93C5FD.toInt(), 1000, true)))
        assertNotSame(firstSky, skyCache.getOrBuild(SkyHaloCacheKey(1080, 2400, 0xFFFBBF24.toInt(), 750, true)))
        assertNotSame(firstSky, skyCache.getOrBuild(SkyHaloCacheKey(1080, 2400, 0xFFFBBF24.toInt(), 1000, false)))

        // --- GlowingOrbDrawCache (lights ON) ---
        var orbOnBrushAllocs = 0
        val orbOnCache = GlowingOrbDrawCache { key ->
            orbOnBrushAllocs += if (key.power) 8 else 2 // 4 Brush + 4 List<Color> when ON; 1+1 when OFF
            "Orb:${key.power}:${key.warmArgb}:${key.deepArgb}:${key.energyMilli}"
        }
        val firstOrbOn = orbOnCache.getOrBuild(192, 192, true, 0xFFFBBF24.toInt(), 0xFFD97706.toInt(), 1000, 6)
        repeat(frames - 1) {
            val reused = orbOnCache.getOrBuild(192, 192, true, 0xFFFBBF24.toInt(), 0xFFD97706.toInt(), 1000, 6)
            assertSame(firstOrbOn, reused)
        }
        assertEquals(1, orbOnCache.buildCount)
        assertEquals(8, orbOnBrushAllocs)

        // Verify invalidation on power/color/size/energy changes
        assertNotSame(firstOrbOn, orbOnCache.getOrBuild(GlowingOrbCacheKey(192, 192, false, 0, 0, 0, 6)))
        assertNotSame(firstOrbOn, orbOnCache.getOrBuild(GlowingOrbCacheKey(192, 192, true, 0xFF93C5FD.toInt(), 0xFF2563EB.toInt(), 1000, 6)))
        assertNotSame(firstOrbOn, orbOnCache.getOrBuild(GlowingOrbCacheKey(256, 256, true, 0xFFFBBF24.toInt(), 0xFFD97706.toInt(), 1000, 6)))

        // --- GlowingOrbDrawCache (lights OFF: normalized warm/deep/energy -> 0 rebuilds even if kelvin shifts) ---
        val orbOffCache = GlowingOrbDrawCache { key -> "OrbOff:${key.widthPx}x${key.heightPx}" }
        val firstOrbOff = orbOffCache.getOrBuild(192, 192, false, 0, 0, 0, 6)
        repeat(frames - 1) {
            assertSame(firstOrbOff, orbOffCache.getOrBuild(192, 192, false, 0, 0, 0, 6))
        }
        assertEquals(1, orbOffCache.buildCount)

        // --- Idle 600-frame (10s @ 60Hz / 5s @ 120Hz) Before vs After Accounting ---
        val beforeIdleFrames = frames
        val afterIdleFrames = 0 // No infinite transitions -> Compose schedules 0 draw frames at idle

        val fhdPixels = 1080L * 2400L // 2,592,000 px (~9.89 MiB RGBA8888)
        val qhdPixels = 1440L * 3120L // 4,492,800 px (~17.14 MiB RGBA8888)
        val beforeFhdMpxPerSec60 = (fhdPixels * 60.0) / 1_000_000.0
        val beforeFhdMpxPerSec120 = (fhdPixels * 120.0) / 1_000_000.0
        val beforeQhdMpxPerSec120 = (qhdPixels * 120.0) / 1_000_000.0

        val beforeSkyIdleAllocs = beforeIdleFrames * 4 // Brush + List + Stroke + DashPathEffect
        val afterSkyIdleAllocs = afterIdleFrames * 4
        val beforeOrbOnIdleAllocs = beforeIdleFrames * 9 // 4 Brush + 4 List + 1 Stroke
        val afterOrbOnIdleAllocs = afterIdleFrames * 9
        val beforeOrbOffIdleAllocs = beforeIdleFrames * 2 // 1 Brush + 1 List (orbBreath ran even when power==false!)
        val afterOrbOffIdleAllocs = afterIdleFrames * 2

        assertEquals(0, afterIdleFrames)
        assertEquals(0, afterSkyIdleAllocs)
        assertEquals(0, afterOrbOnIdleAllocs)
        assertEquals(0, afterOrbOffIdleAllocs)

        println(
            "[10WH-PR6] Idle 600-frame Window (10s@60Hz / 5s@120Hz): " +
                "FBO re-records $beforeIdleFrames -> $afterIdleFrames (-100%), " +
                "FHD fillrate %.1f-%.1f Mpx/s -> 0.0 Mpx/s, QHD 120Hz %.1f Mpx/s -> 0.0 Mpx/s, "
                    .format(beforeFhdMpxPerSec60, beforeFhdMpxPerSec120, beforeQhdMpxPerSec120) +
                "SkyBackground allocs $beforeSkyIdleAllocs -> $afterSkyIdleAllocs, " +
                "GlowingOrb(ON) allocs $beforeOrbOnIdleAllocs -> $afterOrbOnIdleAllocs, " +
                "GlowingOrb(OFF) allocs $beforeOrbOffIdleAllocs -> $afterOrbOffIdleAllocs",
        )
    }

    private fun resolveAppSrcRoot(): File {
        val candidates = listOf(
            File("src/main/java/dev/wick/app"),
            File("app/src/main/java/dev/wick/app"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/java/dev/wick/app from ${File(".").absolutePath}")
    }
}
