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

import org.florisboard.lib.spatial.EngineConfig
import org.florisboard.lib.spatial.Hypothesis
import org.florisboard.lib.spatial.KeyLayout
import org.florisboard.lib.spatial.LanguageModel
import org.florisboard.lib.spatial.SpatialEngine
import org.florisboard.lib.spatial.foldWord
import java.io.File
import java.util.Random

/** Tallies for one evaluation run. */
class EvalStats {
    var words = 0
    var rawErrors = 0
    var finalErrors = 0
    var cleanWords = 0
    var falseCorrections = 0
    var fixed = 0
    var miscorrected = 0
    var unfixed = 0
    var oovWords = 0
    var oovFalseCorrections = 0
    var decodes = 0
    var decodeNanos = 0L
    val examples = HashMap<String, ArrayList<String>>()
    val breakdown = java.util.TreeMap<String, Int>()

    fun tally(key: String) {
        breakdown[key] = (breakdown[key] ?: 0) + 1
    }

    fun example(kind: String, text: String) {
        val list = examples.getOrPut(kind) { ArrayList() }
        if (list.size < 40) list.add(text)
    }

    fun line(label: String): String {
        val raw = 100.0 * rawErrors / words
        val fin = 100.0 * finalErrors / words
        val fc = 100.0 * falseCorrections / cleanWords.coerceAtLeast(1)
        val oovFc = 100.0 * oovFalseCorrections / oovWords.coerceAtLeast(1)
        val err = (rawErrors).coerceAtLeast(1)
        return String.format(
            "%-34s words %6d | word errors %5.2f%% -> %5.2f%% | of typos: fixed %4.1f%% wrong-fix %4.1f%% left %4.1f%% | " +
                "broke %.3f%% of clean words (%.2f%% of unknown ones) | %.0f us/key",
            label, words, raw, fin, 100.0 * fixed / err, 100.0 * miscorrected / err, 100.0 * unfixed / err,
            fc, oovFc, decodeNanos / 1000.0 / decodes.coerceAtLeast(1),
        )
    }
}

class Evaluator(
    private val lm: LanguageModel,
    private val layout: KeyLayout,
) {
    private val wordRegex = Regex("[A-Za-z]+(?:'[A-Za-z]+)*")
    private val behaviour = Random(99)

    /**
     * Types every line of [lines] with [typist] through [engine] and scores what comes out.
     *
     * @param learn Whether the engine may learn as it goes. A wrongly corrected clean word is then undone, as a
     *  person would, which teaches the engine to leave that word alone.
     * @param perKeystroke Also decode after every tap (as the suggestion strip does) so timing covers real use.
     */
    fun run(
        engine: SpatialEngine,
        typist: Typist,
        lines: List<String>,
        learn: Boolean,
        perKeystroke: Boolean = false,
        lowercase: Boolean = false,
        skipWords: Int = 0,
    ): EvalStats {
        val stats = EvalStats()
        engine.config.learning = learn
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
                // The next word can only be run into this one if a single space separates them.
                val next = matches.getOrNull(m + 1)?.takeIf { it.range.first == match.range.last + 2 &&
                    line[match.range.last + 1] == ' ' }
                val typedWord = typist.type(word, next?.value?.let { withApostrophe(it) })
                val joined = typedWord.intended.size == 2
                val intended = typedWord.intended.joinToString(" ")
                val taps = typedWord.taps
                if (taps.isEmpty()) {
                    cursor = match.range.last + 1
                    m++
                    continue
                }
                if (perKeystroke) {
                    for (k in 1 until taps.size) engine.suggest(taps.subList(0, k), layout, before)
                }
                val t0 = System.nanoTime()
                val result = engine.suggest(taps, layout, before)
                stats.decodeNanos += System.nanoTime() - t0
                stats.decodes++
                val typed = result.typed
                var committed = result.autoCorrection?.text ?: typed
                val count = seenWords >= skipWords
                seenWords += typedWord.intended.size

                val typedRight = same(typed, intended)
                val committedRight = same(committed, intended)
                val known = typedWord.intended.all { lm.idsForKey(foldWord(it)).isNotEmpty() }
                if (count) {
                    stats.words += typedWord.intended.size
                    if (!typedRight) stats.rawErrors += typedWord.intended.size
                    if (!committedRight) stats.finalErrors += typedWord.intended.size
                    if (typedRight) {
                        stats.cleanWords++
                        if (!known) stats.oovWords++
                        if (!committedRight) {
                            stats.falseCorrections++
                            if (!known) stats.oovFalseCorrections++
                            stats.example(if (known) "broke-known" else "broke-unknown", "$typed -> $committed  [${before.takeLast(24)}]")
                        }
                    } else if (committedRight) {
                        stats.fixed += typedWord.intended.size
                        if (joined) stats.example("fixed-split", "$typed -> $committed")
                    } else if (committed != typed) {
                        stats.miscorrected += typedWord.intended.size
                        stats.example("wrong-fix", "$typed -> $committed  (meant $intended)  [${before.takeLast(24)}]")
                    } else {
                        stats.unfixed += typedWord.intended.size
                        val rank = result.alternatives.indexOfFirst { same(it.text, intended) }
                        val where = when {
                            rank == 0 -> "intended was top alternative"
                            rank in 1..2 -> "intended was 2nd/3rd alternative"
                            rank > 2 -> "intended further down"
                            else -> "intended not offered"
                        }
                        val what = when {
                            taps.size == 1 -> "one-letter"
                            intended.contains('\'') && foldWord(intended).replace("'", "") == foldWord(typed) -> "apostrophe-only"
                            result.typedIsKnown -> "typed a real word"
                            else -> "typed a non-word"
                        }
                        stats.tally("left: $what, $where")
                        val alt = result.alternatives.take(3).joinToString(",") { it.text }
                        stats.example("left: $what, $where", "$typed  (meant $intended; offered $alt)  [${before.takeLast(24)}]")
                    }
                }
                if (learn) {
                    engine.commit(taps, layout, before, typed, committed)
                    if (typedRight && !committedRight) {
                        // The person notices their word was changed, undoes it and types on.
                        engine.revertLast()
                        committed = typed
                    } else if (!committedRight && behaviour.nextFloat() < 0.75f) {
                        // The person notices the mistake and repairs it by hand, undoing a wrong correction first.
                        if (committed != typed) engine.revertLast()
                        engine.discardPending()
                    }
                }
                // What ends up in the editor is the context for the next word. A person fixes what the keyboard
                // did not, so the context is the intended text.
                before.append(intended)
                cursor = (if (joined) next!!.range.last else match.range.last) + 1
                m += typedWord.intended.size
            }
            engine.flush()
        }
        return stats
    }

    private fun same(a: String, b: String) = a.equals(b, ignoreCase = true)

    /**
     * The source text is written by many people, some of whom leave apostrophes out ("dont"). One simulated typist
     * should be consistent about what they mean, so such words are read as the contraction they stand for.
     */
    private fun withApostrophe(word: String): String {
        val key = foldWord(word)
        if (key.contains('\'') || lm.idsForKey(key).isNotEmpty()) return word
        for (i in key.length - 1 downTo 1) {
            val ids = lm.idsForKey(key.substring(0, i) + "'" + key.substring(i))
            if (ids.isNotEmpty()) return word.substring(0, i) + "'" + word.substring(i)
        }
        return word
    }
}

fun loadLines(path: String, limit: Int, seed: Long): List<String> {
    val all = File(path).readLines().filter { line ->
        line.length in 20..300 && !line.contains("http") && line.count { it.isLetter() } > line.length * 0.7
    }
    return all.shuffled(Random(seed)).take(limit)
}

val PROFILES = listOf(
    TypistProfile("careful"         , sdX = 0.16f, sdY = 0.16f, omitRate = 0.003f, insertRate = 0.002f, transposeRate = 0.002f, missedSpaceRate = 0.004f),
    TypistProfile("average"         , sdX = 0.20f, sdY = 0.20f),
    TypistProfile("sloppy"          , sdX = 0.26f, sdY = 0.25f, omitRate = 0.010f, insertRate = 0.008f, transposeRate = 0.007f, missedSpaceRate = 0.02f),
    TypistProfile("low-right"       , sdX = 0.20f, sdY = 0.20f, offsetX = 0.14f, offsetY = 0.16f),
    TypistProfile("two-thumbs"      , sdX = 0.20f, sdY = 0.20f, thumbPull = 0.12f, offsetY = 0.10f, perKeySd = 0.09f),
)

fun applyOverride(e: SpatialEngine, k: String, v: String) {
    when (k) {
        "thresholdKnown" -> e.config.thresholdKnown = v.toFloat()
        "thresholdUnknown" -> e.config.thresholdUnknown = v.toFloat()
        "thresholdSplitExtra" -> e.config.thresholdSplitExtra = v.toFloat()
        "thresholdShortExtra" -> e.config.thresholdShortExtra = v.toFloat()
        "learnTouch" -> e.config.learnTouch = v.toBoolean()
        "learnWords" -> e.config.learnWords = v.toBoolean()
        "allowOffensive" -> e.allowOffensive = v.toBoolean()
        "lmWeight" -> e.decoderConfig.lmWeight = v.toFloat()
        "omitCost" -> e.decoderConfig.omitCost = v.toFloat()
        "omitDoubleCost" -> e.decoderConfig.omitDoubleCost = v.toFloat()
        "omitApostropheCost" -> e.decoderConfig.omitApostropheCost = v.toFloat()
        "insertCost" -> e.decoderConfig.insertCost = v.toFloat()
        "insertRepeatCost" -> e.decoderConfig.insertRepeatCost = v.toFloat()
        "transposeCost" -> e.decoderConfig.transposeCost = v.toFloat()
        "missedSpaceCost" -> e.decoderConfig.missedSpaceCost = v.toFloat()
        "oovBaseCost" -> e.decoderConfig.oovBaseCost = v.toFloat()
        "oovPerCharCost" -> e.decoderConfig.oovPerCharCost = v.toFloat()
        "oovLengthCap" -> e.decoderConfig.oovLengthCap = v.toInt()
        "beamSize" -> e.decoderConfig.beamSize = v.toInt()
        "beamDelta" -> e.decoderConfig.beamDelta = v.toFloat()
        "wildMatchCost" -> e.decoderConfig.wildMatchCost = v.toFloat()
        "followRecent" -> e.config.followRecent = v.toBoolean()
        "useTouch" -> e.resolverConfig.useTouch = v.toBoolean()
        "useLanguage" -> e.resolverConfig.useLanguage = v.toBoolean()
        "languageWeight" -> e.resolverConfig.languageWeight = v.toFloat()
        "pairWeight" -> e.resolverConfig.pairWeight = v.toFloat()
        "floor" -> e.resolverConfig.floor = v.toFloat()
        "anchor" -> { e.resolverConfig.anchorX = v.toFloat(); e.resolverConfig.anchorY = v.toFloat() }
        "reach" -> { e.resolverConfig.reachX = v.toFloat(); e.resolverConfig.reachY = v.toFloat() }
        // The strip along each edge of a key that is open to question; the rest of the key is the anchor.
        "zone" -> {
            val z = v.toFloat()
            e.resolverConfig.reachX = z; e.resolverConfig.reachY = z
            e.resolverConfig.anchorX = 0.5f - z; e.resolverConfig.anchorY = 0.5f - z
        }
        "margin" -> e.resolverConfig.margin = v.toFloat()
        "rescueFromSpace" -> e.resolverConfig.rescueFromSpace = v.toBoolean()
        "spaceReach" -> e.resolverConfig.spaceReach = v.toFloat()
        "spaceMargin" -> e.resolverConfig.spaceMargin = v.toFloat()
        "topWords" -> e.resolverConfig.topWords = v.toInt()
        else -> error("unknown override $k")
    }
}

fun main(args: Array<String>) {
    val modelPath = args[0]
    val textPaths = args[1].split(",")
    val lineCount = args.getOrNull(2)?.toInt() ?: 3000
    val mode = args.getOrNull(3) ?: "all"
    val lm = LanguageModel.load(File(modelPath).readBytes())
    val layout = KeyLayout.qwerty()
    val lines = textPaths.flatMap { loadLines(it, lineCount / textPaths.size, 7) }
    println("model: ${lm.size} words, ${lm.bigramCount} bigrams; ${lines.size} lines")
    val evaluator = Evaluator(lm, layout)

    // EVAL_OPTS="thresholdKnown=4,learnTouch=false,omitCost=5" overrides settings for experiments.
    val overrides = (System.getenv("EVAL_OPTS") ?: "").split(',').filter { it.contains('=') }
        .associate { it.substringBefore('=') to it.substringAfter('=') }
    if (overrides.isNotEmpty()) println("overrides: $overrides")

    fun engine(configure: (SpatialEngine) -> Unit = {}): SpatialEngine {
        val e = SpatialEngine(lm, EngineConfig())
        for ((k, v) in overrides) applyOverride(e, k, v)
        return e.also(configure)
    }

    if (mode == "all" || mode == "profiles") {
        for (profile in PROFILES) {
            val fixedStats = evaluator.run(engine(), Typist(layout, profile, 11), lines, learn = false)
            println(fixedStats.line("${profile.name} / no learning"))
            val learning = evaluator.run(engine(), Typist(layout, profile, 11), lines, learn = true, skipWords = 4000)
            val baseline = evaluator.run(engine(), Typist(layout, profile, 11), lines, learn = false, skipWords = 4000)
            println(baseline.line("${profile.name} / no learning, late"))
            println(learning.line("${profile.name} / learning, late"))
        }
    }
    if (mode == "learn") {
        for (profile in listOf(PROFILES[1], PROFILES[3])) {
            for ((label, touch, words) in listOf(Triple("none", false, false), Triple("touch", true, false),
                Triple("words", false, true), Triple("both", true, true))) {
                val e = engine { it.config.learnTouch = touch; it.config.learnWords = words }
                val st = evaluator.run(e, Typist(layout, profile, 11), lines, learn = label != "none", skipWords = 4000)
                println(st.line("${profile.name} / learn $label"))
            }
        }
    }
    if (mode == "all" || mode == "lower") {
        val s = evaluator.run(engine(), Typist(layout, PROFILES[1], 11), lines, learn = false, lowercase = true)
        println(s.line("average / lowercase text"))
    }
    if (mode == "examples" || mode == "all") {
        val s = evaluator.run(engine(), Typist(layout, PROFILES[1], 11), lines, learn = false)
        val leftTotal = s.breakdown.values.sum().coerceAtLeast(1)
        for ((k, v) in s.breakdown) println(String.format("%5.1f%%  %s", 100.0 * v / leftTotal, k))
        for ((kind, list) in s.examples.toSortedMap()) {
            println("--- $kind")
            list.take(25).forEach { println("   $it") }
        }
    }
    fun oovAltered(profile: TypistProfile, make: () -> SpatialEngine, show: Boolean): Double {
        // Unknown but legitimate words dropped into real sentences: how often is a correctly typed one altered?
        val oov = File(args[4]).readLines().filter { !it.startsWith("#") }.flatMap { it.split(' ') }
            .filter { it.isNotBlank() && lm.idsForKey(foldWord(it)).isEmpty() }
        val rng = Random(5)
        val wordRegex = Regex("[A-Za-z]+(?:'[A-Za-z]+)*")
        val e = make()
        e.config.learning = false
        val typist = Typist(layout, TypistProfile(profile.name, sdX = profile.sdX, sdY = profile.sdY, omitRate = 0f,
            insertRate = 0f, transposeRate = 0f, missedSpaceRate = 0f, strayRate = 0f), 3)
        var clean = 0
        var altered = 0
        val shown = ArrayList<String>()
        for (round in 0 until 12) {
            for (word in oov) {
                val line = lines[rng.nextInt(lines.size)]
                val ms = wordRegex.findAll(line).toList()
                if (ms.size < 3) continue
                val at = ms[rng.nextInt(ms.size)]
                val before = line.substring(0, at.range.first)
                val typed = typist.type(word)
                if (typed.typed != word) continue
                clean++
                val r = e.suggest(typed.taps, layout, before)
                if (r.autoCorrection != null) {
                    altered++
                    if (shown.size < 14) shown.add("$word->${r.autoCorrection!!.text}")
                }
            }
        }
        if (show) {
            println(String.format("unknown words, %-8s: %d of %d correctly typed ones altered (%.2f%%)  %s",
                profile.name, altered, clean, 100.0 * altered / clean, shown.joinToString(" ")))
        }
        return 100.0 * altered / clean
    }
    if (mode == "all" || mode == "oov") {
        for (profile in listOf(PROFILES[0], PROFILES[1], PROFILES[2])) oovAltered(profile, { engine() }, true)
    }
    if (mode == "sweep") {
        // One line per setting: errors left, clean words broken, unknown words altered.
        val spec = System.getenv("SWEEP") ?: "thresholdKnown=3:4:5;thresholdUnknown=0:1:2:3"
        val dims = spec.split(';').map { d -> d.substringBefore('=') to d.substringAfter('=').split(':') }
        fun rec(i: Int, chosen: List<Pair<String, String>>) {
            if (i == dims.size) {
                val make = { engine { e -> for ((k, v) in chosen) applyOverride(e, k, v) } }
                val st = evaluator.run(make(), Typist(layout, PROFILES[1], 11), lines, learn = false)
                val oovRate = oovAltered(PROFILES[1], make, false)
                println(String.format("%-52s errors %5.2f%% -> %5.2f%%  fixed %4.1f%% wrong-fix %4.1f%%  broke %.3f%%  unknown altered %.2f%%",
                    chosen.joinToString(" ") { "${it.first}=${it.second}" }, 100.0 * st.rawErrors / st.words,
                    100.0 * st.finalErrors / st.words, 100.0 * st.fixed / st.rawErrors,
                    100.0 * st.miscorrected / st.rawErrors, 100.0 * st.falseCorrections / st.cleanWords, oovRate))
                return
            }
            for (v in dims[i].second) rec(i + 1, chosen + (dims[i].first to v))
        }
        rec(0, emptyList())
    }
    val gripProfile = TypistProfile("grip-changes", sdX = 0.20f, sdY = 0.20f, offsetX = -0.10f, offsetY = 0.02f,
        gripWords = 150, altOffsetX = 0.14f, altOffsetY = 0.18f)
    if (mode == "keys" || mode == "keysweep" || mode == "keyex" || mode == "grip" || mode == "keysoov") {
        val keys = KeyEvaluator(lm, layout)
        val skip = 4000
        fun go(profile: TypistProfile, label: String, resolve: Boolean, learn: Boolean, cfg: (SpatialEngine) -> Unit = {}): KeyStats {
            val st = keys.run(engine(cfg), Typist(layout, profile, 11), lines, resolve, learn, skipWords = skip)
            println(st.line("${profile.name} / $label"))
            return st
        }
        if (mode == "keys") {
            for (profile in PROFILES + gripProfile) {
                go(profile, "plain keys", false, false)
                go(profile, "likely letters", true, false) { it.resolverConfig.useTouch = false }
                go(profile, "plain keys, learning", false, true)
                go(profile, "thumb positions, learning", true, true) { it.resolverConfig.useLanguage = false }
                go(profile, "both, learning", true, true)
            }
        }
        if (mode == "grip") {
            for (profile in listOf(gripProfile, PROFILES[1], PROFILES[3])) {
                go(profile, "plain keys, learning", false, true)
                go(profile, "plain keys, slow learning only", false, true) { it.config.followRecent = false }
                go(profile, "both, learning", true, true)
                go(profile, "both, slow learning only", true, true) { it.config.followRecent = false }
            }
        }
        if (mode == "keyex") {
            val st = go(PROFILES[1], "both, learning", true, true)
            for ((kind, list) in st.examples.toSortedMap()) {
                println("--- $kind")
                list.forEach { println("   $it") }
            }
        }
        if (mode == "keysoov" || mode == "keys") {
            val oov = File(args[4]).readLines().filter { !it.startsWith("#") }.flatMap { it.split(' ') }
            for (profile in listOf(PROFILES[0], PROFILES[1], PROFILES[2])) {
                println(keys.unknownWords(engine(), profile, oov, lines, resolve = false))
                println(keys.unknownWords(engine { it.resolverConfig.useTouch = false }, profile, oov, lines, resolve = true))
            }
        }
        if (mode == "keysweep") {
            val spec = System.getenv("SWEEP") ?: "anchor=0.2:0.25:0.3;margin=0:0.5:1"
            val dims = spec.split(';').map { d -> d.substringBefore('=') to d.substringAfter('=').split(':') }
            val oov = File(args[4]).readLines().filter { !it.startsWith("#") }.flatMap { it.split(' ') }
            val profile = PROFILES.firstOrNull { it.name == System.getenv("PROFILE") } ?: PROFILES[1]
            fun rec(i: Int, chosen: List<Pair<String, String>>) {
                if (i == dims.size) {
                    val cfg = { e: SpatialEngine -> for ((k, v) in chosen) applyOverride(e, k, v) }
                    go(profile, chosen.joinToString(" ") { "${it.first}=${it.second}" }, true, true, cfg)
                    println("      " + keys.unknownWords(engine(cfg), profile, oov, lines, resolve = true))
                    return
                }
                for (v in dims[i].second) rec(i + 1, chosen + (dims[i].first to v))
            }
            rec(0, emptyList())
        }
    }
    if (mode == "timing") {
        // Warm up, then time decoding after every keystroke.
        repeat(2) { evaluator.run(engine(), Typist(layout, PROFILES[1], 11), lines, learn = false, perKeystroke = true) }
        val e = engine()
        val t0 = System.nanoTime()
        val s = evaluator.run(e, Typist(layout, PROFILES[1], 11), lines, learn = false, perKeystroke = true)
        val keys = lines.sumOf { l -> l.count { it.isLetter() } }
        println(String.format("%d keystrokes in %.1f ms: %.1f us per keystroke", keys, (System.nanoTime() - t0) / 1e6,
            (System.nanoTime() - t0) / 1e3 / keys))
        println(s.line("timing run"))
    }
    if (mode == "demo") {
        val e = engine()
        val typist = Typist(layout, TypistProfile("exact", sdX = 0.001f, sdY = 0.001f, perKeySd = 0f, omitRate = 0f,
            insertRate = 0f, transposeRate = 0f, missedSpaceRate = 0f, strayRate = 0f, skipApostropheRate = 1f), 1)
        val cases = args.drop(5).ifEmpty { listOf("we need|tk", "we need to|dk", "this and|seehkw", "i|dont", "|teh",
            "that is|wierd", "can|u", "i|im", "its a|alot", "i think|idk", "see you|tmrw", "what the|fuvk") }
        for (case in cases) {
            val (before, word) = case.split("|")
            val taps = typist.type(word).taps
            val r = e.suggest(taps, layout, if (before.isEmpty()) "" else "$before ")
            println(String.format("%-14s %-10s -> %-12s alternatives: %s", before, word,
                r.autoCorrection?.text ?: "(kept)",
                r.alternatives.take(5).joinToString(", ") { "${it.text}${if (it.kind == Hypothesis.Kind.COMPLETION) "+" else ""}" }))
        }
    }
}
