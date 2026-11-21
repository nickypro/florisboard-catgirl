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

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Costs (negative log probabilities, in nats) of the ways typing goes wrong, and search limits. */
class DecoderConfig {
    /** Weight of the language model against the touch model. */
    var lmWeight = 1.0f

    /** A letter of the word was never tapped. */
    var omitCost = 5.0f

    /** One of a doubled letter was never tapped ("accomodate"). */
    var omitDoubleCost = 3.5f

    /** An apostrophe was left out, as most people do on a phone ("dont"). */
    var omitApostropheCost = 0.8f

    /** A tap that belongs to no letter of the word. */
    var insertCost = 7.0f

    /** The same key registered twice in a row. */
    var insertRepeatCost = 4.5f

    /** Two neighbouring letters were tapped in the wrong order. */
    var transposeCost = 5.5f

    /** A letter match costing at least this much counts against the edit budget. */
    var wildMatchCost = 4.5f

    /** The space between two words was never tapped. */
    var missedSpaceCost = 4.5f

    /** The space between two words was tapped but landed on a letter; added to how unlike a space tap it looks. */
    var spaceOnLetterCost = 3.0f

    /** Prior cost of an unknown string, on top of the model's probability of seeing any unknown word. */
    var oovBaseCost = 4.0f
    var oovPerCharCost = 1.7f

    /** Length beyond which an unknown string gets no costlier: long unknown words are mostly real compounds. */
    var oovLengthCap = 6

    /** Extra cost for offering a word longer than what has been typed. */
    var completionCost = 2.0f
    var completionPerCharCost = 0.25f

    var beamSize = 480
    var beamDelta = 17f
    var splitsPerLayer = 3
}

/** The words before the cursor that the language model conditions on. */
class DecodeContext(
    /** Language model id of the previous word; [LanguageModel.BOS] at the start of a sentence. */
    val prevId: Int,
    /** Folded key of the previous word for the user model, or null at the start of a sentence. */
    val prevKey: String?,
) {
    override fun equals(other: Any?) = other is DecodeContext && other.prevId == prevId && other.prevKey == prevKey
    override fun hashCode() = prevId * 31 + (prevKey?.hashCode() ?: 0)

    companion object {
        val SentenceStart = DecodeContext(LanguageModel.BOS, null)
    }
}

/** One reading of the taps. */
class Hypothesis(
    /** Canonical text: one word, or two separated by a space. */
    val text: String,
    /** Total cost; lower is likelier. */
    val cost: Float,
    val kind: Kind,
    /** Number of omissions, insertions, transpositions and far-off letters this reading assumes. */
    val edits: Int,
    /** True if the text contains a word flagged as possibly offensive. */
    val offensive: Boolean = false,
) {
    enum class Kind {
        /** The same letters the user typed. */
        LITERAL,
        /** A different word of roughly the typed length. */
        CORRECTION,
        /** Two words with the space restored. */
        SPLIT,
        /** A longer word that starts with what was typed. */
        COMPLETION,
    }
}

class DecodeResult(
    /** Folded key of what was typed. */
    val literalKey: String,
    /** Whether the typed letters spell a known word (built-in or learned). */
    val literalKnown: Boolean,
    val literalCost: Float,
    /** All readings, likeliest first. Always contains exactly one [Hypothesis.Kind.LITERAL]. */
    val hypotheses: List<Hypothesis>,
)

/**
 * Finds the words a sequence of taps most likely stands for.
 *
 * The search walks the dictionary trie one tap at a time, keeping a beam of partial words. A tap is matched to a
 * letter at a cost given by the touch model, so a tap near a key boundary is nearly free to read as either key
 * while a centred tap is not. Besides matching, a tap may be skipped, a letter may be assumed missing, two taps
 * may be swapped, and a word may end mid-sequence so that a second word follows without a space.
 *
 * The state after every tap is kept, so typing one more letter extends the previous search by one step.
 */
class Decoder(
    private val lm: LanguageModel,
    private val touch: TouchModel,
    private val user: UserModel,
    val config: DecoderConfig = DecoderConfig(),
) {
    private class Split(val layer: Int, val wordId: Int, val baseCost: Float, val edits: Int)

    /** Tokens after some number of taps, as parallel arrays. meta = edits | split index shl 4. */
    private class Layer(capacity: Int) {
        var size = 0
        var node = IntArray(capacity)
        var meta = IntArray(capacity)
        var cost = FloatArray(capacity)
        private var slots = IntArray(tableSize(capacity))

        fun clear() {
            size = 0
            slots.fill(0)
        }

        /** Adds a token or lowers the cost of the identical one already present. */
        fun add(n: Int, m: Int, c: Float) {
            val mask = slots.size - 1
            var h = (n * -0x61c88647 + m * 0x45d9f3b) and mask
            while (true) {
                val s = slots[h]
                if (s == 0) break
                val j = s - 1
                if (node[j] == n && meta[j] == m) {
                    if (c < cost[j]) cost[j] = c
                    return
                }
                h = (h + 1) and mask
            }
            if (size == node.size) {
                grow()
                add(n, m, c)
                return
            }
            node[size] = n
            meta[size] = m
            cost[size] = c
            slots[h] = ++size
        }

        private fun grow() {
            val cap = node.size * 2
            node = node.copyOf(cap)
            meta = meta.copyOf(cap)
            cost = cost.copyOf(cap)
            slots = IntArray(tableSize(cap))
            val mask = slots.size - 1
            for (j in 0 until size) {
                var h = (node[j] * -0x61c88647 + meta[j] * 0x45d9f3b) and mask
                while (slots[h] != 0) h = (h + 1) and mask
                slots[h] = j + 1
            }
        }

        fun snapshot() = Snapshot(node.copyOf(size), meta.copyOf(size), cost.copyOf(size))

        companion object {
            private fun tableSize(capacity: Int) = Integer.highestOneBit(capacity * 2 - 1) * 2
        }
    }

    private class Snapshot(val node: IntArray, val meta: IntArray, val cost: FloatArray) {
        val size: Int get() = node.size
    }

    // Session state: reused while the layout, context and leading taps stay the same.
    private var layout: KeyLayout? = null
    private var context: DecodeContext = DecodeContext.SentenceStart
    private var touchVersion = -1
    private val taps = ArrayList<Tap>()
    private val matchCosts = ArrayList<FloatArray>()
    private val spaceCosts = ArrayList<Float>()
    private val snapshots = ArrayList<Snapshot>()
    private val splits = ArrayList<Split>()
    private val splitCounts = ArrayList<Int>()
    private val scratch = Layer(4096)
    private var priorities = FloatArray(4096)
    private var order = IntArray(4096)

    private var userOovVersion = -1
    private var userOov: List<Pair<String, UserModel.Entry>> = emptyList()

    /** Bumped by the owner whenever the touch model has learned something, to drop cached search state. */
    var touchModelVersion = 0

    /**
     * Decodes [newTaps] typed on [newLayout] after [newContext].
     *
     * @param maxCompletions How many longer words to include; 0 when only the correction decision matters.
     */
    fun decode(
        newTaps: List<Tap>,
        newLayout: KeyLayout,
        newContext: DecodeContext,
        maxCompletions: Int = 3,
    ): DecodeResult {
        val literalKey = buildString { for (t in newTaps) append(t.baseChar) }
        if (newTaps.isEmpty() || newTaps.size > MAX_TAPS || newTaps.any { keyIndex(it.baseChar) < 0 }) {
            // Digits, symbols or an absurdly long run: nothing to decode, the text stands as typed.
            val literal = Hypothesis(literalKey, 0f, Hypothesis.Kind.LITERAL, 0)
            return DecodeResult(literalKey, false, 0f, listOf(literal))
        }
        sync(newTaps, newLayout, newContext)
        return collect(literalKey, maxCompletions)
    }

    /** Brings the cached layers in line with the requested input, recomputing only what changed. */
    private fun sync(newTaps: List<Tap>, newLayout: KeyLayout, newContext: DecodeContext) {
        var keep = 0
        if (layout === newLayout && context == newContext && touchVersion == touchModelVersion) {
            val limit = min(taps.size, newTaps.size)
            while (keep < limit && taps[keep] === newTaps[keep]) keep++
        } else {
            layout = newLayout
            context = newContext
            touchVersion = touchModelVersion
        }
        truncate(keep)
        if (snapshots.isEmpty()) {
            scratch.clear()
            scratch.add(LanguageModel.ROOT, 0, 0f)
            finishLayer(0)
        }
        for (i in keep until newTaps.size) {
            val tap = newTaps[i]
            taps.add(tap)
            matchCosts.add(computeMatchCosts(tap, newLayout))
            spaceCosts.add(computeSpaceCost(tap, newLayout))
            buildLayer(i + 1)
        }
    }

    private fun truncate(tapCount: Int) {
        while (taps.size > tapCount) {
            taps.removeAt(taps.size - 1)
            matchCosts.removeAt(matchCosts.size - 1)
            spaceCosts.removeAt(spaceCosts.size - 1)
        }
        if (snapshots.isEmpty()) return
        while (snapshots.size > tapCount + 1) snapshots.removeAt(snapshots.size - 1)
        while (splitCounts.size > tapCount + 1) splitCounts.removeAt(splitCounts.size - 1)
        val keepSplits = if (splitCounts.isEmpty()) 0 else splitCounts.last()
        while (splits.size > keepSplits) splits.removeAt(splits.size - 1)
        if (tapCount == 0 && taps.isEmpty() && snapshots.size == 1 && false) snapshots.clear()
    }

    /** Cost of reading [tap] as each key, relative to the key it fits best. */
    private fun computeMatchCosts(tap: Tap, layout: KeyLayout): FloatArray {
        val costs = FloatArray(KEY_COUNT) { IMPOSSIBLE }
        val typed = keyIndex(tap.baseChar)
        if (!tap.hasPosition || layout.indexOf(tap.baseChar) < 0) {
            costs[typed] = 0f
            return costs
        }
        var best = Float.NEGATIVE_INFINITY
        for (key in layout.keys) {
            val k = keyIndex(key.char)
            if (k < 0) continue
            val d = touch.logDensity(layout, key, tap.x, tap.y)
            costs[k] = d
            if (d > best) best = d
        }
        for (k in 0 until KEY_COUNT) {
            if (costs[k] != IMPOSSIBLE) costs[k] = best - costs[k]
        }
        return costs
    }

    /** Cost of reading [tap] as a space bar press that landed on a letter, relative to its best letter. */
    private fun computeSpaceCost(tap: Tap, layout: KeyLayout): Float {
        if (!tap.hasPosition || !layout.hasSpace) return IMPOSSIBLE
        var best = Float.NEGATIVE_INFINITY
        for (key in layout.keys) {
            val d = touch.logDensity(layout, key, tap.x, tap.y)
            if (d > best) best = d
        }
        return max(0f, best - touch.logDensitySpace(layout, tap.x, tap.y))
    }

    /** How many edits a finished reading of [tapCount] taps may contain. */
    private fun maxEdits(tapCount: Int) = when {
        tapCount <= 3 -> 1
        tapCount <= 9 -> 2
        else -> 3
    }

    /**
     * How many edits a partial reading may contain after [tapCount] taps. More generous than [maxEdits] early
     * on, because the input may still grow and an edit made at the first letter must survive until then.
     */
    private fun searchEdits(tapCount: Int) = if (tapCount <= 9) 2 else 3

    /** Builds the layer of tokens that have consumed [j] taps, from the layers before it. */
    private fun buildLayer(j: Int) {
        val cfg = config
        val out = scratch
        out.clear()
        val costs = matchCosts[j - 1]
        val budget = searchEdits(j)
        val prev = snapshots[j - 1]
        val repeat = j >= 2 && taps[j - 1].baseChar == taps[j - 2].baseChar
        val insertCost = if (repeat) cfg.insertRepeatCost else cfg.insertCost
        for (t in 0 until prev.size) {
            val node = prev.node[t]
            val meta = prev.meta[t]
            val cost = prev.cost[t]
            val edits = meta and EDIT_MASK
            // Match the tap to each next letter.
            val first = lm.nodeFirstChild[node]
            for (child in first until first + lm.childCount(node)) {
                val k = keyIndex(lm.nodeChar[child])
                if (k < 0) continue
                val mc = costs[k]
                if (mc >= IMPOSSIBLE) continue
                if (mc >= cfg.wildMatchCost) {
                    if (edits < budget) out.add(child, meta + 1, cost + mc)
                } else {
                    out.add(child, meta, cost + mc)
                }
            }
            // The tap is spurious.
            if (edits < budget && taps[j - 1].hasPosition) out.add(node, meta + 1, cost + insertCost)
        }
        // Two taps in swapped order.
        if (j >= 2) {
            val before = snapshots[j - 2]
            val firstTap = matchCosts[j - 2]
            for (t in 0 until before.size) {
                val meta = before.meta[t]
                if ((meta and EDIT_MASK) >= budget) continue
                val node = before.node[t]
                val cost = before.cost[t] + cfg.transposeCost
                val f1 = lm.nodeFirstChild[node]
                for (c1 in f1 until f1 + lm.childCount(node)) {
                    val k1 = keyIndex(lm.nodeChar[c1])
                    if (k1 < 0) continue
                    val second = costs[k1] // the later tap is the earlier letter
                    if (second >= cfg.wildMatchCost) continue
                    val f2 = lm.nodeFirstChild[c1]
                    for (c2 in f2 until f2 + lm.childCount(c1)) {
                        val k2 = keyIndex(lm.nodeChar[c2])
                        if (k2 < 0 || k2 == k1) continue
                        val firstCost = firstTap[k2]
                        if (firstCost >= cfg.wildMatchCost) continue
                        out.add(c2, meta + 1, cost + firstCost + second)
                    }
                }
            }
        }
        // The previous tap was a space that landed on a letter: a word ended one tap earlier.
        val spaceCost = spaceCosts[j - 1]
        if (spaceCost < IMPOSSIBLE && j >= 2) {
            val from = if (j >= 2) splitCounts[j - 2] else 0
            val to = splitCounts[j - 1]
            for (s in from until to) {
                val split = splits[s]
                out.add(LanguageModel.ROOT, (s + 1) shl SPLIT_SHIFT, split.baseCost + spaceCost + cfg.spaceOnLetterCost)
            }
        }
        finishLayer(j)
    }

    /** Adds omissions and word breaks to the layer in [scratch], prunes it and stores it as layer [j]. */
    private fun finishLayer(j: Int) {
        val cfg = config
        val layer = scratch
        val budget = searchEdits(j)
        // A letter that was never tapped. Only tokens present before this step are extended, so at most one
        // letter in a row is assumed missing; an apostrophe may additionally be skipped for free.
        var bestPriority = Float.MAX_VALUE
        val original = layer.size
        for (t in 0 until original) {
            val p = layer.cost[t] - cfg.lmWeight * lm.maxLogP(layer.node[t])
            if (p < bestPriority) bestPriority = p
        }
        val limit = bestPriority + cfg.beamDelta
        for (t in 0 until original) {
            val node = layer.node[t]
            val meta = layer.meta[t]
            val cost = layer.cost[t]
            val edits = meta and EDIT_MASK
            val parentChar = lm.nodeChar[node]
            val first = lm.nodeFirstChild[node]
            for (child in first until first + lm.childCount(node)) {
                val ch = lm.nodeChar[child]
                if (ch == '\'') {
                    val c = cost + cfg.omitApostropheCost
                    layer.add(child, meta, c)
                } else if (edits < budget) {
                    val c = cost + if (ch == parentChar) cfg.omitDoubleCost else cfg.omitCost
                    if (c - cfg.lmWeight * lm.maxLogP(child) <= limit) layer.add(child, meta + 1, c)
                }
            }
        }
        // A word ends here and another begins with no space tapped.
        val splitsBefore = splits.size
        if (j >= 1) addSplits(j, layer)
        for (s in splitsBefore until splits.size) {
            layer.add(LanguageModel.ROOT, (s + 1) shl SPLIT_SHIFT, splits[s].baseCost + cfg.missedSpaceCost)
        }
        prune(layer)
        if (snapshots.size > j) snapshots[j] = layer.snapshot() else snapshots.add(layer.snapshot())
        if (splitCounts.size > j) splitCounts[j] = splits.size else splitCounts.add(splits.size)
    }

    /** Records the best complete first words at layer [j] as places where a second word may start. */
    private fun addSplits(j: Int, layer: Layer) {
        val cfg = config
        val n = cfg.splitsPerLayer
        val bestCost = FloatArray(n) { Float.MAX_VALUE }
        val bestWord = IntArray(n) { -1 }
        val bestEdits = IntArray(n)
        for (t in 0 until layer.size) {
            val meta = layer.meta[t]
            if (meta ushr SPLIT_SHIFT != 0) continue
            val node = layer.node[t]
            for (ti in lm.termStart(node) until lm.termEnd(node)) {
                val w = lm.termWord(ti)
                val c = layer.cost[t] + cfg.lmWeight * lmCost(context, w, lm.word(w))
                if (c >= bestCost[n - 1]) continue
                // Keep one entry per word, cheapest first.
                var existing = -1
                for (q in 0 until n) if (bestWord[q] == w) existing = q
                if (existing >= 0 && bestCost[existing] <= c) continue
                var q = if (existing >= 0) existing else n - 1
                while (q > 0 && bestCost[q - 1] > c) {
                    bestCost[q] = bestCost[q - 1]; bestWord[q] = bestWord[q - 1]; bestEdits[q] = bestEdits[q - 1]
                    q--
                }
                bestCost[q] = c; bestWord[q] = w; bestEdits[q] = meta and EDIT_MASK
            }
        }
        for (q in 0 until n) {
            if (bestWord[q] >= 0 && splits.size < MAX_SPLITS) {
                splits.add(Split(j, bestWord[q], bestCost[q], bestEdits[q]))
            }
        }
    }

    private fun prune(layer: Layer) {
        val cfg = config
        val size = layer.size
        if (priorities.size < size) {
            priorities = FloatArray(size * 2)
            order = IntArray(size * 2)
        }
        var best = Float.MAX_VALUE
        for (t in 0 until size) {
            val p = layer.cost[t] - cfg.lmWeight * lm.maxLogP(layer.node[t])
            priorities[t] = p
            if (p < best) best = p
        }
        val limit = best + cfg.beamDelta
        var kept = 0
        for (t in 0 until size) {
            if (priorities[t] <= limit) order[kept++] = t
        }
        if (kept > cfg.beamSize) {
            selectSmallest(order, kept, cfg.beamSize, priorities)
            kept = cfg.beamSize
        }
        // Compact in place. Indices in [order] are not sorted after selection, so copy through temporaries.
        val nodes = IntArray(kept) { layer.node[order[it]] }
        val metas = IntArray(kept) { layer.meta[order[it]] }
        val costs = FloatArray(kept) { layer.cost[order[it]] }
        System.arraycopy(nodes, 0, layer.node, 0, kept)
        System.arraycopy(metas, 0, layer.meta, 0, kept)
        System.arraycopy(costs, 0, layer.cost, 0, kept)
        layer.size = kept
    }

    /** Partially sorts [idx] so its first [k] entries have the smallest [keys]. */
    private fun selectSmallest(idx: IntArray, n: Int, k: Int, keys: FloatArray) {
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val pivot = keys[idx[(lo + hi) ushr 1]]
            var i = lo
            var j = hi
            while (i <= j) {
                while (keys[idx[i]] < pivot) i++
                while (keys[idx[j]] > pivot) j--
                if (i <= j) {
                    val tmp = idx[i]; idx[i] = idx[j]; idx[j] = tmp
                    i++; j--
                }
            }
            if (k - 1 <= j) hi = j else if (k - 1 >= i) lo = i else return
        }
    }

    /** Language model cost of [wordId] after [ctx], blended with the user's own history. */
    private fun lmCost(ctx: DecodeContext, wordId: Int, word: String): Float {
        val base = lm.logP(ctx.prevId, wordId)
        val a = user.weight()
        if (a <= 0f) return -base
        val pu = user.probability(ctx.prevKey, foldWord(word))
        if (pu <= 0f) return -base - UserModel.safeLn(1f - a)
        return -UserModel.safeLn((1f - a) * exp(base) + a * pu)
    }

    /** Cost of a string no model knows: the chance of any unknown word here, spread over strings of its length. */
    private fun oovCost(ctx: DecodeContext, key: String): Float {
        val cfg = config
        val base = lm.logP(ctx.prevId, LanguageModel.UNK) - cfg.oovBaseCost -
            cfg.oovPerCharCost * min(key.length, cfg.oovLengthCap)
        val a = user.weight()
        val pu = if (a > 0f) user.probability(ctx.prevKey, key) else 0f
        if (pu <= 0f) return -base
        return -UserModel.safeLn((1f - a) * exp(base) + a * pu)
    }

    private fun collect(literalKey: String, maxCompletions: Int): DecodeResult {
        val cfg = config
        val n = taps.size
        val last = snapshots[n]
        val budget = maxEdits(n)
        val found = HashMap<String, Hypothesis>()
        fun offer(text: String, cost: Float, kind: Hypothesis.Kind, edits: Int, offensive: Boolean = false) {
            val old = found[text]
            if (old == null || cost < old.cost) found[text] = Hypothesis(text, cost, kind, edits, offensive)
        }

        // The typed letters themselves, scored outside the beam so they can never be pruned away.
        var literalSpatial = 0f
        for (i in 0 until n) literalSpatial += matchCosts[i][keyIndex(taps[i].baseChar)]
        val literalIds = lm.idsForKey(literalKey)
        var literalCost = Float.MAX_VALUE
        var literalText = literalKey
        for (id in literalIds) {
            val c = literalSpatial + cfg.lmWeight * lmCost(context, id, lm.word(id))
            if (c < literalCost) {
                literalCost = c
                literalText = lm.word(id)
            }
        }
        val userEntry = user.entry(literalKey)
        val literalKnown = literalIds.isNotEmpty() ||
            (userEntry != null && (userEntry.kept || userEntry.count >= KNOWN_AFTER))
        if (literalIds.isEmpty()) {
            literalCost = literalSpatial + cfg.lmWeight * oovCost(context, literalKey)
            literalText = userEntry?.form ?: literalKey
        }

        // Complete words in the final layer.
        for (t in 0 until last.size) {
            val node = last.node[t]
            if (!lm.isTerminal(node)) continue
            val meta = last.meta[t]
            val edits = meta and EDIT_MASK
            val splitIndex = meta ushr SPLIT_SHIFT
            if (splitIndex == 0) {
                if (edits > budget) continue
                for (ti in lm.termStart(node) until lm.termEnd(node)) {
                    val w = lm.termWord(ti)
                    val word = lm.word(w)
                    val isLiteral = foldWord(word) == literalKey
                    if (isLiteral) continue // scored above
                    offer(
                        word, last.cost[t] + cfg.lmWeight * lmCost(context, w, word), Hypothesis.Kind.CORRECTION,
                        edits, lm.isOffensive(w),
                    )
                }
            } else {
                val split = splits[splitIndex - 1]
                if (edits + split.edits > 2) continue
                val firstWord = lm.word(split.wordId)
                val ctx = DecodeContext(split.wordId, foldWord(firstWord))
                for (ti in lm.termStart(node) until lm.termEnd(node)) {
                    val w = lm.termWord(ti)
                    val word = lm.word(w)
                    val c = last.cost[t] + cfg.lmWeight * lmCost(ctx, w, word)
                    val offensive = lm.isOffensive(w) || lm.isOffensive(split.wordId)
                    offer("$firstWord $word", c, Hypothesis.Kind.SPLIT, edits + split.edits, offensive)
                }
            }
        }

        // Words the user taught the keyboard, which the trie does not contain.
        val plausible = plausibleKeys()
        val userWeight = user.weight()
        for ((key, entry) in userOovWords()) {
            if (key == literalKey || kotlin.math.abs(key.length - n) > 2) continue
            if (!roughlyFits(key, plausible)) continue
            val pu = userWeight * user.probability(context.prevKey, key)
            if (pu <= 0f) continue
            val spatial = alignCost(key, budget)
            if (spatial >= IMPOSSIBLE) continue
            offer(entry.form, spatial - cfg.lmWeight * UserModel.safeLn(pu), Hypothesis.Kind.CORRECTION, 1)
        }

        // Longer words that start with what was typed.
        if (maxCompletions > 0) {
            addCompletions(last, budget, maxCompletions, literalKey, found)
        }

        found.remove(literalText)
        val all = ArrayList<Hypothesis>(found.size + 1)
        all.addAll(found.values)
        all.add(Hypothesis(literalText, literalCost, Hypothesis.Kind.LITERAL, 0))
        all.sortBy { it.cost }
        return DecodeResult(literalKey, literalKnown, literalCost, all)
    }

    /** For each tap, a bit set of the keys it could reasonably have been aimed at. */
    private fun plausibleKeys(): IntArray {
        val wild = config.wildMatchCost
        return IntArray(taps.size) { i ->
            var mask = 0
            val costs = matchCosts[i]
            for (k in 0 until KEY_COUNT) if (costs[k] < wild) mask = mask or (1 shl k)
            mask
        }
    }

    /** Cheap test that rules out words sharing too few letters with the taps to be worth aligning. */
    private fun roughlyFits(key: String, plausible: IntArray): Boolean {
        var misses = 0
        for (j in key.indices) {
            val k = keyIndex(key[j])
            if (k < 0) return false
            val bit = 1 shl k
            val hit = (j < plausible.size && plausible[j] and bit != 0) ||
                (j >= 1 && j - 1 < plausible.size && plausible[j - 1] and bit != 0) ||
                (j + 1 < plausible.size && plausible[j + 1] and bit != 0)
            if (!hit && key[j] != '\'' && ++misses > 2) return false
        }
        return true
    }

    private fun userOovWords(): List<Pair<String, UserModel.Entry>> {
        if (userOovVersion != user.wordsVersion) {
            userOov = user.entries().filter { lm.nodeFor(it.key) < 0 || !lm.isTerminal(lm.nodeFor(it.key)) }
                .map { it.key to it.value }
            userOovVersion = user.wordsVersion
        }
        return userOov
    }

    private fun addCompletions(
        last: Snapshot,
        budget: Int,
        maxCompletions: Int,
        literalKey: String,
        found: HashMap<String, Hypothesis>,
    ) {
        val cfg = config
        // The cheapest tokens that still have letters below them.
        val candidates = ArrayList<Int>()
        for (t in 0 until last.size) {
            if (last.meta[t] ushr SPLIT_SHIFT != 0) continue
            if ((last.meta[t] and EDIT_MASK) > min(budget, 1)) continue
            if (lm.childCount(last.node[t]) == 0) continue
            candidates.add(t)
        }
        candidates.sortBy { last.cost[it] - cfg.lmWeight * lm.maxLogP(last.node[it]) }
        val results = ArrayList<Hypothesis>()
        val seen = HashSet<Int>()
        for (t in candidates.take(COMPLETION_TOKENS)) {
            val node = last.node[t]
            val depth = depthOf(node)
            for (w in bestBelow(node, if (results.isEmpty()) maxCompletions + 1 else 2)) {
                if (!seen.add(w)) continue
                if (lm.isOffensive(w)) continue
                val word = lm.word(w)
                val extra = foldWord(word).length - depth
                if (extra <= 0) continue
                val c = last.cost[t] + cfg.lmWeight * lmCost(context, w, word) +
                    cfg.completionCost + cfg.completionPerCharCost * extra
                results.add(Hypothesis(word, c, Hypothesis.Kind.COMPLETION, last.meta[t] and EDIT_MASK))
            }
        }
        // Learned words complete by plain prefix.
        for ((key, entry) in userOovWords()) {
            if (key.length <= literalKey.length || !key.startsWith(literalKey)) continue
            val pu = user.weight() * user.probability(context.prevKey, key)
            if (pu <= 0f) continue
            val c = -cfg.lmWeight * UserModel.safeLn(pu) + cfg.completionCost +
                cfg.completionPerCharCost * (key.length - literalKey.length)
            results.add(Hypothesis(entry.form, c, Hypothesis.Kind.COMPLETION, 0))
        }
        results.sortBy { it.cost }
        var added = 0
        for (h in results) {
            if (added >= maxCompletions) break
            if (found.containsKey(h.text)) continue
            found[h.text] = h
            added++
        }
    }

    private fun depthOf(node: Int): Int {
        // Children are stored after their parents level by level, so depth is found by walking levels.
        var depth = 0
        var levelStart = 0
        var levelEnd = 1
        while (node >= levelEnd) {
            val nextStart = levelEnd
            var nextEnd = levelEnd
            // The last node of this level with children marks where the next level ends.
            var i = levelEnd - 1
            while (i >= levelStart) {
                val cc = lm.childCount(i)
                if (cc > 0) {
                    nextEnd = lm.nodeFirstChild[i] + cc
                    break
                }
                i--
            }
            if (nextEnd == nextStart) break
            levelStart = nextStart
            levelEnd = nextEnd
            depth++
        }
        return depth
    }

    /** The [count] likeliest words strictly below [node] by unigram probability, best first. */
    private fun bestBelow(node: Int, count: Int): List<Int> {
        // Best-first walk: a node's bound is the best probability anywhere in its subtree.
        val heapNodes = ArrayList<Int>()
        val out = ArrayList<Int>(count)
        val first = lm.nodeFirstChild[node]
        for (child in first until first + lm.childCount(node)) heapNodes.add(child)
        var guard = 0
        while (out.size < count && heapNodes.isNotEmpty() && guard++ < 400) {
            var bi = 0
            for (i in 1 until heapNodes.size) {
                if (lm.maxLogP(heapNodes[i]) > lm.maxLogP(heapNodes[bi])) bi = i
            }
            val cur = heapNodes.removeAt(bi)
            val bound = lm.maxLogP(cur)
            var emitted = false
            for (ti in lm.termStart(cur) until lm.termEnd(cur)) {
                val w = lm.termWord(ti)
                if (lm.logP(w) >= bound - 0.0015f && !out.contains(w)) {
                    out.add(w)
                    emitted = true
                    break
                }
            }
            val f = lm.nodeFirstChild[cur]
            if (emitted) {
                // The rest of this subtree may still hold good words; re-queue its children.
                for (child in f until f + lm.childCount(cur)) heapNodes.add(child)
            } else {
                for (child in f until f + lm.childCount(cur)) heapNodes.add(child)
            }
        }
        return out
    }

    /**
     * Cheapest way to read the current taps as [key], by dynamic programming. Used for learned words, which are
     * not in the trie. Returns [IMPOSSIBLE] if more than [budget] edits would be needed.
     */
    private fun alignCost(key: String, budget: Int): Float {
        val alignment = align(key, taps, matchCosts, config) ?: return IMPOSSIBLE
        return if (alignment.edits > budget) IMPOSSIBLE else alignment.cost
    }

    /** Which letter of a word each tap was matched to. */
    class Alignment(val cost: Float, val edits: Int, val letterOfTap: IntArray)

    /**
     * Aligns [taps] with the letters of [key] without a session, for learning from a committed word.
     * [Alignment.letterOfTap] holds, for each tap, the index of the letter it stands for or -1.
     */
    fun align(key: String, taps: List<Tap>, layout: KeyLayout): Alignment? {
        val costs = taps.map { computeMatchCosts(it, layout) }
        return align(key, taps, costs, config)
    }

    companion object {
        const val IMPOSSIBLE = 1e9f

        /** How many times an unknown word must be typed and left standing before it counts as known. */
        const val KNOWN_AFTER = 3f
        private const val MAX_TAPS = 40
        private const val MAX_SPLITS = 2047
        private const val EDIT_MASK = 0xF
        private const val SPLIT_SHIFT = 4
        private const val COMPLETION_TOKENS = 12

        /** Letters a to z, then the apostrophe. */
        const val KEY_COUNT = 27

        fun keyIndex(char: Char): Int = when (char) {
            in 'a'..'z' -> char - 'a'
            '\'' -> 26
            else -> -1
        }

        private fun align(key: String, taps: List<Tap>, costs: List<FloatArray>, cfg: DecoderConfig): Alignment? {
            val n = taps.size
            val m = key.length
            for (c in key) if (keyIndex(c) < 0) return null
            // d[i][j]: cheapest cost of explaining the first i taps with the first j letters.
            val d = Array(n + 1) { FloatArray(m + 1) { IMPOSSIBLE } }
            val op = Array(n + 1) { ByteArray(m + 1) }
            d[0][0] = 0f
            for (i in 0..n) {
                for (j in 0..m) {
                    val cur = d[i][j]
                    if (cur >= IMPOSSIBLE) continue
                    if (j < m) {
                        // letter j omitted
                        val ch = key[j]
                        val oc = when {
                            ch == '\'' -> cfg.omitApostropheCost
                            j > 0 && key[j - 1] == ch -> cfg.omitDoubleCost
                            else -> cfg.omitCost
                        }
                        if (cur + oc < d[i][j + 1]) { d[i][j + 1] = cur + oc; op[i][j + 1] = 2 }
                    }
                    if (i < n) {
                        // tap i spurious
                        val ic = if (i > 0 && taps[i].baseChar == taps[i - 1].baseChar) cfg.insertRepeatCost else cfg.insertCost
                        if (cur + ic < d[i + 1][j]) { d[i + 1][j] = cur + ic; op[i + 1][j] = 3 }
                        if (j < m) {
                            val mc = costs[i][keyIndex(key[j])]
                            if (mc < IMPOSSIBLE && cur + mc < d[i + 1][j + 1]) { d[i + 1][j + 1] = cur + mc; op[i + 1][j + 1] = 1 }
                        }
                        if (i + 1 < n && j + 1 < m) {
                            val a = costs[i][keyIndex(key[j + 1])]
                            val b = costs[i + 1][keyIndex(key[j])]
                            if (a < cfg.wildMatchCost && b < cfg.wildMatchCost) {
                                val tc = cur + a + b + cfg.transposeCost
                                if (tc < d[i + 2][j + 2]) { d[i + 2][j + 2] = tc; op[i + 2][j + 2] = 4 }
                            }
                        }
                    }
                }
            }
            if (d[n][m] >= IMPOSSIBLE) return null
            val letterOfTap = IntArray(n) { -1 }
            var edits = 0
            var i = n
            var j = m
            while (i > 0 || j > 0) {
                when (op[i][j].toInt()) {
                    1 -> {
                        if (costs[i - 1][keyIndex(key[j - 1])] >= cfg.wildMatchCost) edits++
                        letterOfTap[i - 1] = j - 1; i--; j--
                    }
                    2 -> { if (key[j - 1] != '\'') edits++; j-- }
                    3 -> { edits++; i-- }
                    4 -> { edits++; letterOfTap[i - 1] = j - 2; letterOfTap[i - 2] = j - 1; i -= 2; j -= 2 }
                    else -> return null
                }
            }
            return Alignment(d[n][m], edits, letterOfTap)
        }
    }
}
