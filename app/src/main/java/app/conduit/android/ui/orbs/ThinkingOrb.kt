// Ported from thinking-orbs' official SwiftUI port, ThinkingOrbsKit
// (github.com/Jakubantalik/Libraries.dev, packages/thinking-orbs/ports/ios).
//
// MIT License
//
// Copyright (c) 2026 Jakub Antalik
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all
// copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
// SOFTWARE.

package app.conduit.android.ui.orbs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.rememberReduceMotion
import java.util.concurrent.atomic.AtomicLong

/** Shared monotonic clock origin so visible [ThinkingOrb] instances stay in phase. */
object OrbClock {
    private val originNanos = AtomicLong(Long.MIN_VALUE)
    @Volatile var isHeldStillForTests: Boolean = false

    internal fun elapsedSeconds(frameNanos: Long): Double {
        var origin = originNanos.get()
        if (origin == Long.MIN_VALUE) {
            originNanos.compareAndSet(Long.MIN_VALUE, frameNanos)
            origin = originNanos.get()
        }
        return (frameNanos - origin).coerceAtLeast(0L) / 1_000_000_000.0
    }
}

/** Quantises ink to 8-bit sRGB channels identically to iOS `ThinkingOrb.ink`. */
internal fun orbInk(white: Double, alpha: Double, tint: Color?, isDark: Boolean): Color {
    val w = white.coerceIn(0.0, 1.0)
    val a = alpha.coerceIn(0.0, 1.0).toFloat()
    fun q(v: Double) = roundAwayFromZero(v).toInt().coerceIn(0, 255) / 255f
    if (tint == null) return q((if (isDark) 1.0 - w else w) * 255.0).let { Color(it, it, it, a) }
    fun ch(c: Float) = q((c * 255.0).let { if (isDark) it * (1.0 - w) else it + (255.0 - it) * w })
    return Color(ch(tint.red), ch(tint.green), ch(tint.blue), a)
}

/**
 * Procedural dotted orb rendered vector-crisp on Compose [Canvas]. Freezes to one
 * deterministic static frame under Reduce Motion or [paused]; always hidden from accessibility.
 */
@Composable
fun ThinkingOrb(
    state: OrbState = OrbState.Working,
    size: OrbSize = OrbSize.Px64,
    dark: Boolean = AppearanceSettings.isDark,
    speed: Double = 1.0,
    paused: Boolean = false,
    displaySize: Dp? = null,
    tint: Color? = null,
    modifier: Modifier = Modifier,
) {
    val isStill = rememberReduceMotion() || paused || OrbClock.isHeldStillForTests
    val preset = remember(state, size) { resolvePreset(state, size) }
    val effSpeed = preset.speed * speed
    val staticFrame = remember(preset, size, effSpeed, isStill) {
        if (isStill) orbFrame(preset, size.value, OrbSpec.REDUCED_MOTION_T * effSpeed) else null
    }
    val drawScratch = remember { OrbScratch() }
    val clockSeconds = remember { mutableDoubleStateOf(OrbSpec.REDUCED_MOTION_T) }

    LaunchedEffect(isStill) {
        if (isStill) return@LaunchedEffect
        while (true) withFrameNanos { clockSeconds.doubleValue = OrbClock.elapsedSeconds(it) }
    }

    Canvas(modifier.size(displaySize ?: size.px.dp).clearAndSetSemantics {}) {
        val zoom = this.size.width / size.value.toFloat()
        if (zoom <= 0f) return@Canvas
        val frame = staticFrame ?: orbFrame(preset, size.value, clockSeconds.doubleValue * effSpeed, drawScratch)
        scale(zoom, zoom, Offset.Zero) {
            for (l in frame.lines) {
                drawLine(orbInk(l.white, l.a, tint, dark), Offset(l.x1.toFloat(), l.y1.toFloat()), Offset(l.x2.toFloat(), l.y2.toFloat()), l.w.toFloat())
            }
            for (d in frame.dots) {
                drawCircle(orbInk(d.white, d.a, tint, dark), d.r.toFloat(), Offset(d.x.toFloat(), d.y.toFloat()))
            }
        }
    }
}
