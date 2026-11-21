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
package org.florisboard.lib.spatial.sim

import org.florisboard.lib.spatial.KeyGeom
import org.florisboard.lib.spatial.KeyLayout
import org.florisboard.lib.spatial.Tap
import java.util.Random

/**
 * How one simulated person types: how scattered their taps are, where they tend to land relative to the key
 * centre, and how often they slip in ways other than missing the key.
 *
 * Spreads and offsets are in key units. The defaults are in the range reported for thumb typing on phones:
 * a tap spread of roughly a quarter of a key, which on its own puts a few percent of taps on a neighbouring key.
 */
class TypistProfile(
    val name: String,
    val sdX: Float = 0.20f,
    val sdY: Float = 0.20f,
    /** Systematic offset of every tap. */
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    /** Spread of each key's own additional offset, drawn once per typist. */
    val perKeySd: Float = 0.06f,
    /** Extra offset toward the keyboard centre for keys left and right of it, as two thumbs produce. */
    val thumbPull: Float = 0f,
    val omitRate: Float = 0.006f,
    val insertRate: Float = 0.004f,
    val transposeRate: Float = 0.004f,
    val missedSpaceRate: Float = 0.01f,
    /** Chance that an apostrophe is simply not typed. */
    val skipApostropheRate: Float = 0.8f,
    /** Chance that a tap goes somewhere unrelated. */
    val strayRate: Float = 0.003f,
)

/** What a simulated typist produced for one word, or for two words run together. */
class TypedWord(
    val intended: List<String>,
    val taps: List<Tap>,
) {
    val typed: String get() = buildString { for (t in taps) append(t.char) }
}

class Typist(
    private val layout: KeyLayout,
    private val profile: TypistProfile,
    seed: Long,
) {
    private val rng = Random(seed)
    private val keyOffsetX = HashMap<Char, Float>()
    private val keyOffsetY = HashMap<Char, Float>()
    private val centreX: Float

    init {
        val setup = Random(seed xor 0x5DEECE66DL)
        for (key in layout.keys) {
            keyOffsetX[key.char] = setup.nextGaussian().toFloat() * profile.perKeySd
            keyOffsetY[key.char] = setup.nextGaussian().toFloat() * profile.perKeySd
        }
        centreX = (layout.keys.minOf { it.left } + layout.keys.maxOf { it.right }) / 2f
    }

    /** Types [word]; with [next] given, the space before it may be missed and both come out as one run. */
    fun type(word: String, next: String? = null): TypedWord {
        val taps = ArrayList<Tap>()
        typeInto(word, taps)
        if (next != null && rng.nextFloat() < profile.missedSpaceRate) {
            typeInto(next, taps)
            return TypedWord(listOf(word, next), taps)
        }
        return TypedWord(listOf(word), taps)
    }

    private fun typeInto(word: String, out: MutableList<Tap>) {
        val chars = word.toMutableList()
        // Swap two neighbouring letters.
        var i = 0
        while (i < chars.size - 1) {
            if (chars[i].isLetter() && chars[i + 1].isLetter() && chars[i] != chars[i + 1] &&
                rng.nextFloat() < profile.transposeRate
            ) {
                val tmp = chars[i]; chars[i] = chars[i + 1]; chars[i + 1] = tmp
                i++
            }
            i++
        }
        for (ch in chars) {
            if (ch == '\'') {
                if (rng.nextFloat() >= profile.skipApostropheRate) out.add(Tap.literal('\''))
                continue
            }
            val key = layout.indexOf(ch.lowercaseChar()).let { if (it < 0) null else layout.keys[it] }
            if (key == null) {
                out.add(Tap.literal(ch))
                continue
            }
            if (chars.size > 1 && rng.nextFloat() < profile.omitRate) continue
            out.add(tapAt(key, ch.isUpperCase()))
            if (rng.nextFloat() < profile.insertRate) {
                // A bounce: the same finger lands again close by.
                out.add(tapAt(key, false))
            }
        }
    }

    private fun tapAt(key: KeyGeom, upper: Boolean): Tap {
        while (true) {
            var x: Float
            var y: Float
            if (rng.nextFloat() < profile.strayRate) {
                val any = layout.keys[rng.nextInt(layout.keys.size)]
                x = any.centerX
                y = any.centerY
            } else {
                val pull = profile.thumbPull * Math.signum(centreX - key.centerX)
                x = key.centerX + layout.unitW *
                    (profile.offsetX + pull + keyOffsetX[key.char]!! + rng.nextGaussian().toFloat() * profile.sdX)
                y = key.centerY + layout.unitH *
                    (profile.offsetY + keyOffsetY[key.char]!! + rng.nextGaussian().toFloat() * profile.sdY)
            }
            val hit = hitTest(x, y) ?: continue // landed on no letter key: the typist notices and tries again
            val ch = if (upper) hit.char.uppercaseChar() else hit.char
            return Tap(x, y, ch)
        }
    }

    private fun hitTest(x: Float, y: Float): KeyGeom? {
        for (key in layout.keys) {
            if (x >= key.left && x < key.right && y >= key.top && y < key.bottom) return key
        }
        return null
    }
}
