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

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/** Settings for deciding which key a tap was meant for. */
class ResolverConfig {
    /** Master switch. When false every tap types the key it landed on. */
    var enabled = true

    /** Whether targets follow where this user's taps actually land. */
    var useTouch = true

    /** Whether keys that are likely to come next get more room. */
    var useLanguage = true

    /**
     * Weight of what is likely to come next against where the tap landed. Below 1 on purpose: at full weight
     * ordinary text gains almost nothing more, while names and other unknown words start losing letters.
     */
    var languageWeight = 0.7f

    /** The same, when the letters so far begin no known word and only letter pairs are left to go by. */
    var pairWeight = 0.5f

    /** Share of probability spread evenly over all keys. It bounds how unlikely any key can be judged. */
    var floor = 0.05f

    /** Half-size, as a share of the key, of the zone around a key's centre that always types that key. */
    var anchorX = 0.25f
    var anchorY = 0.25f

    /** How far outside a key's edge, in key widths and heights, a tap may land and still be given to that key. */
    var reachX = 0.25f
    var reachY = 0.25f

    /** How much better (in nats) another key must explain a tap before the tap is taken from the key it hit. */
    var margin = 0.5f

    /** Whether a tap on the top strip of the space bar, mid-word, may be read as the letter above it. */
    var rescueFromSpace = true

    /** Height of that strip in key heights. Below it the space bar always types a space. */
    var spaceReach = 0.3f
    var spaceMargin = 1.5f

    /** How many of the likeliest next words are looked at individually. */
    var topWords = 48
}

/**
 * Decides, at the moment a finger comes down, which key the tap was meant for.
 *
 * A tap in the middle of a key always types that key. A tap near an edge is weighed between the keys around it:
 * where this user's taps for each key usually land (from the touch model), and how likely each key is to come next
 * given the letters typed so far and the word before. The effect is that likely letters have bigger targets and
 * that targets sit where the user's thumbs actually go, without any key ever becoming unreachable.
 *
 * Reads only immutable data, so it may be called from the thread that handles touches while the engine is busy.
 */
class KeyResolver(
    private val lm: LanguageModel,
    val config: ResolverConfig = ResolverConfig(),
) {
    /** A learned word the dictionary does not have, with its share of the user's typing. */
    class UserWord(val key: String, val probability: Float)

    /** Learned words and how much weight they get. Replaced as a whole by the engine. */
    @Volatile
    var userWords: List<UserWord> = emptyList()

    @Volatile
    var userWeight = 0f

    private class TopWords(val prevId: Int, val keys: Array<String>, val p: FloatArray, val rest: Float)

    @Volatile
    private var topCache: TopWords? = null

    /** What comes next: log probabilities per key (see [Decoder.keyIndex]) and, at [END], of the word ending. */
    class Prior(val logP: FloatArray, val weight: Float, val fromWords: Boolean)

    private fun topWords(prevId: Int): TopWords {
        topCache?.let { if (it.prevId == prevId) return it }
        val ids = lm.topSuccessors(prevId, config.topWords)
        val keys = Array(ids.size) { lm.key(ids[it]) }
        val p = FloatArray(ids.size) { exp(lm.logP(prevId, ids[it])) }
        var sum = 0f
        for (v in p) sum += v
        return TopWords(prevId, keys, p, (1f - sum).coerceIn(0.05f, 1f)).also { topCache = it }
    }

    /**
     * The chance of each key coming next after [prefix] (the letters of the word so far) following [context].
     * Null when there is nothing to go by, for example when the text so far contains digits.
     */
    fun prior(prefix: CharSequence, context: DecodeContext): Prior? {
        val cfg = config
        val key = foldWord(prefix)
        for (c in key) if (Decoder.keyIndex(c) < 0) return null
        val p = DoubleArray(COUNT)
        var fromWords = false
        val node = lm.nodeFor(key)
        if (node >= 0) {
            // The likeliest next words after the previous word count individually; everything else is taken to
            // be distributed as words are in general.
            val top = topWords(context.prevId)
            var end = 0.0
            for (ti in lm.termStart(node) until lm.termEnd(node)) end += exp(lm.logP(lm.termWord(ti))).toDouble()
            p[END] = end * top.rest
            val first = lm.nodeFirstChild[node]
            for (child in first until first + lm.childCount(node)) {
                val k = Decoder.keyIndex(lm.nodeChar[child])
                if (k >= 0) p[k] = lm.mass(child).toDouble() * top.rest
            }
            for (i in top.keys.indices) add(p, top.keys[i], key, top.p[i].toDouble())
        }
        val userShare = userWeight
        val learned = userWords
        if (userShare > 0f && learned.isNotEmpty()) {
            var any = false
            for (w in learned) {
                if (w.key.length >= key.length && w.key.startsWith(key)) {
                    if (!any) {
                        for (i in 0 until COUNT) p[i] *= (1.0 - userShare)
                        any = true
                    }
                    add(p, w.key, key, userShare.toDouble() * w.probability)
                }
            }
        }
        var total = 0.0
        for (v in p) total += v
        val out = FloatArray(COUNT)
        val weight: Float
        if (total > 0.0) {
            fromWords = true
            weight = cfg.languageWeight
            for (i in 0 until COUNT) out[i] = ln(((1f - cfg.floor) * (p[i] / total) + cfg.floor * FLAT[i])).toFloat()
        } else {
            // No word starts like this (a name, a typo further back): fall back on which letters tend to follow
            // which, which says less and so counts for less.
            val prev = if (key.isEmpty()) LanguageModel.PAIR_START else LanguageModel.pairIndex(key[key.length - 1])
            if (prev < 0) return null
            weight = cfg.pairWeight
            for (i in 0 until COUNT) {
                val pairP = exp(lm.pairLogP(prev, i)).toDouble()
                out[i] = ln((1f - cfg.floor) * pairP + cfg.floor * FLAT[i]).toFloat()
            }
        }
        return Prior(out, weight, fromWords)
    }

    private fun add(p: DoubleArray, word: String, prefix: String, mass: Double) {
        if (word.length < prefix.length || !word.startsWith(prefix)) return
        if (word.length == prefix.length) {
            p[END] += mass
        } else {
            val k = Decoder.keyIndex(word[prefix.length])
            if (k >= 0) p[k] += mass
        }
    }

    /** True if a tap at ([x], [y]) on [hit] is not open to question, so that no [prior] need be worked out. */
    fun isSettled(layout: KeyLayout, x: Float, y: Float, hit: Char?): Boolean {
        val cfg = config
        if (!cfg.enabled || hit == null) return true
        if (hit == ' ') return !cfg.rescueFromSpace || !layout.hasSpace || y - layout.spaceTop > cfg.spaceReach * layout.unitH
        val index = layout.indexOf(hit)
        if (index < 0) return true
        val key = layout.keys[index]
        return abs(x - key.centerX) <= cfg.anchorX * (key.right - key.left) &&
            abs(y - key.centerY) <= cfg.anchorY * (key.bottom - key.top)
    }

    /**
     * Returns the character of the key a tap at ([x], [y]) should type.
     *
     * @param hit The key the tap landed on: a lowercase letter, a space for the space bar, or null for any other
     *  key or no key. Null is returned unchanged; those keys are never reassigned.
     * @param prior What is likely to come next, or null to go by position alone.
     */
    fun resolve(layout: KeyLayout, touch: FrozenTouch, x: Float, y: Float, hit: Char?, prior: Prior?): Char? {
        val cfg = config
        if (!cfg.enabled || hit == null) return hit
        val model = if (cfg.useTouch) touch else TouchModel.UNLEARNED
        val language = if (cfg.useLanguage) prior else null
        if (hit == ' ') return resolveSpace(layout, model, x, y, language)
        val hitIndex = layout.indexOf(hit)
        if (hitIndex < 0) return hit
        val hitKey = layout.keys[hitIndex]
        if (abs(x - hitKey.centerX) <= cfg.anchorX * (hitKey.right - hitKey.left) &&
            abs(y - hitKey.centerY) <= cfg.anchorY * (hitKey.bottom - hitKey.top)
        ) {
            return hit
        }
        val hitScore = score(layout, model, hitKey, x, y, language)
        var best = hitKey
        var bestScore = hitScore
        val reachX = cfg.reachX * layout.unitW
        val reachY = cfg.reachY * layout.unitH
        for (key in layout.keys) {
            if (key === hitKey) continue
            if (max(key.left - x, x - key.right) > reachX || max(key.top - y, y - key.bottom) > reachY) continue
            val s = score(layout, model, key, x, y, language)
            if (s > bestScore) {
                best = key
                bestScore = s
            }
        }
        return if (best !== hitKey && bestScore - hitScore >= cfg.margin) best.char else hit
    }

    private fun score(layout: KeyLayout, touch: FrozenTouch, key: KeyGeom, x: Float, y: Float, prior: Prior?): Float {
        val density = touch.logDensity(layout, key, x, y)
        if (prior == null) return density
        val k = Decoder.keyIndex(key.char)
        return density + prior.weight * (if (k >= 0) prior.logP[k] else LOG_UNLISTED)
    }

    /**
     * A tap that landed on the space bar. It stays a space unless it is on the bar's top strip, the word so far
     * is clearly unfinished, and the letter above is clearly what comes next. Turning a meant space into a letter
     * glues two words together, so the bar gets the benefit of the doubt.
     */
    private fun resolveSpace(layout: KeyLayout, touch: FrozenTouch, x: Float, y: Float, prior: Prior?): Char {
        val cfg = config
        if (!cfg.rescueFromSpace || prior == null || !prior.fromWords || !layout.hasSpace) return ' '
        if (y - layout.spaceTop > cfg.spaceReach * layout.unitH) return ' '
        val spaceScore = touch.logDensitySpace(layout, x, y) + prior.weight * prior.logP[END]
        var best: KeyGeom? = null
        var bestScore = spaceScore + cfg.spaceMargin
        val reachX = cfg.reachX * layout.unitW
        for (key in layout.keys) {
            // Only keys sitting right on top of the bar.
            if (abs(key.bottom - layout.spaceTop) > 0.1f * layout.unitH) continue
            if (max(key.left - x, x - key.right) > reachX) continue
            val s = score(layout, touch, key, x, y, prior)
            if (s > bestScore) {
                best = key
                bestScore = s
            }
        }
        return best?.char ?: ' '
    }

    companion object {
        /** Index of "the word ends here" in [Prior.logP]. */
        const val END = Decoder.KEY_COUNT
        private const val COUNT = Decoder.KEY_COUNT + 1

        /** The shape of the evenly spread share: a word ends after about one tap in six. */
        private const val FLAT_END = 0.16f
        private val FLAT = FloatArray(COUNT) { if (it == END) FLAT_END else (1f - FLAT_END) / Decoder.KEY_COUNT }

        /** For keys that are no letter of the model's alphabet. */
        private val LOG_UNLISTED = ln(0.01f)
    }
}
