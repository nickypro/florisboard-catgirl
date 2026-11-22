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

    /**
     * How far recent taps have been landing from where the long-term statistics expect them. Grip and posture
     * change from one moment to the next (one thumb or two, lying down, walking), and that moves every tap by
     * much the same amount; this follows such a change within a few words. It is not saved.
     */
    private val recent = Stats()

    /** The last few taps on each key, for showing the user where their taps land. Not used for decoding. */
    private class Trail {
        val xy = FloatArray(2 * TRAIL_LENGTH)
        var size = 0
        var next = 0

        fun add(dx: Float, dy: Float) {
            xy[2 * next] = dx
            xy[2 * next + 1] = dy
            next = (next + 1) % TRAIL_LENGTH
            if (size < TRAIL_LENGTH) size++
        }
    }

    private val trails = HashMap<Char, Trail>()
    private var paramsCache = HashMap<Char, KeyParams>()
    private var slowCache = HashMap<Char, KeyParams>()
    private var globalCache: KeyParams? = null

    /** When false, [recent] is ignored: only the long-term statistics shape the model. */
    var followRecent = true
        set(value) {
            field = value
            invalidate()
        }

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
        slowCache = HashMap()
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
        val slow = slowParams(char)
        val params = if (!followRecent || recent.n <= 0f) {
            slow
        } else {
            val driftX = (recent.sx / (recent.n + RECENT_PRIOR)).coerceIn(-MAX_DRIFT, MAX_DRIFT)
            val driftY = (recent.sy / (recent.n + RECENT_PRIOR)).coerceIn(-MAX_DRIFT, MAX_DRIFT)
            KeyParams(
                (slow.meanX + driftX).coerceIn(-MAX_MEAN, MAX_MEAN),
                (slow.meanY + driftY).coerceIn(-MAX_MEAN, MAX_MEAN),
                slow.sdX, slow.sdY,
            )
        }
        paramsCache[char] = params
        return params
    }

    /** The distribution for [char] from the long-term statistics alone. */
    private fun slowParams(char: Char): KeyParams {
        slowCache[char]?.let { return it }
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
        slowCache[char] = params
        return params
    }

    /**
     * Log density of a tap at ([x], [y]) given that the user meant [key]. A small uniform component keeps a stray
     * tap from being treated as impossible.
     */
    fun logDensity(layout: KeyLayout, key: KeyGeom, x: Float, y: Float): Float {
        return keyLogDensity(layout, key, x, y, params(key.char))
    }

    /**
     * Log density of a tap at ([x], [y]) given that the user meant the space bar. The bar is treated as a line of
     * targets: anywhere along its inner width is equally good, and the density falls off beyond its ends and
     * above or below it.
     */
    fun logDensitySpace(layout: KeyLayout, x: Float, y: Float): Float {
        if (!layout.hasSpace) return OUTLIER_FLOOR
        return spaceLogDensity(layout, x, y, spaceParams())
    }

    /** The distribution of space bar taps: only the vertical centre and the spreads mean anything. */
    private fun spaceParams(): KeyParams {
        val g = if (adaptationEnabled) globalParams() else PRIOR
        var meanY = if (adaptationEnabled && space.n > 0f) {
            (KEY_MEAN_PRIOR * g.meanY + space.sy) / (KEY_MEAN_PRIOR + space.n)
        } else {
            g.meanY
        }
        if (adaptationEnabled && followRecent && recent.n > 0f) {
            meanY += (recent.sy / (recent.n + RECENT_PRIOR)).coerceIn(-MAX_DRIFT, MAX_DRIFT)
        }
        return KeyParams(0f, meanY.coerceIn(-MAX_MEAN, MAX_MEAN), g.sdX.coerceIn(MIN_SD, MAX_SD), g.sdY.coerceIn(MIN_SD, MAX_SD))
    }

    /** An unchanging copy of the fitted distributions, for readers on other threads. */
    fun freeze(): FrozenTouch {
        val keys = Array(Decoder.KEY_COUNT) { params(if (it < 26) 'a' + it else '\'') }
        val other = if (adaptationEnabled) globalParams().let {
            KeyParams(it.meanX, it.meanY, it.sdX.coerceIn(MIN_SD, MAX_SD), it.sdY.coerceIn(MIN_SD, MAX_SD))
        } else PRIOR
        return FrozenTouch(keys, other, spaceParams())
    }

    /** Records a confirmed tap: the user meant [key] and touched ([x], [y]). A negative [weight] takes one back. */
    fun learn(layout: KeyLayout, key: KeyGeom, x: Float, y: Float, weight: Float = 1f) {
        val dx = (x - key.centerX) / layout.unitW
        val dy = (y - key.centerY) / layout.unitH
        // A tap more than a key and a half away says nothing about how this user aims at this key.
        if (dx * dx + dy * dy > MAX_LEARN_DIST * MAX_LEARN_DIST) return
        if (weight > 0f) {
            trails.getOrPut(key.char) { Trail() }.add(dx, dy)
            // Measured against what the long-term statistics expected before this tap is added to them.
            val expected = if (adaptationEnabled) slowParams(key.char) else PRIOR
            recent.scale(RECENT_DECAY)
            recent.add(dx - expected.meanX, dy - expected.meanY, weight)
        }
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
        recent.clear()
        trails.clear()
        invalidate()
    }

    /** Forgets the short-term offset, for when the keyboard is put away and the next grip may differ. */
    fun resetRecent() {
        recent.clear()
        invalidate()
    }

    /** Per-key sample counts and fitted parameters, for display. */
    fun snapshot(): Map<Char, Pair<Float, KeyParams>> {
        return perKey.mapValues { (char, stats) -> stats.n to params(char) }
    }

    /**
     * The most recent taps on each key, oldest first, as offsets from the key centre in key units: x and y
     * alternating.
     */
    fun recentTaps(): Map<Char, FloatArray> {
        return trails.mapValues { (_, trail) ->
            FloatArray(2 * trail.size) { i ->
                val tap = (trail.next - trail.size + i / 2 + TRAIL_LENGTH) % TRAIL_LENGTH
                trail.xy[2 * tap + i % 2]
            }
        }
    }

    fun write(out: DataOutputStream) {
        out.writeInt(perKey.size)
        for ((char, s) in perKey) {
            out.writeChar(char.code)
            writeStats(out, s)
        }
        writeStats(out, global)
        writeStats(out, space)
        val taps = recentTaps()
        out.writeInt(taps.size)
        for ((char, xy) in taps) {
            out.writeChar(char.code)
            out.writeInt(xy.size / 2)
            for (v in xy) out.writeFloat(v)
        }
    }

    /** @param withTrails False for data written before recent taps were stored. */
    fun read(input: DataInputStream, withTrails: Boolean = true) {
        reset()
        repeat(input.readInt()) {
            val char = input.readChar()
            perKey[char] = readStats(input)
        }
        copyInto(global, readStats(input))
        copyInto(space, readStats(input))
        if (withTrails) {
            repeat(input.readInt()) {
                val char = input.readChar()
                val trail = Trail()
                repeat(input.readInt()) { trail.add(input.readFloat(), input.readFloat()) }
                trails[char] = trail
            }
        }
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

        // The short-term offset: each tap fades the ones before it by this factor (a memory of about 25 taps),
        // and the estimate is held back as if this many taps had landed exactly where expected.
        private const val RECENT_DECAY = 0.96f
        private const val RECENT_PRIOR = 6f
        private const val MAX_DRIFT = 0.3f
        private const val TRAIL_LENGTH = 16

        /** Share of taps assumed to be strays that land anywhere on the keyboard. */
        private const val OUTLIER_RATE = 0.006f
        private const val KEYBOARD_AREA = 40f
        private val OUTLIER_DENSITY = OUTLIER_RATE / KEYBOARD_AREA
        val OUTLIER_FLOOR: Float = ln(OUTLIER_DENSITY)

        private fun robust(logN: Float): Float {
            return ln((1f - OUTLIER_RATE) * exp(logN) + OUTLIER_DENSITY)
        }

        internal fun keyLogDensity(layout: KeyLayout, key: KeyGeom, x: Float, y: Float, p: KeyParams): Float {
            val dx = (x - key.centerX) / layout.unitW - p.meanX
            val dy = (y - key.centerY) / layout.unitH - p.meanY
            val zx = dx / p.sdX
            val zy = dy / p.sdY
            return robust(-0.5f * (zx * zx + zy * zy) - ln(2f * PI.toFloat() * p.sdX * p.sdY))
        }

        internal fun spaceLogDensity(layout: KeyLayout, x: Float, y: Float, p: KeyParams): Float {
            val innerLeft = layout.spaceLeft + 0.5f * layout.unitW
            val innerRight = layout.spaceRight - 0.5f * layout.unitW
            val dxPx = when {
                x < innerLeft -> x - innerLeft
                x > innerRight -> x - innerRight
                else -> 0f
            }
            val dx = dxPx / layout.unitW
            val dy = (y - (layout.spaceTop + layout.spaceBottom) / 2f) / layout.unitH - p.meanY
            val zx = dx / p.sdX
            val zy = dy / p.sdY
            val innerWidth = ((innerRight - innerLeft) / layout.unitW).coerceAtLeast(0f)
            val logNorm = ln(2f * PI.toFloat() * p.sdX * p.sdY) + ln(1f + innerWidth / (sqrt(2f * PI.toFloat()) * p.sdX))
            return robust(-0.5f * (zx * zx + zy * zy) - logNorm)
        }

        /** The distributions of a model that has learned nothing. */
        val UNLEARNED: FrozenTouch get() = FrozenTouch(Array(Decoder.KEY_COUNT) { PRIOR }, PRIOR, PRIOR)

        /** Sum of squared deviations from [mean], from running sums. */
        private fun sumSq(sqSum: Float, sum: Float, n: Float, mean: Float): Float {
            return (sqSum - 2f * mean * sum + n * mean * mean).coerceAtLeast(0f)
        }
    }
}

/**
 * The fitted distributions of a [TouchModel] at one moment. Nothing in it changes, so the keyboard's touch handling
 * can read it while the model itself is being updated on another thread.
 */
class FrozenTouch internal constructor(
    private val keys: Array<TouchModel.KeyParams>,
    private val other: TouchModel.KeyParams,
    private val space: TouchModel.KeyParams,
) {
    fun params(char: Char): TouchModel.KeyParams {
        val k = Decoder.keyIndex(char)
        return if (k >= 0) keys[k] else other
    }

    fun logDensity(layout: KeyLayout, key: KeyGeom, x: Float, y: Float): Float {
        return TouchModel.keyLogDensity(layout, key, x, y, params(key.char))
    }

    fun logDensitySpace(layout: KeyLayout, x: Float, y: Float): Float {
        if (!layout.hasSpace) return TouchModel.OUTLIER_FLOOR
        return TouchModel.spaceLogDensity(layout, x, y, space)
    }
}
