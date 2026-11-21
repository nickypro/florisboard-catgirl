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

import org.florisboard.lib.spatial.sim.Evaluator
import org.florisboard.lib.spatial.sim.Typist
import org.florisboard.lib.spatial.sim.TypistProfile
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Decodes against the language model that ships with the app. Skipped when that file is absent.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SpatialEngineTest {
    private lateinit var lm: LanguageModel
    private val layout = KeyLayout.qwerty()

    @BeforeAll
    fun loadModel() {
        val path = System.getProperty("spatial.model") ?: ""
        val file = File(path)
        assumeTrue(file.isFile, "language model not found at '$path'")
        lm = LanguageModel.load(file.readBytes())
    }

    private fun engine() = SpatialEngine(lm)

    private fun key(char: Char) = layout.keys[layout.indexOf(char.lowercaseChar())]

    /** A tap in the middle of [char]'s key, shifted by a fraction of a key. */
    private fun tap(char: Char, dx: Float = 0f, dy: Float = 0f, typed: Char = char): Tap {
        val k = key(char)
        return Tap(k.centerX + dx * layout.unitW, k.centerY + dy * layout.unitH, typed)
    }

    private fun centred(word: String) = word.map { if (layout.indexOf(it.lowercaseChar()) >= 0) tap(it) else Tap.literal(it) }

    private fun SpatialEngine.correction(word: String, before: String = "") =
        suggest(centred(word), layout, before).autoCorrection?.text

    @Test
    fun `correctly typed words are left alone`() {
        val e = engine()
        for ((before, word) in listOf(
            "" to "Hello", "I think " to "the", "we went " to "because", "can " to "u", "i think " to "idk",
            "that was so funny " to "lol", "see you " to "tomorrow", "it is " to "its", "they " to "were",
        )) {
            assertNull(e.correction(word, before), "'$word' after '$before' should stand as typed")
        }
    }

    @Test
    fun `a tap that lands just below a key still counts toward it`() {
        val e = engine()
        // The finger aimed at "o" and came down in the top of the "k" key below it, so "k" was typed.
        val low = tap('o', dx = 0.05f, dy = 0.62f, typed = 'k')
        assertEquals("to", e.suggest(listOf(tap('t'), low), layout, "we need ").autoCorrection?.text)
        assertEquals("do", e.suggest(listOf(tap('d'), low), layout, "we need to ").autoCorrection?.text)
        // The same letters from taps in the middle of the keys are not second-guessed as readily.
        val centredK = e.suggest(centred("dk"), layout, "we need to ")
        assertTrue(centredK.autoCorrection == null || centredK.autoCorrection!!.confidence < 0.99f)
    }

    @Test
    fun `a missed space is put back`() {
        val e = engine()
        assertEquals("see how", e.correction("seehow", "into this and "))
        assertEquals("of the", e.correction("ofthe", "at the end "))
        val low = tap('o', dx = 0.05f, dy = 0.62f, typed = 'k')
        val taps = centred("see") + tap('h') + low + tap('w')
        assertEquals("see how", e.suggest(taps, layout, "into this and ").autoCorrection?.text)
        // Real compound words are not pulled apart.
        assertNull(e.correction("together", "we went "))
        assertNull(e.correction("something", "there is "))
    }

    @Test
    fun `swapped, missing and doubled letters are repaired`() {
        val e = engine()
        assertEquals("the", e.correction("teh", "this is "))
        assertEquals("because", e.correction("becuase", "i left "))
        assertEquals("tomorrow", e.correction("tomorow", "see you "))
        assertEquals("really", e.correction("reallly", "that was "))
        assertEquals("problem", e.correction("roblem", "it is not a big "))
    }

    @Test
    fun `apostrophes are added and typed letter case is respected`() {
        val e = engine()
        assertEquals("don't", e.correction("dont", "i "))
        assertEquals("Don't", e.correction("Dont", ""))
        assertEquals("i'm", e.correction("im", "i think "))
        assertEquals("THE", e.correction("TEH", "THIS IS "))
        // Lowercase "i" is left as it is unless the user asks for capitals.
        assertNull(e.correction("i", "then "))
        val fixing = engine().also { it.config.preserveLowercase = false }
        assertEquals("I", fixing.correction("i", "then "))
        assertEquals("I'm", fixing.correction("im", "i think "))
    }

    @Test
    fun `unknown words are not forced into known ones`() {
        val e = engine()
        for (word in listOf("florisboard", "kubectl", "tailscale", "nginx", "pytorch", "Siobhan")) {
            assertNull(e.correction(word, "i was using "), "'$word' should stand as typed")
        }
    }

    @Test
    fun `possibly offensive words are neither offered nor altered`() {
        val e = engine()
        // Aimed at "c", landed just over the edge on "v".
        val taps = listOf(tap('f'), tap('u'), tap('c', dx = 0.56f, typed = 'v'), tap('k'))
        val typo = e.suggest(taps, layout, "what the ")
        assertNull(typo.autoCorrection, "a typo of a hidden word must not become some other word")
        assertTrue(typo.alternatives.none { it.text == "fuck" })
        assertNull(e.correction("fuck", "what the "))
        e.allowOffensive = true
        assertEquals("fuck", e.suggest(taps, layout, "what the ").autoCorrection?.text)
    }

    @Test
    fun `undoing a correction and typing on teaches the engine to leave the word alone`() {
        val e = engine()
        val before = "we met at "
        val taps = centred("teh")
        assertEquals("the", e.suggest(taps, layout, before).autoCorrection?.text)
        e.commit(taps, layout, before, "teh", "the")
        e.revertLast()
        // The user types the next word: the restored word was meant.
        e.commit(centred("bar"), layout, "$before teh ", "bar", "bar")
        assertNull(e.correction("teh", before))
        assertNull(e.correction("teh", "see you at "))
        assertTrue(e.suggest(centred("teh"), layout, before).typedIsKnown)
    }

    @Test
    fun `one undo followed by an edit is forgiven, a second one stops the correction`() {
        val e = engine()
        val before = "we met at "
        val taps = centred("teh")
        // Undo, then go back into the word: a slip, or a typo of some other word. The correction stays.
        e.commit(taps, layout, before, "teh", "the")
        e.revertLast()
        e.discardPending()
        assertEquals("the", e.correction("teh", before))
        assertFalse(e.suggest(centred("teh"), layout, before).typedIsKnown)
        // The same thing again: now the keyboard stops making this correction.
        e.commit(taps, layout, before, "teh", "the")
        e.revertLast()
        e.discardPending()
        assertFalse(e.correction("teh", before) == "the")
        assertFalse(e.suggest(centred("teh"), layout, before).typedIsKnown)
    }

    @Test
    fun `learned data survives saving and loading`() {
        val e = engine()
        e.keepWord("blorptastic")
        val taps = centred("the")
        repeat(20) { e.commit(taps, layout, "at ", "the", "the") }
        e.flush()
        val bytes = ByteArrayOutputStream().also { e.save(it) }.toByteArray()
        val restored = engine().also { it.load(ByteArrayInputStream(bytes)) }
        assertEquals(e.stats().learnedWords, restored.stats().learnedWords)
        assertTrue(restored.stats().tapsLearned >= 50f)
        assertTrue(restored.suggest(centred("blorptastic"), layout, "that was ").typedIsKnown)
    }

    @Test
    fun `the touch model adapts to a typist who taps low and to the right`() {
        val lines = sampleLines()
        val profile = TypistProfile("low-right", sdX = 0.20f, sdY = 0.20f, offsetX = 0.16f, offsetY = 0.18f)
        val evaluator = Evaluator(lm, layout)
        val text = List(12) { lines }.flatten()
        val fixed = evaluator.run(engine(), Typist(layout, profile, 5), text, learn = false, skipWords = 1500)
        val adaptive = evaluator.run(engine(), Typist(layout, profile, 5), text, learn = true, skipWords = 1500)
        println(fixed.line("low-right, fixed touch model"))
        println(adaptive.line("low-right, adaptive touch model"))
        assertTrue(adaptive.finalErrors < fixed.finalErrors * 0.9, "adapting should remove at least a tenth of the errors")
    }

    @Test
    fun `simulated typing comes out much cleaner and clean words survive`() {
        val lines = sampleLines()
        val profile = TypistProfile("average", sdX = 0.20f, sdY = 0.20f)
        val text = List(8) { lines }.flatten()
        val stats = Evaluator(lm, layout).run(engine(), Typist(layout, profile, 3), text, learn = false)
        println(stats.line("average typist"))
        assertTrue(stats.rawErrors > stats.words / 20, "the simulated typist should make a realistic number of errors")
        assertTrue(stats.finalErrors < stats.rawErrors * 0.4, "at least 60% of word errors should be gone")
        assertTrue(stats.falseCorrections < stats.cleanWords * 0.005, "under 0.5% of clean words may be changed")
    }

    @Test
    fun `decoding keeps up with typing`() {
        val e = engine()
        val taps = centred("unfortunately")
        // Warm up, then time a decode after each keystroke, as the suggestion strip does.
        repeat(200) { for (k in 1..taps.size) e.suggest(taps.subList(0, k), layout, "but ") }
        val rounds = 300
        val start = System.nanoTime()
        repeat(rounds) { for (k in 1..taps.size) e.suggest(taps.subList(0, k), layout, "but ") }
        val perKey = (System.nanoTime() - start) / 1000.0 / (rounds * taps.size)
        println("%.0f us per keystroke".format(perKey))
        assertTrue(perKey < 5000, "a keystroke should decode in well under 5 ms on a desktop JVM")
    }

    private fun sampleLines(): List<String> {
        return javaClass.getResourceAsStream("/sentences.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }
    }
}
