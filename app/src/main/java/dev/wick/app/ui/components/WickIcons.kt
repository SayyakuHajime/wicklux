package dev.wick.app.ui.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

enum class WickGlyph {
    HOME,
    ROUTINES,
    WIDGETS,
    DEVICES,
    SETTINGS,
    POWER,
    BACK,
    CHEVRON,
    PLUS,
    MINUS,
    SUN,
    EVENING,
    MOON,
    LAMP,
    DOWNLIGHT,
    MOVIE,
    WIFI,
    WIFI_OFF,
    KEY,
    SPARK,
    BELL,
    REFRESH,
    ROOM_BED,
    ROOM_SOFA,
    ROOM_DESK,
    ROOM_PENDANT,
    ROOM_DOORWAY,
}

/**
 * Custom sculptural duo-tone lighting icons drawn with [Modifier.drawWithCache] so native
 * [Path] geometry, trigonometry, and [Stroke] allocations happen once per `(glyph, size)`
 * instead of on every draw frame.
 */
@Composable
fun WickIcon(
    glyph: WickGlyph,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
) {
    val currentTint = rememberUpdatedState(tint)
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val sw = (w * 0.088f).coerceAtLeast(1.6f)
                val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

                when (glyph) {
                    WickGlyph.SUN -> {
                        val c = Offset(w * 0.5f, h * 0.5f)
                        val coreR = w * 0.21f
                        val rays = FloatArray(8 * 4)
                        for (i in 0 until 8) {
                            val a = Math.toRadians(i * 45.0)
                            val ca = cos(a).toFloat()
                            val sa = sin(a).toFloat()
                            val base = i * 4
                            rays[base] = c.x + w * 0.31f * ca
                            rays[base + 1] = c.y + h * 0.31f * sa
                            rays[base + 2] = c.x + w * 0.42f * ca
                            rays[base + 3] = c.y + h * 0.42f * sa
                        }
                        onDrawBehind {
                            val t = currentTint.value
                            drawCircle(t, radius = coreR, center = c)
                            for (i in 0 until 8) {
                                val base = i * 4
                                drawLine(
                                    color = t,
                                    start = Offset(rays[base], rays[base + 1]),
                                    end = Offset(rays[base + 2], rays[base + 3]),
                                    strokeWidth = sw,
                                    cap = StrokeCap.Round,
                                )
                            }
                        }
                    }

                    WickGlyph.EVENING -> {
                        val horizonY = h * 0.69f
                        val arcTopLeft = Offset(w * 0.27f, h * 0.46f)
                        val arcSize = Size(w * 0.46f, h * 0.46f)
                        val h1Start = Offset(w * 0.14f, horizonY)
                        val h1End = Offset(w * 0.86f, horizonY)
                        val h2Start = Offset(w * 0.28f, h * 0.84f)
                        val h2End = Offset(w * 0.72f, h * 0.84f)
                        val r1Start = Offset(w * 0.5f, h * 0.19f)
                        val r1End = Offset(w * 0.5f, h * 0.32f)
                        val r2Start = Offset(w * 0.25f, h * 0.31f)
                        val r2End = Offset(w * 0.33f, h * 0.39f)
                        val r3Start = Offset(w * 0.75f, h * 0.31f)
                        val r3End = Offset(w * 0.67f, h * 0.39f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawArc(
                                color = t,
                                startAngle = 180f,
                                sweepAngle = 180f,
                                useCenter = true,
                                topLeft = arcTopLeft,
                                size = arcSize,
                            )
                            drawLine(t, h1Start, h1End, sw, StrokeCap.Round)
                            drawLine(t, h2Start, h2End, sw, StrokeCap.Round)
                            drawLine(t, r1Start, r1End, sw, StrokeCap.Round)
                            drawLine(t, r2Start, r2End, sw, StrokeCap.Round)
                            drawLine(t, r3Start, r3End, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.MOON -> {
                        val crescent = Path().apply {
                            addArc(Rect(w * 0.16f, h * 0.18f, w * 0.80f, h * 0.82f), 55f, 240f)
                            quadraticTo(w * 0.46f, h * 0.50f, w * 0.64f, h * 0.76f)
                            close()
                        }
                        val sx = w * 0.76f
                        val sy = h * 0.27f
                        val sr = w * 0.11f
                        val star = Path().apply {
                            moveTo(sx, sy - sr)
                            lineTo(sx + sr * 0.32f, sy - sr * 0.32f)
                            lineTo(sx + sr, sy)
                            lineTo(sx + sr * 0.32f, sy + sr * 0.32f)
                            lineTo(sx, sy + sr)
                            lineTo(sx - sr * 0.32f, sy + sr * 0.32f)
                            lineTo(sx - sr, sy)
                            lineTo(sx - sr * 0.32f, sy - sr * 0.32f)
                            close()
                        }
                        onDrawBehind {
                            val t = currentTint.value
                            drawPath(crescent, t.copy(alpha = 0.28f))
                            drawPath(crescent, t, style = stroke)
                            drawPath(star, t)
                        }
                    }

                    WickGlyph.LAMP -> {
                        val dome = Path().apply {
                            moveTo(w * 0.18f, h * 0.54f)
                            cubicTo(w * 0.18f, h * 0.24f, w * 0.34f, h * 0.16f, w * 0.50f, h * 0.16f)
                            cubicTo(w * 0.66f, h * 0.16f, w * 0.82f, h * 0.24f, w * 0.82f, h * 0.54f)
                            close()
                        }
                        val stemStart = Offset(w * 0.5f, h * 0.54f)
                        val stemEnd = Offset(w * 0.5f, h * 0.85f)
                        val baseStart = Offset(w * 0.35f, h * 0.85f)
                        val baseEnd = Offset(w * 0.65f, h * 0.85f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawPath(dome, t.copy(alpha = 0.28f))
                            drawPath(dome, t, style = stroke)
                            drawLine(t, stemStart, stemEnd, sw, StrokeCap.Round)
                            drawLine(t, baseStart, baseEnd, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.DOWNLIGHT -> {
                        val cone = Path().apply {
                            moveTo(w * 0.24f, h * 0.42f)
                            lineTo(w * 0.12f, h * 0.84f)
                            lineTo(w * 0.88f, h * 0.84f)
                            lineTo(w * 0.76f, h * 0.42f)
                            close()
                        }
                        val capTopLeft = Offset(w * 0.16f, h * 0.18f)
                        val capSize = Size(w * 0.68f, h * 0.14f)
                        val capRadius = CornerRadius(h * 0.07f)
                        val bulbTopLeft = Offset(w * 0.30f, h * 0.24f)
                        val bulbSize = Size(w * 0.40f, h * 0.20f)
                        val raySw = sw * 0.85f
                        val l1Start = Offset(w * 0.50f, h * 0.54f)
                        val l1End = Offset(w * 0.50f, h * 0.72f)
                        val l2Start = Offset(w * 0.34f, h * 0.56f)
                        val l2End = Offset(w * 0.28f, h * 0.72f)
                        val l3Start = Offset(w * 0.66f, h * 0.56f)
                        val l3End = Offset(w * 0.72f, h * 0.72f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawPath(cone, t.copy(alpha = 0.28f))
                            drawRoundRect(
                                color = t,
                                topLeft = capTopLeft,
                                size = capSize,
                                cornerRadius = capRadius,
                            )
                            drawArc(
                                color = t.copy(alpha = 0.65f),
                                startAngle = 0f,
                                sweepAngle = 180f,
                                useCenter = true,
                                topLeft = bulbTopLeft,
                                size = bulbSize,
                            )
                            drawLine(t, l1Start, l1End, raySw, StrokeCap.Round)
                            drawLine(t, l2Start, l2End, raySw, StrokeCap.Round)
                            drawLine(t, l3Start, l3End, raySw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.MOVIE -> {
                        val frameTopLeft = Offset(w * 0.12f, h * 0.20f)
                        val frameSize = Size(w * 0.76f, h * 0.60f)
                        val frameRadius = CornerRadius(w * 0.14f)
                        val play = Path().apply {
                            moveTo(w * 0.43f, h * 0.37f)
                            lineTo(w * 0.64f, h * 0.50f)
                            lineTo(w * 0.43f, h * 0.63f)
                            close()
                        }
                        onDrawBehind {
                            val t = currentTint.value
                            drawRoundRect(t.copy(alpha = 0.28f), frameTopLeft, frameSize, frameRadius)
                            drawRoundRect(t, frameTopLeft, frameSize, frameRadius, style = stroke)
                            drawPath(play, t)
                        }
                    }

                    WickGlyph.HOME -> {
                        val house = Path().apply {
                            moveTo(w * 0.16f, h * 0.46f)
                            lineTo(w * 0.50f, h * 0.16f)
                            lineTo(w * 0.84f, h * 0.46f)
                            lineTo(w * 0.84f, h * 0.84f)
                            lineTo(w * 0.16f, h * 0.84f)
                            close()
                        }
                        onDrawBehind {
                            val t = currentTint.value
                            drawPath(house, t.copy(alpha = 0.28f))
                            drawPath(house, t, style = stroke)
                        }
                    }

                    WickGlyph.ROUTINES -> {
                        val center = Offset(w * 0.5f, h * 0.5f)
                        val r = w * 0.36f
                        val h1Start = Offset(w * 0.5f, h * 0.30f)
                        val h1End = Offset(w * 0.5f, h * 0.52f)
                        val h2End = Offset(w * 0.66f, h * 0.60f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawCircle(t.copy(alpha = 0.28f), radius = r, center = center)
                            drawCircle(t, radius = r, center = center, style = stroke)
                            drawLine(t, h1Start, h1End, sw, StrokeCap.Round)
                            drawLine(t, h1End, h2End, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.WIDGETS -> {
                        val r8 = CornerRadius(w * 0.08f)
                        val r7 = CornerRadius(w * 0.07f)
                        val tl1 = Offset(w * 0.14f, h * 0.14f)
                        val sz1 = Size(w * 0.44f, h * 0.30f)
                        val tl2 = Offset(w * 0.68f, h * 0.14f)
                        val sz2 = Size(w * 0.18f, h * 0.30f)
                        val tl3 = Offset(w * 0.14f, h * 0.54f)
                        val sz3 = Size(w * 0.28f, h * 0.32f)
                        val tl4 = Offset(w * 0.52f, h * 0.54f)
                        val sz4 = Size(w * 0.34f, h * 0.32f)
                        onDrawBehind {
                            val t = currentTint.value
                            val fillSoft = t.copy(alpha = 0.28f)
                            drawRoundRect(fillSoft, tl1, sz1, r8)
                            drawRoundRect(t, tl1, sz1, r8, style = stroke)
                            drawRoundRect(t, tl2, sz2, r7, style = stroke)
                            drawRoundRect(t, tl3, sz3, r8, style = stroke)
                            drawRoundRect(fillSoft, tl4, sz4, r8)
                            drawRoundRect(t, tl4, sz4, r8, style = stroke)
                        }
                    }

                    WickGlyph.DEVICES, WickGlyph.WIFI -> {
                        val outerTl = Offset(w * 0.12f, h * 0.24f)
                        val outerSz = Size(w * 0.76f, h * 0.76f)
                        val innerTl = Offset(w * 0.26f, h * 0.42f)
                        val innerSz = Size(w * 0.48f, h * 0.48f)
                        val dotCenter = Offset(w * 0.5f, h * 0.78f)
                        val dotR = w * 0.08f
                        onDrawBehind {
                            val t = currentTint.value
                            drawArc(t, 220f, 100f, false, outerTl, outerSz, style = stroke)
                            drawArc(t, 225f, 90f, false, innerTl, innerSz, style = stroke)
                            drawCircle(t, radius = dotR, center = dotCenter)
                        }
                    }

                    WickGlyph.WIFI_OFF -> {
                        val innerTl = Offset(w * 0.26f, h * 0.42f)
                        val innerSz = Size(w * 0.48f, h * 0.48f)
                        val dotCenter = Offset(w * 0.5f, h * 0.78f)
                        val dotR = w * 0.08f
                        val slashStart = Offset(w * 0.16f, h * 0.16f)
                        val slashEnd = Offset(w * 0.84f, h * 0.84f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawArc(t, 225f, 90f, false, innerTl, innerSz, style = stroke)
                            drawCircle(t, radius = dotR, center = dotCenter)
                            drawLine(t, slashStart, slashEnd, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.POWER -> {
                        val lineStart = Offset(w * 0.5f, h * 0.14f)
                        val lineEnd = Offset(w * 0.5f, h * 0.50f)
                        val lineSw = sw * 1.1f
                        val arcTl = Offset(w * 0.18f, h * 0.22f)
                        val arcSz = Size(w * 0.64f, h * 0.64f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawLine(t, lineStart, lineEnd, lineSw, StrokeCap.Round)
                            drawArc(t, -55f, 290f, false, arcTl, arcSz, style = stroke)
                        }
                    }

                    WickGlyph.SETTINGS -> {
                        val cx = w * 0.5f
                        val cy = h * 0.5f
                        val rOuter = w * 0.41f
                        val rInner = w * 0.30f
                        val teeth = 8
                        val step = 2.0 * Math.PI / teeth
                        val gear = Path()
                        for (i in 0 until teeth) {
                            val base = i * step - Math.PI / 2.0
                            val a0 = base - step * 0.24
                            val a1 = base - step * 0.14
                            val a2 = base + step * 0.14
                            val a3 = base + step * 0.24
                            val x0 = cx + (rInner * cos(a0)).toFloat()
                            val y0 = cy + (rInner * sin(a0)).toFloat()
                            val x1 = cx + (rOuter * cos(a1)).toFloat()
                            val y1 = cy + (rOuter * sin(a1)).toFloat()
                            val x2 = cx + (rOuter * cos(a2)).toFloat()
                            val y2 = cy + (rOuter * sin(a2)).toFloat()
                            val x3 = cx + (rInner * cos(a3)).toFloat()
                            val y3 = cy + (rInner * sin(a3)).toFloat()
                            if (i == 0) gear.moveTo(x0, y0) else gear.lineTo(x0, y0)
                            gear.lineTo(x1, y1)
                            gear.lineTo(x2, y2)
                            gear.lineTo(x3, y3)
                        }
                        gear.close()
                        val gearStroke = Stroke(width = sw * 0.92f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        val centerStroke = Stroke(width = sw * 0.92f)
                        val center = Offset(cx, cy)
                        val centerR = w * 0.14f
                        onDrawBehind {
                            val t = currentTint.value
                            drawPath(gear, t.copy(alpha = 0.28f))
                            drawPath(gear, t, style = gearStroke)
                            drawCircle(t, radius = centerR, center = center, style = centerStroke)
                        }
                    }

                    WickGlyph.BACK -> {
                        val chevron = Path().apply {
                            moveTo(w * 0.62f, h * 0.22f)
                            lineTo(w * 0.34f, h * 0.50f)
                            lineTo(w * 0.62f, h * 0.78f)
                        }
                        onDrawBehind {
                            drawPath(chevron, currentTint.value, style = stroke)
                        }
                    }

                    WickGlyph.CHEVRON -> {
                        val chevron = Path().apply {
                            moveTo(w * 0.38f, h * 0.22f)
                            lineTo(w * 0.66f, h * 0.50f)
                            lineTo(w * 0.38f, h * 0.78f)
                        }
                        onDrawBehind {
                            drawPath(chevron, currentTint.value, style = stroke)
                        }
                    }

                    WickGlyph.PLUS -> {
                        val vStart = Offset(w * 0.5f, h * 0.22f)
                        val vEnd = Offset(w * 0.5f, h * 0.78f)
                        val hStart = Offset(w * 0.22f, h * 0.5f)
                        val hEnd = Offset(w * 0.78f, h * 0.5f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawLine(t, vStart, vEnd, sw, StrokeCap.Round)
                            drawLine(t, hStart, hEnd, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.MINUS -> {
                        val hStart = Offset(w * 0.22f, h * 0.5f)
                        val hEnd = Offset(w * 0.78f, h * 0.5f)
                        onDrawBehind {
                            drawLine(currentTint.value, hStart, hEnd, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.KEY -> {
                        val headCenter = Offset(w * 0.33f, h * 0.65f)
                        val headR = w * 0.18f
                        val shaftStart = Offset(w * 0.46f, h * 0.52f)
                        val shaftEnd = Offset(w * 0.84f, h * 0.16f)
                        val toothStart = Offset(w * 0.68f, h * 0.32f)
                        val toothEnd = Offset(w * 0.80f, h * 0.44f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawCircle(t.copy(alpha = 0.28f), radius = headR, center = headCenter)
                            drawCircle(t, radius = headR, center = headCenter, style = stroke)
                            drawLine(t, shaftStart, shaftEnd, sw, StrokeCap.Round)
                            drawLine(t, toothStart, toothEnd, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.SPARK -> {
                        val spark = Path().apply {
                            moveTo(w * 0.5f, h * 0.12f)
                            lineTo(w * 0.61f, h * 0.39f)
                            lineTo(w * 0.88f, h * 0.5f)
                            lineTo(w * 0.61f, h * 0.61f)
                            lineTo(w * 0.5f, h * 0.88f)
                            lineTo(w * 0.39f, h * 0.61f)
                            lineTo(w * 0.12f, h * 0.5f)
                            lineTo(w * 0.39f, h * 0.39f)
                            close()
                        }
                        onDrawBehind {
                            val t = currentTint.value
                            drawPath(spark, t.copy(alpha = 0.28f))
                            drawPath(spark, t, style = stroke)
                        }
                    }

                    WickGlyph.BELL -> {
                        val bell = Path().apply {
                            moveTo(w * 0.24f, h * 0.70f)
                            lineTo(w * 0.76f, h * 0.70f)
                            lineTo(w * 0.68f, h * 0.56f)
                            lineTo(w * 0.68f, h * 0.40f)
                            cubicTo(w * 0.68f, h * 0.22f, w * 0.32f, h * 0.22f, w * 0.32f, h * 0.40f)
                            lineTo(w * 0.32f, h * 0.56f)
                            close()
                        }
                        val clapperCenter = Offset(w * 0.5f, h * 0.82f)
                        val clapperR = w * 0.07f
                        onDrawBehind {
                            val t = currentTint.value
                            drawPath(bell, t.copy(alpha = 0.28f))
                            drawPath(bell, t, style = stroke)
                            drawCircle(t, radius = clapperR, center = clapperCenter)
                        }
                    }

                    WickGlyph.REFRESH -> {
                        val arcTl = Offset(w * 0.18f, h * 0.18f)
                        val arcSz = Size(w * 0.64f, h * 0.64f)
                        val arrow = Path().apply {
                            moveTo(w * 0.76f, h * 0.18f)
                            lineTo(w * 0.76f, h * 0.38f)
                            lineTo(w * 0.56f, h * 0.38f)
                        }
                        onDrawBehind {
                            val t = currentTint.value
                            drawArc(t, 35f, 290f, false, arcTl, arcSz, style = stroke)
                            drawPath(arrow, t, style = stroke)
                        }
                    }

                    WickGlyph.ROOM_BED -> {
                        val mattressTl = Offset(w * 0.14f, h * 0.44f)
                        val mattressSz = Size(w * 0.72f, h * 0.24f)
                        val mattressRadius = CornerRadius(w * 0.08f)
                        val l1Start = Offset(w * 0.14f, h * 0.28f)
                        val l1End = Offset(w * 0.14f, h * 0.78f)
                        val l2Start = Offset(w * 0.14f, h * 0.64f)
                        val l2End = Offset(w * 0.86f, h * 0.64f)
                        val l3Start = Offset(w * 0.86f, h * 0.50f)
                        val l3End = Offset(w * 0.86f, h * 0.78f)
                        val blanket = Path().apply {
                            moveTo(w * 0.14f, h * 0.46f)
                            lineTo(w * 0.74f, h * 0.46f)
                            quadraticTo(w * 0.86f, h * 0.46f, w * 0.86f, h * 0.58f)
                        }
                        val pillowCenter = Offset(w * 0.31f, h * 0.36f)
                        val pillowR = w * 0.085f
                        onDrawBehind {
                            val t = currentTint.value
                            drawRoundRect(t.copy(alpha = 0.28f), mattressTl, mattressSz, mattressRadius)
                            drawLine(t, l1Start, l1End, sw, StrokeCap.Round)
                            drawLine(t, l2Start, l2End, sw, StrokeCap.Round)
                            drawLine(t, l3Start, l3End, sw, StrokeCap.Round)
                            drawPath(blanket, t, style = stroke)
                            drawCircle(t, radius = pillowR, center = pillowCenter)
                        }
                    }

                    WickGlyph.ROOM_SOFA -> {
                        val back = Path().apply {
                            moveTo(w * 0.20f, h * 0.50f)
                            lineTo(w * 0.20f, h * 0.32f)
                            quadraticTo(w * 0.20f, h * 0.22f, w * 0.30f, h * 0.22f)
                            lineTo(w * 0.70f, h * 0.22f)
                            quadraticTo(w * 0.80f, h * 0.22f, w * 0.80f, h * 0.32f)
                            lineTo(w * 0.80f, h * 0.50f)
                        }
                        val seatTl = Offset(w * 0.12f, h * 0.46f)
                        val seatSz = Size(w * 0.76f, h * 0.28f)
                        val seatRadius = CornerRadius(w * 0.10f)
                        val leg1Start = Offset(w * 0.22f, h * 0.74f)
                        val leg1End = Offset(w * 0.22f, h * 0.82f)
                        val leg2Start = Offset(w * 0.78f, h * 0.74f)
                        val leg2End = Offset(w * 0.78f, h * 0.82f)
                        onDrawBehind {
                            val t = currentTint.value
                            val fillSoft = t.copy(alpha = 0.28f)
                            drawPath(back, fillSoft)
                            drawPath(back, t, style = stroke)
                            drawRoundRect(fillSoft, seatTl, seatSz, seatRadius)
                            drawRoundRect(t, seatTl, seatSz, seatRadius, style = stroke)
                            drawLine(t, leg1Start, leg1End, sw, StrokeCap.Round)
                            drawLine(t, leg2Start, leg2End, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.ROOM_DESK -> {
                        val globeCenter = Offset(w * 0.50f, h * 0.38f)
                        val globeR = w * 0.26f
                        val arcTl = Offset(w * 0.24f, h * 0.12f)
                        val arcSz = Size(w * 0.52f, h * 0.52f)
                        val b1Start = Offset(w * 0.38f, h * 0.70f)
                        val b1End = Offset(w * 0.62f, h * 0.70f)
                        val b2Start = Offset(w * 0.42f, h * 0.84f)
                        val b2End = Offset(w * 0.58f, h * 0.84f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawCircle(t.copy(alpha = 0.28f), radius = globeR, center = globeCenter)
                            drawArc(t, 140f, 260f, false, arcTl, arcSz, style = stroke)
                            drawLine(t, b1Start, b1End, sw, StrokeCap.Round)
                            drawLine(t, b2Start, b2End, sw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.ROOM_PENDANT -> {
                        val cordStart = Offset(w * 0.50f, h * 0.12f)
                        val cordEnd = Offset(w * 0.50f, h * 0.28f)
                        val shade = Path().apply {
                            moveTo(w * 0.18f, h * 0.58f)
                            cubicTo(w * 0.20f, h * 0.34f, w * 0.34f, h * 0.28f, w * 0.50f, h * 0.28f)
                            cubicTo(w * 0.66f, h * 0.28f, w * 0.80f, h * 0.34f, w * 0.82f, h * 0.58f)
                            close()
                        }
                        val raySw = sw * 0.9f
                        val r1Start = Offset(w * 0.50f, h * 0.70f)
                        val r1End = Offset(w * 0.50f, h * 0.84f)
                        val r2Start = Offset(w * 0.32f, h * 0.70f)
                        val r2End = Offset(w * 0.28f, h * 0.80f)
                        val r3Start = Offset(w * 0.68f, h * 0.70f)
                        val r3End = Offset(w * 0.72f, h * 0.80f)
                        onDrawBehind {
                            val t = currentTint.value
                            drawLine(t, cordStart, cordEnd, sw, StrokeCap.Round)
                            drawPath(shade, t.copy(alpha = 0.28f))
                            drawPath(shade, t, style = stroke)
                            drawLine(t, r1Start, r1End, raySw, StrokeCap.Round)
                            drawLine(t, r2Start, r2End, raySw, StrokeCap.Round)
                            drawLine(t, r3Start, r3End, raySw, StrokeCap.Round)
                        }
                    }

                    WickGlyph.ROOM_DOORWAY -> {
                        val doorTl = Offset(w * 0.26f, h * 0.16f)
                        val doorSz = Size(w * 0.48f, h * 0.68f)
                        val doorRadius = CornerRadius(w * 0.08f)
                        val sillStart = Offset(w * 0.14f, h * 0.84f)
                        val sillEnd = Offset(w * 0.86f, h * 0.84f)
                        val knobCenter = Offset(w * 0.60f, h * 0.52f)
                        val knobR = w * 0.055f
                        onDrawBehind {
                            val t = currentTint.value
                            drawRoundRect(t.copy(alpha = 0.28f), doorTl, doorSz, doorRadius)
                            drawRoundRect(t, doorTl, doorSz, doorRadius, style = stroke)
                            drawLine(t, sillStart, sillEnd, sw, StrokeCap.Round)
                            drawCircle(t, radius = knobR, center = knobCenter)
                        }
                    }
                }
            },
    )
}
