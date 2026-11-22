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

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A static word list with unigram and bigram probabilities and a trie over the words' typing keys.
 *
 * Word ids are dense: [BOS] marks the start of a sentence, [UNK] stands for any word outside the list, and real
 * words follow. A word's *key* is what one types to produce it, folded with [foldWord] ("I'm" has the key "i'm",
 * "café" the key "cafe"). Several words may share a key ("polish" and "Polish").
 *
 * All probabilities are natural-log values.
 */
class LanguageModel private constructor(
    private val wordOffsets: IntArray,
    private val wordBlob: ByteArray,
    private val flags: ByteArray,
    private val uniLogP: ShortArray,
    private val contLogP: ShortArray,
    private val backoff: ShortArray,
    private val bigramOffsets: IntArray,
    private val bigramIds: IntArray,
    private val bigramLogP: ShortArray,
    val nodeChar: CharArray,
    val nodeFirstChild: IntArray,
    private val nodeChildCount: ByteArray,
    private val nodeMaxLogP: ShortArray,
    private val nodeTermOffsets: IntArray,
    private val termWords: IntArray,
) {
    /** Number of word ids, including [BOS] and [UNK]. */
    val size: Int get() = flags.size
    val nodeCount: Int get() = nodeChar.size
    val bigramCount: Int get() = bigramIds.size

    private val wordCache = arrayOfNulls<String>(size)
    private val keyCache = arrayOfNulls<String>(size)

    /** Number of letters from the root to each node. Children are stored after their parents. */
    private val nodeDepth = ByteArray(nodeChar.size).also { depth ->
        for (node in nodeChar.indices) {
            val first = nodeFirstChild[node]
            val d = (depth[node] + 1).toByte()
            for (child in first until first + (nodeChildCount[node].toInt() and 0xFF)) depth[child] = d
        }
    }

    /**
     * Unigram probability of typing a word at or below each node, and how often each key follows each other key
     * (see [pairLogP]). Both are derived once from the word list.
     */
    private val nodeMass = FloatArray(nodeChar.size)
    private val pairLogP = FloatArray(PAIR_ROWS * PAIR_COLS)

    init {
        val pairs = DoubleArray(PAIR_ROWS * PAIR_COLS)
        // Children come after their parents, so walking backwards sees every subtree before its root.
        for (node in nodeChar.indices.reversed()) {
            var own = 0.0
            for (ti in nodeTermOffsets[node] until nodeTermOffsets[node + 1]) {
                own += kotlin.math.exp((uniLogP[termWords[ti]] * SCALE).toDouble())
            }
            val row = if (node == ROOT) PAIR_START else pairIndex(nodeChar[node])
            var total = own
            val first = nodeFirstChild[node]
            for (child in first until first + (nodeChildCount[node].toInt() and 0xFF)) {
                total += nodeMass[child]
                val col = pairIndex(nodeChar[child])
                if (row >= 0 && col >= 0) pairs[row * PAIR_COLS + col] += nodeMass[child].toDouble()
            }
            if (row >= 0) pairs[row * PAIR_COLS + PAIR_END] += own
            nodeMass[node] = total.toFloat()
        }
        for (row in 0 until PAIR_ROWS) {
            var sum = 0.0
            for (col in 0 until PAIR_COLS) sum += pairs[row * PAIR_COLS + col]
            for (col in 0 until PAIR_COLS) {
                // A little smoothing: no pair of keys is impossible.
                val p = (pairs[row * PAIR_COLS + col] + 1e-4 * sum.coerceAtLeast(1e-9)) / (sum.coerceAtLeast(1e-9) * (1.0 + 1e-4 * PAIR_COLS))
                pairLogP[row * PAIR_COLS + col] = kotlin.math.ln(p).toFloat()
            }
        }
    }

    /** Unigram probability that a word is typed with the letters leading to [node] as its beginning. */
    fun mass(node: Int): Float = nodeMass[node]

    /**
     * Log probability that key [next] follows key [prev] inside a word, from letter pairs alone. [prev] is a key
     * index (see [pairIndex]) or [PAIR_START] for the first letter; [next] is a key index or [PAIR_END] for the
     * word ending.
     */
    fun pairLogP(prev: Int, next: Int): Float = pairLogP[prev * PAIR_COLS + next]

    fun word(id: Int): String {
        wordCache[id]?.let { return it }
        val start = wordOffsets[id]
        return String(wordBlob, start, wordOffsets[id + 1] - start, Charsets.UTF_8).also { wordCache[id] = it }
    }

    /** The typing key of a word: [word] folded with [foldWord]. */
    fun key(id: Int): String {
        keyCache[id]?.let { return it }
        return foldWord(word(id)).also { keyCache[id] = it }
    }

    fun isOffensive(id: Int): Boolean = flags[id].toInt() and FLAG_OFFENSIVE != 0

    /** Probability of the word with no context. */
    fun logP(id: Int): Float = uniLogP[id] * SCALE

    /** Probability of [id] following [prev]. */
    fun logP(prev: Int, id: Int): Float {
        val i = findBigram(prev, id)
        return if (i >= 0) bigramLogP[i] * SCALE else (backoff[prev] + contLogP[id]) * SCALE
    }

    private fun findBigram(prev: Int, id: Int): Int {
        var lo = bigramOffsets[prev]
        var hi = bigramOffsets[prev + 1] - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = bigramIds[mid]
            when {
                v < id -> lo = mid + 1
                v > id -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    /** The [count] likeliest words to follow [prev], best first. Only stored bigrams are considered. */
    fun topSuccessors(prev: Int, count: Int): IntArray {
        val start = bigramOffsets[prev]
        val end = bigramOffsets[prev + 1]
        val bestIds = IntArray(count) { -1 }
        val bestP = ShortArray(count) { Short.MIN_VALUE }
        for (i in start until end) {
            val id = bigramIds[i]
            if (id == UNK || id == BOS) continue
            val p = bigramLogP[i]
            if (p <= bestP[count - 1]) continue
            var j = count - 1
            while (j > 0 && bestP[j - 1] < p) {
                bestP[j] = bestP[j - 1]
                bestIds[j] = bestIds[j - 1]
                j--
            }
            bestP[j] = p
            bestIds[j] = id
        }
        val n = bestIds.indexOfFirst { it < 0 }.let { if (it < 0) count else it }
        return bestIds.copyOf(n)
    }

    // --- Trie ---

    fun childCount(node: Int): Int = nodeChildCount[node].toInt() and 0xFF

    /** How many letters [node] is away from the root. */
    fun depth(node: Int): Int = nodeDepth[node].toInt()

    /** Best unigram probability of any word at or below [node], in thousandths of a nat. */
    fun maxLogPRaw(node: Int): Int = nodeMaxLogP[node].toInt()

    /** Unigram probability of a word in the same units as [maxLogPRaw]. */
    fun logPRaw(id: Int): Int = uniLogP[id].toInt()

    /** Best unigram probability of any word at or below [node]. */
    fun maxLogP(node: Int): Float = nodeMaxLogP[node] * SCALE

    fun termStart(node: Int): Int = nodeTermOffsets[node]
    fun termEnd(node: Int): Int = nodeTermOffsets[node + 1]
    fun termWord(index: Int): Int = termWords[index]
    fun isTerminal(node: Int): Boolean = nodeTermOffsets[node + 1] > nodeTermOffsets[node]

    /** The child of [node] for [char], or -1. */
    fun child(node: Int, char: Char): Int {
        var lo = nodeFirstChild[node]
        var hi = lo + childCount(node) - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = nodeChar[mid]
            when {
                c < char -> lo = mid + 1
                c > char -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    /** The trie node spelling exactly [key], or -1. */
    fun nodeFor(key: CharSequence): Int {
        var node = ROOT
        for (c in key) {
            node = child(node, c)
            if (node < 0) return -1
        }
        return node
    }

    /** Ids of all words typed as [key] (already folded), likeliest first. Empty if there are none. */
    fun idsForKey(key: CharSequence): IntArray {
        val node = nodeFor(key)
        if (node < 0) return EMPTY
        val start = termStart(node)
        return IntArray(termEnd(node) - start) { termWords[start + it] }
    }

    /**
     * The id for [word] as written in running text: an exact match if there is one, otherwise the likeliest word
     * with the same key, otherwise [UNK].
     */
    fun idFor(word: CharSequence): Int {
        val ids = idsForKey(foldWord(word))
        if (ids.isEmpty()) return UNK
        for (id in ids) {
            if (word(id).contentEquals(word)) return id
        }
        return ids[0]
    }

    companion object {
        const val BOS = 0
        const val UNK = 1
        const val ROOT = 0
        const val FLAG_OFFENSIVE = 1

        /** Rows and columns of the letter pair table: the 27 keys, then word start (rows) or word end (columns). */
        const val PAIR_START = 27
        const val PAIR_END = 27
        private const val PAIR_ROWS = 28
        private const val PAIR_COLS = 28

        /** Index of a key in the letter pair table: a to z, then the apostrophe; -1 for anything else. */
        fun pairIndex(char: Char): Int = when (char) {
            in 'a'..'z' -> char - 'a'
            '\'' -> 26
            else -> -1
        }

        private const val MAGIC = 0x4D4C5346
        private const val VERSION = 1
        private const val SCALE = 0.001f
        private val EMPTY = IntArray(0)

        fun load(stream: InputStream): LanguageModel = load(stream.readBytes())

        fun load(bytes: ByteArray): LanguageModel {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(buf.int == MAGIC) { "Not a language model file" }
            val version = buf.int
            require(version == VERSION) { "Unsupported language model version $version" }
            val v = buf.int
            val t = buf.int
            val b = buf.int
            val blobLen = buf.int
            val termLen = buf.int
            buf.int // reserved
            fun ints(n: Int) = IntArray(n).also { buf.asIntBuffer().get(it); buf.position(buf.position() + 4 * n) }
            fun shorts(n: Int) = ShortArray(n).also {
                buf.asShortBuffer().get(it)
                buf.position(buf.position() + pad(2 * n))
            }
            fun bytes(n: Int) = ByteArray(n).also { buf.get(it); buf.position(buf.position() + pad(n) - n) }
            fun chars(n: Int) = CharArray(n).also {
                buf.asCharBuffer().get(it)
                buf.position(buf.position() + pad(2 * n))
            }
            val wordOffsets = ints(v + 1)
            val wordBlob = bytes(blobLen)
            val flags = bytes(v)
            val uni = shorts(v)
            val cont = shorts(v)
            val backoff = shorts(v)
            val bigramOffsets = ints(v + 1)
            val bigramIds = ints(b)
            val bigramLogP = shorts(b)
            val nodeChar = chars(t)
            val nodeFirstChild = ints(t)
            val nodeChildCount = bytes(t)
            val nodeMaxLogP = shorts(t)
            val nodeTermOffsets = ints(t + 1)
            val termWords = ints(termLen)
            return LanguageModel(
                wordOffsets, wordBlob, flags, uni, cont, backoff, bigramOffsets, bigramIds, bigramLogP,
                nodeChar, nodeFirstChild, nodeChildCount, nodeMaxLogP, nodeTermOffsets, termWords,
            )
        }

        private fun pad(n: Int) = (n + 3) and 3.inv()
    }
}
