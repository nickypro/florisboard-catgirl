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
import kotlin.math.ln

/**
 * What the keyboard has learned about one user's vocabulary: which words they type and how often, which words
 * follow which, and which corrections they have rejected.
 *
 * Words are stored under their folded key (see [foldWord]). Counts decay over time so the model follows the user's
 * current habits and stays bounded in size.
 */
class UserModel {
    class Entry(var form: String, var count: Float, var kept: Boolean = false)

    private val words = HashMap<String, Entry>()
    private val pairs = HashMap<String, Float>()
    private val contextTotals = HashMap<String, Float>()
    private val rejected = HashMap<String, Int>()
    private var total = 0f
    private var version = 0

    val wordCount: Int get() = words.size
    val totalCount: Float get() = total

    /** Changes whenever the set of learned words changes, so callers can cache derived structures. */
    val wordsVersion: Int get() = version

    fun entry(key: String): Entry? = words[key]

    /** Count of [key] typed after [prevKey]. */
    fun pairCount(prevKey: String, key: String): Float = pairs[pairKey(prevKey, key)] ?: 0f

    fun contextTotal(prevKey: String): Float = contextTotals[prevKey] ?: 0f

    /**
     * True if the user has undone the correction from [typedKey] to [correctedKey] often enough that it should
     * not be made any more. A single undo may be a slip of the finger; a second one is a pattern.
     */
    fun isRejected(typedKey: String, correctedKey: String): Boolean {
        return (rejected[pairKey(typedKey, correctedKey)] ?: 0) >= REJECT_AFTER
    }

    /** True if the user has said, by undoing a correction or by picking it verbatim, that [key] is a word. */
    fun isKept(key: String): Boolean = words[key]?.kept == true

    /** All learned words as (key, entry). */
    fun entries(): Collection<Map.Entry<String, Entry>> = words.entries

    /**
     * Probability that the next word is [key] according to this user's history alone, or 0 if there is none.
     * Mixes how often the word follows [prevKey] with how often it is typed at all.
     */
    fun probability(prevKey: String?, key: String): Float {
        val e = words[key] ?: return 0f
        if (total <= 0f) return 0f
        val uni = e.count / (total + UNIGRAM_SMOOTHING)
        if (prevKey == null) return uni
        val ctx = contextTotals[prevKey] ?: return uni
        val pair = pairs[pairKey(prevKey, key)] ?: 0f
        val lambda = ctx / (ctx + CONTEXT_SMOOTHING)
        return lambda * (pair / ctx) + (1f - lambda) * uni
    }

    /** How much weight the user's history gets against the built-in model, between 0 and [MAX_WEIGHT]. */
    fun weight(): Float = MAX_WEIGHT * total / (total + WEIGHT_HALF_AT)

    /** Records that the user committed [form] after [prevKey] (null at the start of a sentence). */
    fun learn(prevKey: String?, form: String, weight: Float = 1f) {
        val key = foldWord(form)
        if (key.isEmpty() || key.length > MAX_WORD_LENGTH) return
        val e = words[key]
        if (e == null) {
            if (weight <= 0f) return
            words[key] = Entry(form, weight)
            version++
        } else {
            e.count = (e.count + weight).coerceAtLeast(0f)
            // Remember the spelling the user uses most recently, unless it is just sentence capitalisation.
            if (weight > 0f && form != e.form && form.none { it.isUpperCase() } == e.form.none { it.isUpperCase() }) {
                e.form = form
            }
        }
        total = (total + weight).coerceAtLeast(0f)
        if (prevKey != null) {
            val pk = pairKey(prevKey, key)
            val updated = ((pairs[pk] ?: 0f) + weight)
            if (updated <= 0f) pairs.remove(pk) else pairs[pk] = updated
            val ctx = (contextTotals[prevKey] ?: 0f) + weight
            if (ctx <= 0f) contextTotals.remove(prevKey) else contextTotals[prevKey] = ctx
        }
        if (total > DECAY_AT) decay()
    }

    /** The user typed [typed], the keyboard changed it to [corrected], and the user undid that and then edited the word. */
    fun reject(typed: String, corrected: String) {
        val key = pairKey(foldWord(typed), foldWord(corrected))
        rejected[key] = (rejected[key] ?: 0) + 1
    }

    /** Marks [form] as a word the user wants left alone. */
    fun keep(form: String) {
        val key = foldWord(form)
        if (key.isEmpty() || key.length > MAX_WORD_LENGTH) return
        val e = words.getOrPut(key) { Entry(form, 0f).also { version++ } }
        e.kept = true
        e.count += KEEP_BOOST
        total += KEEP_BOOST
    }

    /** Forgets a learned word entirely. Returns true if it was known. */
    fun forget(form: String): Boolean {
        val key = foldWord(form)
        val e = words.remove(key) ?: return false
        total = (total - e.count).coerceAtLeast(0f)
        version++
        return true
    }

    private fun decay() {
        total = 0f
        val it = words.entries.iterator()
        while (it.hasNext()) {
            val e = it.next().value
            e.count *= 0.5f
            if (e.count < 0.4f && !e.kept) it.remove() else total += e.count
        }
        contextTotals.clear()
        val pit = pairs.entries.iterator()
        while (pit.hasNext()) {
            val p = pit.next()
            val c = p.value * 0.5f
            val sep = p.key.indexOf(SEP)
            if (c < 0.4f || !words.containsKey(p.key.substring(sep + 1))) {
                pit.remove()
            } else {
                p.setValue(c)
                val ctx = p.key.substring(0, sep)
                contextTotals[ctx] = (contextTotals[ctx] ?: 0f) + c
            }
        }
        version++
    }

    fun reset() {
        words.clear()
        pairs.clear()
        contextTotals.clear()
        rejected.clear()
        total = 0f
        version++
    }

    fun write(out: DataOutputStream) {
        out.writeInt(words.size)
        for ((key, e) in words) {
            out.writeUTF(key); out.writeUTF(e.form); out.writeFloat(e.count); out.writeBoolean(e.kept)
        }
        out.writeInt(pairs.size)
        for ((key, count) in pairs) {
            out.writeUTF(key); out.writeFloat(count)
        }
        out.writeInt(rejected.size)
        for ((key, count) in rejected) {
            out.writeUTF(key); out.writeInt(count)
        }
    }

    fun read(input: DataInputStream) {
        reset()
        repeat(input.readInt()) {
            val key = input.readUTF()
            val e = Entry(input.readUTF(), input.readFloat(), input.readBoolean())
            words[key] = e
            total += e.count
        }
        repeat(input.readInt()) {
            val key = input.readUTF()
            val count = input.readFloat()
            pairs[key] = count
            val ctx = key.substring(0, key.indexOf(SEP))
            contextTotals[ctx] = (contextTotals[ctx] ?: 0f) + count
        }
        repeat(input.readInt()) { rejected[input.readUTF()] = input.readInt() }
        version++
    }

    companion object {
        const val MAX_WEIGHT = 0.2f
        private const val WEIGHT_HALF_AT = 500f
        private const val UNIGRAM_SMOOTHING = 50f
        private const val CONTEXT_SMOOTHING = 15f
        private const val KEEP_BOOST = 3f
        private const val REJECT_AFTER = 2
        private const val DECAY_AT = 40000f
        private const val MAX_WORD_LENGTH = 32
        private const val SEP = '\u0001'

        private fun pairKey(a: String, b: String) = a + SEP + b

        /** Log of [p], with a floor so that zero does not become negative infinity. */
        fun safeLn(p: Float): Float = if (p > 1e-30f) ln(p) else -69f
    }
}
