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

import org.florisboard.lib.spatial.KeyLayout
import org.florisboard.lib.spatial.LanguageModel
import org.florisboard.lib.spatial.SpatialEngine
import org.florisboard.lib.spatial.Tap
import org.florisboard.lib.spatial.foldWord
import java.util.Random

/** Tallies for a run that follows every finger movement through the keyboard. */
class KeyStats {
    var words = 0
    var literalErrors = 0
    var finalErrors = 0

    /** Letter taps that were aimed (not strays), and how many typed something other than the aim. */
    var taps = 0
    var tapErrors = 0

    /** Taps that landed on the wrong key and were given to the right one. */
    var saved = 0

    /** Taps that landed on the right key and were given to a wrong one. */
    var stolen = 0

    /** Letter taps that typed a space, and space taps that typed a letter. */
    var letterAsSpace = 0
    var spaceAsLetter = 0
    var spaceTaps = 0

    /** Space taps that landed on the bar and were turned into a letter. */
    var spaceStolen = 0
    var resolveNanos = 0L
    var resolves = 0
    val examples = HashMap<String, ArrayList<String>>()

    fun example(kind: String, text: String) {
        val list = examples.getOrPut(kind) { ArrayList() }
        if (list.size < 30) list.add(text)
    }

    fun line(label: String): String = String.format(
        "%-38s keys wrong %5.2f%% (saved %5d, stolen %4d) | letter->space %5.3f%% space->letter %5.2f%% (bar taken %d) | " +
            "words wrong as typed %5.2f%% -> after autocorrect %5.2f%% | %.1f us/tap",
        label, 100.0 * tapErrors / taps.coerceAtLeast(1), saved, stolen,
        100.0 * letterAsSpace / taps.coerceAtLeast(1), 100.0 * spaceAsLetter / spaceTaps.coerceAtLeast(1), spaceStolen,
        100.0 * literalErrors / words.coerceAtLeast(1), 100.0 * finalErrors / words.coerceAtLeast(1),
        resolveNanos / 1000.0 / resolves.coerceAtLeast(1),
    )
}

/**
 * Types text through the whole keyboard: every finger movement is first turned into a key (by the engine's
 * [SpatialEngine.resolveKey] or by plain hit testing), a tap on the space bar ends the word, and each finished word
 * goes through autocorrect.
 */
class KeyEvaluator(
    private val lm: LanguageModel,
    private val layout: KeyLayout,
) {
    private val wordRegex = Regex("[A-Za-z]+(?:'[A-Za-z]+)*")
    private val behaviour = Random(99)

    fun run(
        engine: SpatialEngine,
        typist: Typist,
        lines: List<String>,
        resolve: Boolean,
        learn: Boolean,
        skipWords: Int = 0,
        lowercase: Boolean = false,
    ): KeyStats {
        val stats = KeyStats()
        engine.config.learning = learn
        engine.resolverConfig.enabled = resolve
        var seenWords = 0
        for (rawLine in lines) {
            val line = if (lowercase) rawLine.lowercase() else rawLine
            val before = StringBuilder()
            val matches = wordRegex.findAll(line).toList()
            var cursor = 0
            var m = 0
            while (m < matches.size) {
                val match = matches[m]
                before.append(line, cursor, match.range.first)
                val word = withApostrophe(match.value)
                val next = matches.getOrNull(m + 1)?.takeIf {
                    it.range.first == match.range.last + 2 && line[match.range.last + 1] == ' '
                }
                val aimed = typist.aim(word, next?.value?.let { withApostrophe(it) })
                val intended = aimed.intended.joinToString(" ")
                val count = seenWords >= skipWords
                seenWords += aimed.intended.size

                // Run the finger movements through the keyboard.
                val context = StringBuilder(before)
                val typedParts = ArrayList<String>()
                val committedParts = ArrayList<String>()
                val current = ArrayList<Tap>()
                val typedSoFar = StringBuilder()
                fun finishWord() {
                    if (current.isEmpty()) return
                    val result = engine.suggest(current, layout, context, maxAlternatives = 0)
                    val committed = result.autoCorrection?.text ?: result.typed
                    typedParts.add(result.typed)
                    committedParts.add(committed)
                    if (learn) engine.commit(ArrayList(current), layout, context.toString(), result.typed, committed)
                    context.append(committed).append(' ')
                    current.clear()
                    typedSoFar.setLength(0)
                }
                for (aim in aimed.aims) {
                    if (!aim.positioned) {
                        current.add(Tap.literal(aim.intended))
                        typedSoFar.append(aim.intended)
                        continue
                    }
                    val hit = typist.keyAt(aim.x, aim.y)
                    var key = hit
                    if (resolve) {
                        val t0 = System.nanoTime()
                        key = engine.resolveKey(layout, aim.x, aim.y, hit, typedSoFar, context)
                        stats.resolveNanos += System.nanoTime() - t0
                        stats.resolves++
                    }
                    if (count) {
                        if (aim.intended == ' ') {
                            stats.spaceTaps++
                            if (key != ' ') stats.spaceAsLetter++
                            if (hit == ' ' && key != ' ') {
                                stats.spaceStolen++
                                stats.example("space taken", "$typedSoFar + space -> $key  (meant $intended)")
                            }
                        } else if (!aim.stray) {
                            stats.taps++
                            if (key != aim.intended) stats.tapErrors++
                            if (key == ' ') stats.letterAsSpace++
                            if (hit != aim.intended && key == aim.intended) {
                                stats.saved++
                                stats.example("saved", "$typedSoFar + $hit -> $key  (meant $intended)")
                            }
                            if (hit == aim.intended && key != aim.intended) {
                                stats.stolen++
                                stats.example("stolen", "$typedSoFar + $hit -> $key  (meant $intended)")
                            }
                        }
                    }
                    if (key == null) continue
                    if (key == ' ') {
                        finishWord()
                    } else {
                        val ch = if (aim.upper) key.uppercaseChar() else key
                        current.add(Tap(aim.x, aim.y, ch))
                        typedSoFar.append(ch)
                    }
                }
                finishWord()
                val typed = typedParts.joinToString(" ")
                val committed = committedParts.joinToString(" ")
                val typedRight = typed.equals(intended, ignoreCase = true)
                val committedRight = committed.equals(intended, ignoreCase = true)
                if (count) {
                    stats.words += aimed.intended.size
                    stats.literalErrors += wrongWords(typedParts, aimed.intended)
                    stats.finalErrors += wrongWords(committedParts.flatMap { it.split(' ') }, aimed.intended)
                    if (!committedRight) stats.example("wrong", "$typed -> $committed  (meant $intended)")
                }
                if (learn) {
                    if (typedRight && !committedRight) {
                        engine.revertLast()
                    } else if (!committedRight && behaviour.nextFloat() < 0.75f) {
                        if (committedParts.lastOrNull() != typedParts.lastOrNull()) engine.revertLast()
                        engine.discardPending()
                    }
                }
                before.append(intended)
                cursor = (if (aimed.intended.size == 2) next!!.range.last else match.range.last) + 1
                m += aimed.intended.size
            }
            engine.flush()
        }
        return stats
    }

    /**
     * How many of the [intended] words did not come out right. With the right number of words they are compared
     * one by one; with a word run together or broken in two, all of them count as wrong.
     */
    private fun wrongWords(got: List<String>, intended: List<String>): Int {
        if (got.size != intended.size) return intended.size
        return intended.indices.count { !got[it].equals(intended[it], ignoreCase = true) }
    }

    private fun withApostrophe(word: String): String {
        val key = foldWord(word)
        if (key.contains('\'') || lm.idsForKey(key).isNotEmpty()) return word
        for (i in key.length - 1 downTo 1) {
            val ids = lm.idsForKey(key.substring(0, i) + "'" + key.substring(i))
            if (ids.isNotEmpty()) return word.substring(0, i) + "'" + word.substring(i)
        }
        return word
    }

    /**
     * Unknown but legitimate words, typed without slips of any kind other than aim: how many come out as typed
     * wrong, and how many are changed by autocorrect. This is where favouring likely letters could do harm.
     */
    fun unknownWords(engine: SpatialEngine, profile: TypistProfile, words: List<String>, lines: List<String>, resolve: Boolean): String {
        val oov = words.filter { it.isNotBlank() && lm.idsForKey(foldWord(it)).isEmpty() }
        val rng = Random(5)
        engine.config.learning = false
        engine.resolverConfig.enabled = resolve
        val typist = Typist(layout, TypistProfile(profile.name, sdX = profile.sdX, sdY = profile.sdY, omitRate = 0f,
            insertRate = 0f, transposeRate = 0f, missedSpaceRate = 0f, strayRate = 0f), 3)
        var total = 0
        var literalWrong = 0
        var finalWrong = 0
        var taps = 0
        var tapErrors = 0
        var stolen = 0
        for (round in 0 until 12) {
            for (word in oov) {
                val line = lines[rng.nextInt(lines.size)]
                val ms = wordRegex.findAll(line).toList()
                if (ms.size < 3) continue
                val before = line.substring(0, ms[rng.nextInt(ms.size)].range.first)
                val aimed = typist.aim(word)
                val current = ArrayList<Tap>()
                val typedSoFar = StringBuilder()
                var broken = false
                for (aim in aimed.aims) {
                    val hit = typist.keyAt(aim.x, aim.y)
                    val key = if (resolve) engine.resolveKey(layout, aim.x, aim.y, hit, typedSoFar, before) else hit
                    taps++
                    if (key != aim.intended) tapErrors++
                    if (hit == aim.intended && key != aim.intended) stolen++
                    if (key == null || key == ' ') {
                        broken = true
                        continue
                    }
                    val ch = if (aim.upper) key.uppercaseChar() else key
                    current.add(Tap(aim.x, aim.y, ch))
                    typedSoFar.append(ch)
                }
                total++
                val typedRight = !broken && typedSoFar.toString() == word
                if (!typedRight) literalWrong++
                val result = engine.suggest(current, layout, before, maxAlternatives = 0)
                val committed = result.autoCorrection?.text ?: result.typed
                if (broken || committed != word) finalWrong++
            }
        }
        return String.format(
            "unknown words, %-8s resolver %-3s: keys wrong %5.2f%% (stolen %d of %d) | words wrong as typed %5.2f%% -> after autocorrect %5.2f%%",
            profile.name, if (resolve) "on" else "off", 100.0 * tapErrors / taps, stolen, taps,
            100.0 * literalWrong / total, 100.0 * finalWrong / total,
        )
    }
}
