package io.giktek.smile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The app's icon set, drawn rather than shipped.
 *
 * One stroke weight, round caps and joins, on a 24-unit grid, so every control reads
 * as one family - the SF Symbols discipline. Emoji glyphs (⚡ ✦ ⚙) rendered in the
 * system emoji font, at a different weight and colour on every OEM; and an icon
 * library would add hundreds of KB for a dozen marks.
 */
enum class Glyph {
    FlashAuto, FlashOn, FlashOff, Night, NightOff, Chevron, ChevronDown, Timer, Grid,
    Gear, Exposure, Aspect, Styles, Flip, Sun, Close, Lock, Level, Volume, Sound, Mirror,
    Quality, Hud, Probe, Flame,
}

@Composable
fun GlyphIcon(glyph: Glyph, tint: Color, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    Canvas(modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val stroke = Stroke(width = 1.7f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun p(x: Float, y: Float) = Offset(x * u, y * u)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(tint, p(x1, y1), p(x2, y2), strokeWidth = stroke.width, cap = StrokeCap.Round)
        fun bolt(scale: Float = 1f, dx: Float = 0f) {
            val path = Path().apply {
                moveTo((13.5f * scale + dx) * u, 2.5f * u)
                lineTo((5.5f * scale + dx) * u, 13.5f * u)
                lineTo((11.5f * scale + dx) * u, 13.5f * u)
                lineTo((10.5f * scale + dx) * u, 21.5f * u)
                lineTo((18.5f * scale + dx) * u, 10.5f * u)
                lineTo((12.5f * scale + dx) * u, 10.5f * u)
                close()
            }
            drawPath(path, tint, style = stroke)
        }
        when (glyph) {
            Glyph.FlashOn -> bolt()
            Glyph.FlashOff -> { bolt(); line(4f, 4f, 20f, 20f) }
            Glyph.FlashAuto -> {
                bolt(0.85f, -1.5f)
                // A small "A" to the upper right.
                line(16.5f, 9f, 18.75f, 3f); line(18.75f, 3f, 21f, 9f); line(17.3f, 7f, 20.2f, 7f)
            }
            Glyph.Night, Glyph.NightOff -> {
                val moon = Path().apply {
                    addOval(androidx.compose.ui.geometry.Rect(p(3.5f, 3.5f), Size(17f * u, 17f * u)))
                }
                val bite = Path().apply {
                    addOval(androidx.compose.ui.geometry.Rect(p(9f, 0.5f), Size(15f * u, 15f * u)))
                }
                val crescent = Path().apply {
                    op(moon, bite, androidx.compose.ui.graphics.PathOperation.Difference)
                }
                drawPath(crescent, tint, style = if (glyph == Glyph.Night) Fill else stroke)
                if (glyph == Glyph.NightOff) line(4f, 4f, 20f, 20f)
            }
            Glyph.Chevron -> { line(6f, 14.5f, 12f, 9f); line(12f, 9f, 18f, 14.5f) }
            Glyph.ChevronDown -> { line(6f, 9.5f, 12f, 15f); line(12f, 15f, 18f, 9.5f) }
            Glyph.Timer -> {
                drawCircle(tint, 8f * u, p(12f, 13.5f), style = stroke)
                line(12f, 13.5f, 12f, 9f); line(9.5f, 2.5f, 14.5f, 2.5f); line(18.5f, 6.5f, 19.8f, 5.2f)
            }
            Glyph.Grid -> {
                drawRoundRect(tint, p(3f, 3f), Size(18f * u, 18f * u), CornerRadius(3f * u), style = stroke)
                line(9f, 3f, 9f, 21f); line(15f, 3f, 15f, 21f); line(3f, 9f, 21f, 9f); line(3f, 15f, 21f, 15f)
            }
            Glyph.Gear -> {
                drawCircle(tint, 3.2f * u, p(12f, 12f), style = stroke)
                drawCircle(tint, 6.8f * u, p(12f, 12f), style = stroke)
                for (i in 0 until 8) {
                    val a = i * PI.toFloat() / 4f
                    drawLine(tint,
                        p(12f + 6.8f * cos(a), 12f + 6.8f * sin(a)),
                        p(12f + 9.6f * cos(a), 12f + 9.6f * sin(a)),
                        strokeWidth = 2.6f * u, cap = StrokeCap.Round)
                }
            }
            Glyph.Exposure -> {
                drawCircle(tint, 9f * u, p(12f, 12f), style = stroke)
                // Half disc: the exposure symbol.
                drawArc(tint, 90f, 180f, true, p(3f, 3f), Size(18f * u, 18f * u))
                line(15f, 9f, 18f, 9f); line(16.5f, 7.5f, 16.5f, 10.5f); line(15f, 15f, 18f, 15f)
            }
            Glyph.Aspect -> {
                drawRoundRect(tint, p(3.5f, 5.5f), Size(17f * u, 13f * u), CornerRadius(2.5f * u), style = stroke)
                line(7f, 9f, 7f, 11f); line(7f, 9f, 9f, 9f); line(17f, 15f, 17f, 13f); line(17f, 15f, 15f, 15f)
            }
            Glyph.Styles -> {
                drawRoundRect(tint, p(3f, 7f), Size(11f * u, 11f * u), CornerRadius(3f * u), style = stroke)
                drawRoundRect(tint, p(7f, 5f), Size(11f * u, 11f * u), CornerRadius(3f * u), style = stroke)
                drawRoundRect(tint, p(10f, 3f), Size(11f * u, 11f * u), CornerRadius(3f * u), style = stroke)
            }
            Glyph.Flip -> {
                drawArc(tint, 200f, 150f, false, p(4f, 4f), Size(16f * u, 16f * u), style = stroke)
                drawArc(tint, 20f, 150f, false, p(4f, 4f), Size(16f * u, 16f * u), style = stroke)
                line(19.5f, 5f, 19.6f, 9.4f); line(19.6f, 9.4f, 15.3f, 9f)
                line(4.5f, 19f, 4.4f, 14.6f); line(4.4f, 14.6f, 8.7f, 15f)
            }
            Glyph.Sun -> {
                drawCircle(tint, 4.2f * u, p(12f, 12f), style = Fill)
                for (i in 0 until 8) {
                    val a = i * PI.toFloat() / 4f
                    line(12f + 6.8f * cos(a), 12f + 6.8f * sin(a), 12f + 9.5f * cos(a), 12f + 9.5f * sin(a))
                }
            }
            Glyph.Close -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
            Glyph.Lock -> {
                drawRoundRect(tint, p(5f, 10.5f), Size(14f * u, 10.5f * u), CornerRadius(2.5f * u), style = stroke)
                drawArc(tint, 180f, 180f, false, p(8f, 4f), Size(8f * u, 13f * u), style = stroke)
            }
            Glyph.Level -> {
                line(2.5f, 12f, 8f, 12f); line(16f, 12f, 21.5f, 12f)
                drawCircle(tint, 3f * u, p(12f, 12f), style = stroke)
            }
            Glyph.Volume -> {
                val spk = Path().apply {
                    moveTo(3.5f * u, 9.5f * u); lineTo(7.5f * u, 9.5f * u); lineTo(12f * u, 5f * u)
                    lineTo(12f * u, 19f * u); lineTo(7.5f * u, 14.5f * u); lineTo(3.5f * u, 14.5f * u); close()
                }
                drawPath(spk, tint, style = stroke)
                drawArc(tint, -45f, 90f, false, p(11f, 8f), Size(8f * u, 8f * u), style = stroke)
            }
            Glyph.Sound -> {
                drawCircle(tint, 7.5f * u, p(12f, 12f), style = stroke)
                drawCircle(tint, 3.5f * u, p(12f, 12f), style = Fill)
            }
            Glyph.Mirror -> {
                line(12f, 3f, 12f, 21f)
                val l = Path().apply { moveTo(9f * u, 6f * u); lineTo(3f * u, 18f * u); lineTo(9f * u, 18f * u); close() }
                val r = Path().apply { moveTo(15f * u, 6f * u); lineTo(21f * u, 18f * u); lineTo(15f * u, 18f * u); close() }
                drawPath(l, tint, style = stroke); drawPath(r, tint, style = Fill)
            }
            Glyph.Quality -> {
                drawRoundRect(tint, p(3f, 5f), Size(18f * u, 14f * u), CornerRadius(2.5f * u), style = stroke)
                line(6.5f, 15.5f, 10f, 11f); line(10f, 11f, 12.5f, 14f); line(12.5f, 14f, 14.5f, 12f); line(14.5f, 12f, 17.5f, 15.5f)
            }
            Glyph.Hud -> {
                line(4f, 19f, 4f, 13f); line(9f, 19f, 9f, 8f); line(14f, 19f, 14f, 11f); line(19f, 19f, 19f, 5f)
            }
            Glyph.Flame -> {
                val outer = Path().apply {
                    moveTo(12f * u, 2.5f * u)
                    cubicTo(15f * u, 7f * u, 19f * u, 10f * u, 19f * u, 14.5f * u)
                    cubicTo(19f * u, 18.5f * u, 15.8f * u, 21.5f * u, 12f * u, 21.5f * u)
                    cubicTo(8.2f * u, 21.5f * u, 5f * u, 18.5f * u, 5f * u, 14.5f * u)
                    cubicTo(5f * u, 11.5f * u, 7f * u, 9.5f * u, 8.5f * u, 8f * u)
                    cubicTo(8.6f * u, 10.5f * u, 9.6f * u, 12f * u, 10.8f * u, 12.4f * u)
                    cubicTo(10.4f * u, 8.5f * u, 11f * u, 5f * u, 12f * u, 2.5f * u)
                    close()
                }
                drawPath(outer, tint, style = stroke)
                drawCircle(tint, 2.4f * u, p(12f, 17f), style = Fill)
            }
            Glyph.Probe -> {
                drawCircle(tint, 6f * u, p(10.5f, 10.5f), style = stroke); line(15f, 15f, 20.5f, 20.5f)
            }
        }
    }
}

/** Draws [content] rotated about the centre, for glyphs that follow device orientation. */
fun DrawScope.rotated(degrees: Float, content: DrawScope.() -> Unit) = rotate(degrees) { content() }
