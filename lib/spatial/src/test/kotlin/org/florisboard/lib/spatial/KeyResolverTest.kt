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

import org.florisboard.lib.spatial.sim.KeyEvaluator
import org.florisboard.lib.spatial.sim.Typist
import org.florisboard.lib.spatial.sim.TypistProfile
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which key a tap is given to as it lands. Uses the language model that ships with the app; skipped when that file
 * is absent.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KeyResolverTest {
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

    private fun key(char: Char) = layout.keys[layout.indexOf(char)]

    /** Resolves a tap that lands on [hit]'s key, [dx] and [dy] key sizes away from its centre. */
    private fun SpatialEngine.tapOn(hit: Char, dx: Float, dy: Float, typed: String, before: String): Char? {
        val k = key(hit)
        return resolveKey(layout, k.centerX + dx * layout.unitW, k.centerY + dy * layout.unitH, hit, typed, before)
    }

    /** Resolves a tap on the space bar, [depth] key heights below its top edge, underneath the key [above]. */
    private fun SpatialEngine.tapOnBar(above: Char, depth: Float, typed: String, before: String): Char? {
        return resolveKey(layout, key(above).centerX, layout.spaceTop + depth * layout.unitH, ' ', typed, before)
    }

    @Test
    fun `the middle of a key always types that key`() {
        val e = engine()
        val rng = Random(1)
        val contexts = listOf("" to "", "we need " to "t", "" to "th", "i " to "", "the " to "q", "what " to "xz")
        for (k in layout.keys) {
            for ((before, typed) in contexts) {
                repeat(20) {
                    val dx = (rng.nextFloat() - 0.5f) * 0.5f
                    val dy = (rng.nextFloat() - 0.5f) * 0.5f
                    assertEquals(k.char, e.tapOn(k.char, dx, dy, typed, before), "'${k.char}' after '$before$typed' at $dx,$dy")
                }
            }
        }
    }

    @Test
    fun `a likely letter gets the tap that lands just over its edge`() {
        val e = engine()
        // The finger aimed at "o" and came down in the top edge of the "k" below it.
        assertEquals('o', e.tapOn('k', dx = 0.5f, dy = -0.42f, typed = "t", before = "we need "))
        // "The" is far likelier than "Thd"; the tap is in the top left of "d", right under the middle of "e".
        assertEquals('e', e.tapOn('d', dx = -0.4f, dy = -0.4f, typed = "Th", before = ""))
        // Where the neighbour is no likelier, the tap stays where it landed.
        assertEquals('k', e.tapOn('k', dx = 0.5f, dy = -0.42f, typed = "boo", before = "read the "))
        // And with the feature off, nothing moves.
        e.resolverConfig.enabled = false
        assertEquals('k', e.tapOn('k', dx = 0.5f, dy = -0.42f, typed = "t", before = "we need "))
    }

    @Test
    fun `no key becomes unreachable however unlikely`() {
        val e = engine()
        // Nothing starts with "thq" or "wex", but a tap on the key is a tap on the key.
        assertEquals('q', e.tapOn('q', dx = 0.2f, dy = 0.2f, typed = "th", before = ""))
        assertEquals('x', e.tapOn('x', dx = -0.2f, dy = -0.2f, typed = "we", before = "and "))
        // Even at the very edge, a key keeps the tap when the neighbours are no better.
        assertEquals('z', e.tapOn('z', dx = 0.45f, dy = 0f, typed = "piz", before = "a "))
    }

    @Test
    fun `a letter that slips onto the space bar mid-word is still that letter`() {
        val e = engine()
        // "goi" is no word and "going" is; the finger went for "n" and caught the top of the bar.
        assertEquals('n', e.tapOnBar('n', depth = 0.12f, typed = "goi", before = "we are "))
        // After a finished word the bar is the bar.
        assertEquals(' ', e.tapOnBar('n', depth = 0.12f, typed = "the", before = "at "))
        assertEquals(' ', e.tapOnBar('n', depth = 0.12f, typed = "", before = "at the "))
        // Lower down it is a space whatever the word looks like.
        assertEquals(' ', e.tapOnBar('n', depth = 0.5f, typed = "goi", before = "we are "))
        // An unknown word gives no reason to doubt a space.
        assertEquals(' ', e.tapOnBar('n', depth = 0.12f, typed = "zxqv", before = "we are "))
    }

    @Test
    fun `keys other than letters and the space bar are never touched`() {
        val e = engine()
        assertNull(e.resolveKey(layout, 10f, 10f, null, "th", ""))
    }

    @Test
    fun `targets follow a thumb that lands low and to the right`() {
        val e = engine()
        e.resolverConfig.useLanguage = false
        // A tap a little way into "j" from the left: plainly "j" to begin with.
        assertEquals('j', e.tapOn('j', dx = -0.36f, dy = 0f, typed = "", before = ""))
        // Teach the engine a typist whose every tap lands low and to the right of its key.
        val words = listOf("the", "quick", "brown", "fox", "jumps", "over", "lazy", "dog", "while", "having", "much", "fun")
        repeat(12) {
            for (word in words) {
                val taps = word.map { c ->
                    val k = key(c)
                    Tap(k.centerX + 0.3f * layout.unitW, k.centerY + 0.2f * layout.unitH, c)
                }
                e.commit(taps, layout, "and ", word, word)
            }
        }
        e.flush()
        // The same spot is now where this typist's "h" lands.
        assertEquals('h', e.tapOn('j', dx = -0.36f, dy = 0.2f, typed = "", before = ""))
        // The middle of "j" is still "j".
        assertEquals('j', e.tapOn('j', dx = 0f, dy = 0f, typed = "", before = ""))
    }

    @Test
    fun `putting a word back from the strip keeps it for good`() {
        val e = engine()
        val before = "we met at "
        val taps = "teh".map { Tap(key(it).centerX, key(it).centerY, it) }
        assertEquals("the", e.suggest(taps, layout, before).autoCorrection?.text)
        e.commit(taps, layout, before, "teh", "the")
        e.restoreAndKeep("teh")
        assertNull(e.suggest(taps, layout, before).autoCorrection)
        assertTrue(e.suggest(taps, layout, "see you at ").typedIsKnown)
    }

    @Test
    fun `fewer keys come out wrong and unknown words are not hurt`() {
        val lines = javaClass.getResourceAsStream("/sentences.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }
        val text = List(8) { lines }.flatten()
        val profile = TypistProfile("average", sdX = 0.20f, sdY = 0.20f)
        val keys = KeyEvaluator(lm, layout)
        val plain = keys.run(engine(), Typist(layout, profile, 3), text, resolve = false, learn = false)
        val smart = keys.run(engine(), Typist(layout, profile, 3), text, resolve = true, learn = false)
        println(plain.line("average typist, plain keys"))
        println(smart.line("average typist, smart targets"))
        assertTrue(smart.tapErrors < plain.tapErrors * 0.7, "at least 30% of wrong keys should be gone")
        assertTrue(smart.stolen < smart.saved / 5, "few taps may be taken from the right key")
        assertTrue(smart.finalErrors <= plain.finalErrors * 1.02, "the words that come out must not get worse")

        val unknown = javaClass.getResourceAsStream("/oov_words.txt")!!.bufferedReader().readLines()
            .filter { !it.startsWith("#") }.flatMap { it.split(' ') }
        println(keys.unknownWords(engine(), profile, unknown, text, resolve = false))
        println(keys.unknownWords(engine(), profile, unknown, text, resolve = true))
    }
}
