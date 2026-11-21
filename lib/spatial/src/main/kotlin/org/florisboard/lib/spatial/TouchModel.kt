/*
 * Copyright (C) 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.florisboard.lib.spatial

import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Where taps land relative to the key they were meant for.
 *
 * Every key gets a two-dimensional Gaussian in key units. With no data the Gaussian is centred on the key with a
 * prior spread; as confirmed taps come in, each key's centre and spread move toward what this user actually does.
 * Keys with few samples borrow from the average over all keys, so a consistent habit (say, tapping low and to the
 * right) is picked up after a few dozen taps rather than a few dozen per key.
 */
class TouchModel {
    /** Running sums of tap offsets (in key units, measured from the key centre) for one key or for all keys. */
    class Stats {
        var n = 0f
        var sx = 0f
        var sy = 0f
        var sxx = 0f
        var syy = 0f

        fun add(dx: Float, dy: Float, weight: Float) {
            n += weight
            sx += weight * dx
            sy += weight * dy
            sxx += weight * dx * dx
            syy += weight * dy * dy
        }

        fun scale(factor: Float) {
            n *= factor
            sx *= factor
            sy *= factor
            sxx *= factor
            syy *= factor
        }

        fun clear() = scale(0f)
    }

    /** The fitted distribution for one key. */
    class KeyParams(val meanX: Float, val meanY: Float, val sdX: Float, val sdY: Float)

    private val perKey = HashMap<Char, Stats>()
    private val global = Stats()
    private val space = Stats()
    private var paramsCache = HashMap<Char, KeyParams>()
    private var globalCache: KeyParams? = null

    /** Number of taps this model has learned from (after decay). */
    val sampleCount: Float get() = global.n

    /** When false the model ignores what it has learned and behaves as the prior. */
    var adaptationEnabled = true
        set(value) {
            field = value
            invalidate()
        }

    private fun invalidate() {
        paramsCache = HashMap()
        globalCache = null
    }

    private fun globalParams(): KeyParams {
        globalCache?.let { return it }
        val g = global
        val meanX = g.sx / (g.n + GLOBAL_MEAN_PRIOR)
        val meanY = g.sy / (g.n + GLOBAL_MEAN_PRIOR)
        val varX = (GLOBAL_VAR_PRIOR * PRIOR_SD_X * PRIOR_SD_X + sumSq(g.sxx, g.sx, g.n, meanX)) / (GLOBAL_VAR_PRIOR + g.n)
        val varY = (GLOBAL_VAR_PRIOR * PRIOR_SD_Y * PRIOR_SD_Y + sumSq(g.syy, g.sy, g.n, meanY)) / (GLOBAL_VAR_PRIOR + g.n)
        return KeyParams(meanX, meanY, sqrt(varX), sqrt(varY)).also { globalCache = it }
    }

    /** The current distribution for the key typing [char]. */
    fun params(char: Char): KeyParams {
        if (!adaptationEnabled) return PRIOR
        paramsCache[char]?.let { return it }
        val g = globalParams()
        val s = perKey[char]
        val params = if (s == null || s.n <= 0f) {
            KeyParams(g.meanX, g.meanY, g.sdX.coerceIn(MIN_SD, MAX_SD), g.sdY.coerceIn(MIN_SD, MAX_SD))
        } else {
            val meanX = ((KEY_MEAN_PRIOR * g.meanX + s.sx) / (KEY_MEAN_PRIOR + s.n)).coerceIn(-MAX_MEAN, MAX_MEAN)
            val meanY = ((KEY_MEAN_PRIOR * g.meanY + s.sy) / (KEY_MEAN_PRIOR + s.n)).coerceIn(-MAX_MEAN, MAX_MEAN)
            val varX = (KEY_VAR_PRIOR * g.sdX * g.sdX + sumSq(s.sxx, s.sx, s.n, meanX)) / (KEY_VAR_PRIOR + s.n)
            val varY = (KEY_VAR_PRIOR * g.sdY * g.sdY + sumSq(s.syy, s.sy, s.n, meanY)) / (KEY_VAR_PRIOR + s.n)
            KeyParams(meanX, meanY, sqrt(varX).coerceIn(MIN_SD, MAX_SD), sqrt(varY).coerceIn(MIN_SD, MAX_SD))
        }
        paramsCache[char] = params
        return params
    }

    /**
     * Log density of a tap at ([x], [y]) given that the user meant [key]. A small uniform component keeps a stray
     * tap from being treated as impossible.
     */
    fun logDensity(layout: KeyLayout, key: KeyGeom, x: Float, y: Float): Float {
        val p = params(key.char)
        val dx = (x - key.centerX) / layout.unitW - p.meanX
        val dy = (y - key.centerY) / layout.unitH - p.meanY
        val zx = dx / p.sdX
        val zy = dy / p.sdY
        val logN = -0.5f * (zx * zx + zy * zy) - ln(2f * PI.toFloat() * p.sdX * p.sdY)
        return robust(logN)
    }

    /**
     * Log density of a tap at ([x], [y]) given that the user meant the space bar. The bar is treated as a line of
     * targets: anywhere along its inner width is equally good, and the density falls off beyond its ends and
     * above or below it.
     */
    fun logDensitySpace(layout: KeyLayout, x: Float, y: Float): Float {
        if (!layout.hasSpace) return OUTLIER_FLOOR
        val g = if (adaptationEnabled) globalParams() else PRIOR
        val sdX = g.sdX.coerceIn(MIN_SD, MAX_SD)
        val sdY = g.sdY.coerceIn(MIN_SD, MAX_SD)
        val innerLeft = layout.spaceLeft + 0.5f * layout.unitW
        val innerRight = layout.spaceRight - 0.5f * layout.unitW
        val dxPx = when {
            x < innerLeft -> x - innerLeft
            x > innerRight -> x - innerRight
            else -> 0f
        }
        val spaceMeanY = if (adaptationEnabled && space.n > 0f) {
            (KEY_MEAN_PRIOR * g.meanY + space.sy) / (KEY_MEAN_PRIOR + space.n)
        } else {
            g.meanY
        }
        val dx = dxPx / layout.unitW
        val dy = (y - (layout.spaceTop + layout.spaceBottom) / 2f) / layout.unitH - spaceMeanY
        val zx = dx / sdX
        val zy = dy / sdY
        val innerWidth = ((innerRight - innerLeft) / layout.unitW).coerceAtLeast(0f)
        val logNorm = ln(2f * PI.toFloat() * sdX * sdY) + ln(1f + innerWidth / (sqrt(2f * PI.toFloat()) * sdX))
        return robust(-0.5f * (zx * zx + zy * zy) - logNorm)
    }

    /** Records a confirmed tap: the user meant [key] and touched ([x], [y]). A negative [weight] takes one back. */
    fun learn(layout: KeyLayout, key: KeyGeom, x: Float, y: Float, weight: Float = 1f) {
        val dx = (x - key.centerX) / layout.unitW
        val dy = (y - key.centerY) / layout.unitH
        // A tap more than a key and a half away says nothing about how this user aims at this key.
        if (dx * dx + dy * dy > MAX_LEARN_DIST * MAX_LEARN_DIST) return
        val s = perKey.getOrPut(key.char) { Stats() }
        s.add(dx, dy, weight)
        global.add(dx, dy, weight)
        if (s.n > KEY_DECAY_AT) s.scale(0.5f)
        if (global.n > GLOBAL_DECAY_AT) global.scale(0.5f)
        if (s.n < 0f) s.clear()
        if (global.n < 0f) global.clear()
        invalidate()
    }

    /** Records a confirmed space bar tap. Only the vertical position is informative. */
    fun learnSpace(layout: KeyLayout, y: Float, weight: Float = 1f) {
        if (!layout.hasSpace) return
        val dy = (y - (layout.spaceTop + layout.spaceBottom) / 2f) / layout.unitH
        if (dy * dy > 1f) return
        space.add(0f, dy, weight)
        if (space.n > KEY_DECAY_AT) space.scale(0.5f)
        if (space.n < 0f) space.clear()
        invalidate()
    }

    fun reset() {
        perKey.clear()
        global.clear()
        space.clear()
        invalidate()
    }

    /** Per-key sample counts and fitted parameters, for display. */
    fun snapshot(): Map<Char, Pair<Float, KeyParams>> {
        return perKey.mapValues { (char, stats) -> stats.n to params(char) }
    }

    fun write(out: DataOutputStream) {
        out.writeInt(perKey.size)
        for ((char, s) in perKey) {
            out.writeChar(char.code)
            writeStats(out, s)
        }
        writeStats(out, global)
        writeStats(out, space)
    }

    fun read(input: DataInputStream) {
        reset()
        repeat(input.readInt()) {
            val char = input.readChar()
            perKey[char] = readStats(input)
        }
        copyInto(global, readStats(input))
        copyInto(space, readStats(input))
        invalidate()
    }

    private fun writeStats(out: DataOutputStream, s: Stats) {
        out.writeFloat(s.n); out.writeFloat(s.sx); out.writeFloat(s.sy); out.writeFloat(s.sxx); out.writeFloat(s.syy)
    }

    private fun readStats(input: DataInputStream) = Stats().apply {
        n = input.readFloat(); sx = input.readFloat(); sy = input.readFloat()
        sxx = input.readFloat(); syy = input.readFloat()
    }

    private fun copyInto(dst: Stats, src: Stats) {
        dst.n = src.n; dst.sx = src.sx; dst.sy = src.sy; dst.sxx = src.sxx; dst.syy = src.syy
    }

    companion object {
        /** Prior spread of taps around a key centre, in key widths and key heights. */
        const val PRIOR_SD_X = 0.24f
        const val PRIOR_SD_Y = 0.24f
        private val PRIOR = KeyParams(0f, 0f, PRIOR_SD_X, PRIOR_SD_Y)

        // Confirmed taps are mostly those that hit their own key, which understates the true spread.
        // The floor keeps the model from growing overconfident on that truncated sample.
        private const val MIN_SD = 0.20f
        private const val MAX_SD = 0.45f
        private const val MAX_MEAN = 0.45f
        private const val MAX_LEARN_DIST = 1.5f

        // Pseudo-counts: how many taps of evidence the priors are worth.
        private const val GLOBAL_MEAN_PRIOR = 20f
        private const val GLOBAL_VAR_PRIOR = 40f
        private const val KEY_MEAN_PRIOR = 10f
        private const val KEY_VAR_PRIOR = 20f

        // Halving the sums once they pass these counts makes old habits fade.
        private const val KEY_DECAY_AT = 600f
        private const val GLOBAL_DECAY_AT = 6000f

        /** Share of taps assumed to be strays that land anywhere on the keyboard. */
        private const val OUTLIER_RATE = 0.006f
        private const val KEYBOARD_AREA = 40f
        private val OUTLIER_DENSITY = OUTLIER_RATE / KEYBOARD_AREA
        val OUTLIER_FLOOR: Float = ln(OUTLIER_DENSITY)

        private fun robust(logN: Float): Float {
            return ln((1f - OUTLIER_RATE) * exp(logN) + OUTLIER_DENSITY)
        }

        /** Sum of squared deviations from [mean], from running sums. */
        private fun sumSq(sqSum: Float, sum: Float, n: Float, mean: Float): Float {
            return (sqSum - 2f * mean * sum + n * mean * mean).coerceAtLeast(0f)
        }
    }
}
