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
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.exp

/** How readily the engine replaces what was typed. */
class EngineConfig {
    /** How much likelier a correction must be (in nats) to replace typed letters that spell a known word. */
    var thresholdKnown = 4.0f

    /** The same, for typed letters that spell nothing known. */
    var thresholdUnknown = 0.25f

    /** Added to the threshold when the correction splits the input into two words. */
    var thresholdSplitExtra = 1.0f

    /** Added to the threshold for inputs of one or two taps, which carry little evidence. */
    var thresholdShortExtra = 1.5f

    /**
     * When true, a word typed in lowercase stays lowercase even if the dictionary capitalises it ("i", "monday").
     * When false such words are capitalised as the dictionary has them.
     */
    var preserveLowercase = true

    /** Master switch for replacing the typed word. Suggestions are produced either way. */
    var autoCorrect = true

    /** Whether anything is learned from what is typed. */
    var learning = true

    /** Whether the per-key touch distributions adapt to the user. Needs [learning]. */
    var learnTouch = true

    /** Whether the user's own words and word pairs are learned. Needs [learning]. */
    var learnWords = true

    /** Whether the touch model also follows short-term shifts in where taps land (a change of grip, say). */
    var followRecent = true
}

/** One entry for the suggestion strip. */
class Suggestion(
    /** Text to commit, already in the right letter case. */
    val text: String,
    val kind: Hypothesis.Kind,
    /** Share of probability among the readings considered, from 0 to 1. */
    val confidence: Float,
)

class SuggestResult(
    /** Exactly what the user typed. */
    val typed: String,
    /** What a word separator should commit instead of [typed], or null to leave it alone. */
    val autoCorrection: Suggestion?,
    /** Alternatives, likeliest first. Contains neither [typed] nor [autoCorrection]. */
    val alternatives: List<Suggestion>,
    /** Whether [typed] spells a word the engine knows. */
    val typedIsKnown: Boolean,
)

/**
 * The public face of spatial autocorrect: turns taps into suggestions, decides when to correct, and learns.
 *
 * All methods are safe to call from any thread.
 */
class SpatialEngine(
    private val lm: LanguageModel,
    val config: EngineConfig = EngineConfig(),
) {
    private val user = UserModel()
    private val touchModels = HashMap<String, TouchModel>()
    private val decoders = HashMap<String, Decoder>()
    val decoderConfig = DecoderConfig()

    /** Chooses the key for each tap as it lands; see [resolveKey]. */
    private val resolver = KeyResolver(lm)
    val resolverConfig: ResolverConfig get() = resolver.config

    /** Copies of the touch models for [resolveKey], which must not wait for a decode. Replaced, never changed. */
    @Volatile
    private var frozenTouch: Map<String, FrozenTouch> = emptyMap()
    private var userOovVersion = -1
    private var publishesSinceWords = 0
    private var userOov: List<Map.Entry<String, UserModel.Entry>> = emptyList()

    private var pending: Commit? = null
    private var revertedWord: String? = null
    private var revertedTo: String? = null
    private var dirty = false

    /** Whether possibly offensive words may be suggested. */
    var allowOffensive = false

    /** True if something was learned since the last [save]. */
    val needsSave: Boolean @Synchronized get() = dirty

    private class Commit(
        val taps: List<Tap>,
        val layout: KeyLayout,
        val typed: String,
        val committed: String,
        val context: DecodeContext,
        val atSentenceStart: Boolean,
        val corrected: Boolean,
        /** The text is an unknown string that sits close to a known word: quite possibly an uncorrected typo. */
        val suspect: Boolean,
    )

    private fun touchModel(layout: KeyLayout): TouchModel {
        return touchModels.getOrPut(layout.profileId) { TouchModel() }.also { configure(it) }
    }

    private fun configure(model: TouchModel) {
        val adapt = config.learning && config.learnTouch
        if (model.adaptationEnabled != adapt) model.adaptationEnabled = adapt
        if (model.followRecent != config.followRecent) model.followRecent = config.followRecent
    }

    /**
     * Makes what the touch models and the user model have learned visible to [resolveKey].
     *
     * The touch models are copied every time, which is cheap. The list of learned words is rebuilt only when
     * [words] asks for it or every so many calls: going through everything the user has ever typed after each
     * word would cost more than a slightly stale list does.
     */
    private fun publish(words: Boolean = true) {
        val touch = HashMap<String, FrozenTouch>()
        for ((id, model) in touchModels) {
            configure(model)
            touch[id] = model.freeze()
        }
        frozenTouch = touch
        if (!words && ++publishesSinceWords < WORDS_PUBLISH_EVERY) return
        publishesSinceWords = 0
        if (userOovVersion != user.wordsVersion) {
            userOov = user.entries().filter { lm.idsForKey(it.key).isEmpty() }
            userOovVersion = user.wordsVersion
        }
        val total = user.totalCount
        resolver.userWeight = if (config.learning && config.learnWords) user.weight() else 0f
        resolver.userWords = if (total <= 0f) emptyList() else userOov.mapNotNull { (key, entry) ->
            if (entry.kept || entry.count >= Decoder.KNOWN_AFTER) KeyResolver.UserWord(key, entry.count / total) else null
        }
    }

    /**
     * Decides which key a tap that has just landed should type, before anything is put in the editor.
     *
     * A tap well inside a key types that key. A tap near an edge goes to whichever nearby key explains it best,
     * given where this user's taps usually land and which letters are likely to come next. See [KeyResolver].
     *
     * Does not wait for other engine calls, so it is safe on the thread that handles touches.
     *
     * @param hit The key under the finger: a lowercase letter, a space for the space bar, null for anything else.
     * @param typedSoFar The letters of the word being typed.
     * @param textBefore Editor text in front of that word.
     * @return The character to type: [hit], or the letter of a neighbouring key.
     */
    fun resolveKey(
        layout: KeyLayout,
        x: Float,
        y: Float,
        hit: Char?,
        typedSoFar: CharSequence,
        textBefore: CharSequence,
    ): Char? {
        val cfg = resolver.config
        if (!cfg.enabled || hit == null) return hit
        if (resolver.isSettled(layout, x, y, hit)) return hit
        val touch = (if (config.learning && config.learnTouch) frozenTouch[layout.profileId] else null)
            ?: TouchModel.UNLEARNED
        val prior = if (cfg.useLanguage) resolver.prior(typedSoFar, contextOf(textBefore)) else null
        return resolver.resolve(layout, touch, x, y, hit, prior)
    }

    /** How likely each key is to come next; for display. Indices as [Decoder.keyIndex], then the word ending. */
    fun nextKeyChances(typedSoFar: CharSequence, textBefore: CharSequence): FloatArray? {
        val prior = resolver.prior(typedSoFar, contextOf(textBefore)) ?: return null
        return FloatArray(prior.logP.size) { exp(prior.logP[it]) }
    }

    private fun decoder(layout: KeyLayout): Decoder {
        return decoders.getOrPut(layout.profileId) { Decoder(lm, touchModel(layout), user, decoderConfig) }
    }

    /** Builds the language model context from the text in front of the word being typed. */
    @Synchronized
    fun contextFor(textBefore: CharSequence): DecodeContext = contextOf(textBefore)

    private fun contextOf(textBefore: CharSequence): DecodeContext {
        var i = textBefore.length - 1
        while (i >= 0 && isTransparent(textBefore[i])) i--
        if (i < 0 || isSentenceEnd(textBefore[i])) return DecodeContext.SentenceStart
        val end = i + 1
        while (i >= 0 && !textBefore[i].isWhitespace() && !isSentenceEnd(textBefore[i])) i--
        var word = textBefore.subSequence(i + 1, end).toString()
        // Strip quotes and brackets hugging the word.
        word = word.trimStart { !it.isLetterOrDigit() }.trimEnd { !it.isLetterOrDigit() }
        if (word.isEmpty()) return DecodeContext.SentenceStart
        val key = foldWord(word)
        if (key.any { Decoder.keyIndex(it) < 0 }) return DecodeContext(LanguageModel.UNK, null)
        return DecodeContext(lm.idFor(word), key)
    }

    /** True if [textBefore] ends where a new sentence would begin. */
    fun isSentenceStart(textBefore: CharSequence): Boolean {
        var i = textBefore.length - 1
        while (i >= 0 && isTransparent(textBefore[i])) i--
        return i < 0 || isSentenceEnd(textBefore[i])
    }

    /**
     * Decodes the word being typed.
     *
     * @param taps One entry per character of the word, in order.
     * @param textBefore Editor text in front of the word, for context.
     * @param maxAlternatives How many alternatives to return.
     * @param allowCorrection False where the caller knows the word must be left alone (the user moved the cursor
     *  into it, say); suggestions are still produced.
     */
    @Synchronized
    fun suggest(
        taps: List<Tap>,
        layout: KeyLayout,
        textBefore: CharSequence,
        maxAlternatives: Int = 8,
        allowCorrection: Boolean = true,
    ): SuggestResult {
        val typed = buildString { for (t in taps) append(t.char) }
        if (taps.isEmpty()) return SuggestResult(typed, null, emptyList(), false)
        val context = contextFor(textBefore)
        val result = decoder(layout).decode(taps, layout, context, maxCompletions = if (maxAlternatives > 0) 3 else 0)
        val literal = result.hypotheses.first { it.kind == Hypothesis.Kind.LITERAL }
        val pattern = casePattern(typed)

        // Softmax over the readings for a confidence figure.
        val best = result.hypotheses.first().cost
        var z = 0f
        for (h in result.hypotheses) z += exp(best - h.cost)
        fun conf(h: Hypothesis) = exp(best - h.cost) / z

        var autoCorrection: Suggestion? = null
        val top = result.hypotheses.firstOrNull {
            it.kind == Hypothesis.Kind.CORRECTION || it.kind == Hypothesis.Kind.SPLIT
        }
        val hidden = !allowOffensive
        val correctable = config.autoCorrect && allowCorrection && pattern != CasePattern.MIXED &&
            !user.isKept(result.literalKey) && taps.all { it.hasPosition || it.char == '\'' }
        // If the likeliest reading is a word we are not allowed to offer, the user most likely meant exactly
        // that word; replacing it with the runner-up would be worse than leaving the typo.
        if (correctable && top != null && top.cost < literal.cost && !(hidden && top.offensive)) {
            var threshold = if (result.literalKnown) config.thresholdKnown else config.thresholdUnknown
            if (top.kind == Hypothesis.Kind.SPLIT) threshold += config.thresholdSplitExtra
            if (taps.size <= 2) threshold += config.thresholdShortExtra
            // An all-caps unknown string is an acronym more often than a typo.
            if (pattern == CasePattern.UPPER && !result.literalKnown) threshold += 3f
            val rejected = user.isRejected(result.literalKey, foldWord(top.text))
            if (!rejected && literal.cost - top.cost >= threshold) {
                autoCorrection = Suggestion(applyCase(top.text, pattern), top.kind, conf(top))
            }
        }
        // A known word typed in lowercase may only need its capital letter.
        if (autoCorrection == null && correctable && !config.preserveLowercase && pattern == CasePattern.LOWER &&
            literal.text != typed && foldWord(literal.text) == result.literalKey && !user.isKept(result.literalKey)
        ) {
            autoCorrection = Suggestion(literal.text, Hypothesis.Kind.CORRECTION, conf(literal))
        }

        val alternatives = ArrayList<Suggestion>()
        val seen = HashSet<String>()
        seen.add(typed)
        autoCorrection?.let { seen.add(it.text) }
        for (h in result.hypotheses) {
            if (alternatives.size >= maxAlternatives) break
            if (h.kind == Hypothesis.Kind.LITERAL || (hidden && h.offensive)) continue
            val text = applyCase(h.text, pattern)
            if (seen.add(text)) alternatives.add(Suggestion(text, h.kind, conf(h)))
        }
        return SuggestResult(typed, autoCorrection, alternatives, result.literalKnown)
    }

    /** Words likely to come next when nothing has been typed yet. */
    @Synchronized
    fun predictNext(textBefore: CharSequence, count: Int = 3, capitalise: Boolean = false): List<String> {
        val context = contextFor(textBefore)
        val out = ArrayList<String>()
        for (id in lm.topSuccessors(context.prevId, count + 4)) {
            if (!allowOffensive && lm.isOffensive(id)) continue
            var word = lm.word(id)
            if (config.preserveLowercase && !capitalise && word.length == 1) word = word.lowercase()
            if (capitalise) word = word.replaceFirstChar { it.uppercaseChar() }
            if (!out.contains(word)) out.add(word)
            if (out.size >= count) break
        }
        return out
    }

    /**
     * Tells the engine a word was committed. Learning from it is deferred until the next commit, so that
     * [revertLast] can still cancel it.
     *
     * @param typed What the user typed.
     * @param committed What went into the editor (equal to [typed] unless corrected or picked from the strip).
     */
    @Synchronized
    fun commit(taps: List<Tap>, layout: KeyLayout, textBefore: CharSequence, typed: String, committed: String) {
        flush()
        if (!config.learning) return
        // A word the user restored after a correction, and then typed on past, was meant as typed.
        revertedWord?.let {
            if (config.learnWords) user.keep(it)
            revertedWord = null
            revertedTo = null
            dirty = true
        }
        val context = contextFor(textBefore)
        var suspect = false
        if (typed == committed && taps.isNotEmpty()) {
            // Usually free: the decoder still holds the search for exactly these taps.
            val result = decoder(layout).decode(taps, layout, context, maxCompletions = 0)
            if (lm.idsForKey(result.literalKey).isEmpty() && !user.isKept(result.literalKey)) {
                val nearest = result.hypotheses.firstOrNull {
                    it.kind == Hypothesis.Kind.CORRECTION || it.kind == Hypothesis.Kind.SPLIT
                }
                suspect = nearest != null && nearest.cost <= result.literalCost + SUSPECT_MARGIN
            }
        }
        pending = Commit(
            taps = ArrayList(taps),
            layout = layout,
            typed = typed,
            committed = committed,
            context = context,
            atSentenceStart = isSentenceStart(textBefore),
            corrected = typed != committed,
            suspect = suspect,
        )
    }

    /**
     * The last committed word was a correction and the user undid it. What that means depends on what they do
     * next. If they carry on typing, the restored word was what they wanted: it is kept as a real word (see
     * [commit]). If they go back and edit it ([discardPending]), it was a typo after all, just not of the word
     * the keyboard guessed; that counts once against this particular correction, and a correction undone twice
     * is not made again.
     */
    @Synchronized
    fun revertLast() {
        val commit = pending ?: return
        pending = null
        if (!commit.corrected || !config.learning || !config.learnWords) return
        revertedWord = normaliseForLearning(commit.typed, commit.atSentenceStart)
        revertedTo = commit.committed
    }

    /**
     * The user asked outright for [typed] to be put back in place of a correction. Unlike [revertLast] there is
     * nothing left to wait for: the word is kept from now on.
     */
    @Synchronized
    fun restoreAndKeep(typed: String) {
        val commit = pending
        var word = typed
        if (commit != null && commit.corrected && commit.typed == typed) {
            pending = null
            word = normaliseForLearning(typed, commit.atSentenceStart)
        }
        revertedWord = null
        revertedTo = null
        if (!config.learning || !config.learnWords) return
        user.keep(word)
        dirty = true
        publish()
    }

    /** The user picked their own typed text from the strip: treat it as a word from now on. */
    @Synchronized
    fun keepWord(word: String) {
        if (!config.learning || !config.learnWords) return
        user.keep(word)
        dirty = true
        publish()
    }

    /** The keyboard was put away. The next time it comes up the phone may be held differently. */
    @Synchronized
    fun endSession() {
        flush()
        touchModels.values.forEach { it.resetRecent() }
        decoders.values.forEach { it.touchModelVersion++ }
        publish()
    }

    /** Removes a word from what the engine has learned. */
    @Synchronized
    fun forgetWord(word: String): Boolean = user.forget(word).also { if (it) dirty = true }

    /** Applies any learning still held back for [revertLast]. */
    @Synchronized
    fun flush() {
        val commit = pending ?: return
        pending = null
        learnFrom(commit)
    }

    /** Drops learning that is still held back, for example when the user edits the committed word. */
    @Synchronized
    fun discardPending() {
        pending = null
        val typed = revertedWord
        val corrected = revertedTo
        if (typed != null && corrected != null) {
            user.reject(typed, corrected)
            dirty = true
        }
        revertedWord = null
        revertedTo = null
    }

    private fun learnFrom(commit: Commit) {
        learnUnpublished(commit)
        publish(words = false)
    }

    private fun learnUnpublished(commit: Commit) {
        // Learning a string that is probably a typo would teach the keyboard to stop fixing it.
        if (commit.suspect) return
        val words = commit.committed.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 2) return
        var prevKey = commit.context.prevKey
        var known = true
        for ((index, word) in words.withIndex()) {
            val key = foldWord(word)
            if (key.any { Decoder.keyIndex(it) < 0 }) return
            if (lm.idsForKey(key).isEmpty() && !user.isKept(key)) known = false
            if (config.learnWords) user.learn(prevKey, normaliseForLearning(word, commit.atSentenceStart && index == 0))
            prevKey = key
        }
        dirty = true
        // Touch statistics come only from single words whose spelling can be trusted.
        if (words.size != 1 || !known || !config.learnTouch) return
        val key = foldWord(words[0])
        val decoder = decoder(commit.layout)
        val alignment = decoder.align(key, commit.taps, commit.layout) ?: return
        val touch = touchModel(commit.layout)
        var learned = false
        for ((i, tap) in commit.taps.withIndex()) {
            val letter = alignment.letterOfTap[i]
            if (letter < 0 || !tap.hasPosition) continue
            val keyIndex = commit.layout.indexOf(key[letter])
            if (keyIndex < 0) continue
            touch.learn(commit.layout, commit.layout.keys[keyIndex], tap.x, tap.y)
            learned = true
        }
        if (learned) decoder.touchModelVersion++
    }

    /** Lowercases a word that is capitalised only because it starts a sentence. */
    private fun normaliseForLearning(word: String, atSentenceStart: Boolean): String {
        if (!atSentenceStart || casePattern(word) != CasePattern.CAPITALISED) return word
        val ids = lm.idsForKey(foldWord(word))
        if (ids.any { lm.word(it) == word }) return word // "I", "Monday": the capital belongs to the word
        return word.replaceFirstChar { it.lowercaseChar() }
    }

    private enum class CasePattern { LOWER, CAPITALISED, UPPER, MIXED }

    private fun casePattern(typed: String): CasePattern {
        var upper = 0
        var letters = 0
        for (c in typed) {
            if (c.isLetter()) {
                letters++
                if (c.isUpperCase()) upper++
            }
        }
        return when {
            upper == 0 -> CasePattern.LOWER
            upper == letters && letters >= 2 -> CasePattern.UPPER
            upper == 1 && typed.first { it.isLetter() }.isUpperCase() -> CasePattern.CAPITALISED
            else -> CasePattern.MIXED
        }
    }

    /** Gives dictionary text the letter case the user was typing in. */
    private fun applyCase(text: String, pattern: CasePattern): String = when (pattern) {
        CasePattern.UPPER -> text.uppercase()
        CasePattern.CAPITALISED -> text.replaceFirstChar { it.uppercaseChar() }
        CasePattern.LOWER -> if (config.preserveLowercase) text.lowercase() else text
        CasePattern.MIXED -> text
    }

    /** Statistics for the settings screen. */
    @Synchronized
    fun stats(): EngineStats {
        val taps = touchModels.values.sumOf { it.sampleCount.toDouble() }.toFloat()
        return EngineStats(user.wordCount, user.totalCount, taps)
    }

    /**
     * The fitted touch distribution per key, for display: the layout's profile id and, for each key that has
     * been learned from, its sample count and parameters. With [profileId] null, the most used layout is taken.
     */
    @Synchronized
    fun touchSnapshot(profileId: String? = null): Pair<String, Map<Char, Pair<Float, TouchModel.KeyParams>>>? {
        val id = profileId?.takeIf { touchModels.containsKey(it) }
            ?: touchModels.maxByOrNull { it.value.sampleCount }?.key
            ?: return null
        return id to touchModels.getValue(id).snapshot()
    }

    /** The most recent taps on each key of the layout [profileId]; see [TouchModel.recentTaps]. */
    @Synchronized
    fun recentTaps(profileId: String): Map<Char, FloatArray> = touchModels[profileId]?.recentTaps() ?: emptyMap()

    /** Forgets everything learned. */
    @Synchronized
    fun reset(words: Boolean = true, touch: Boolean = true) {
        pending = null
        revertedWord = null
        revertedTo = null
        if (words) user.reset()
        if (touch) {
            touchModels.values.forEach { it.reset() }
            decoders.values.forEach { it.touchModelVersion++ }
        }
        dirty = true
        publish()
    }

    @Synchronized
    fun save(stream: OutputStream) {
        flush()
        val out = DataOutputStream(stream.buffered())
        out.writeInt(FILE_MAGIC)
        out.writeInt(FILE_VERSION)
        user.write(out)
        out.writeInt(touchModels.size)
        for ((id, model) in touchModels) {
            out.writeUTF(id)
            model.write(out)
        }
        out.flush()
        dirty = false
    }

    @Synchronized
    fun load(stream: InputStream) {
        val input = DataInputStream(stream.buffered())
        if (input.readInt() != FILE_MAGIC) return
        val version = input.readInt()
        if (version != FILE_VERSION && version != FILE_VERSION_NO_TRAILS) return
        user.read(input)
        touchModels.clear()
        decoders.clear()
        repeat(input.readInt()) {
            val id = input.readUTF()
            touchModels[id] = TouchModel().also { it.read(input, withTrails = version >= FILE_VERSION) }
        }
        dirty = false
        publish()
    }

    companion object {
        private const val FILE_MAGIC = 0x46535544 // "FSUD"
        private const val FILE_VERSION = 3
        private const val FILE_VERSION_NO_TRAILS = 2
        private const val WORDS_PUBLISH_EVERY = 40

        /** An unknown word within this many nats of a known one is not learned just from being typed. */
        private const val SUSPECT_MARGIN = 5f

        private fun isSentenceEnd(c: Char) = c == '.' || c == '!' || c == '?' || c == ';' || c == '\n' || c == '…'

        /** Characters the context skips over: spaces and punctuation that does not end a sentence. */
        private fun isTransparent(c: Char) = c.isWhitespace() && c != '\n' || c == ',' || c == '"' || c == ')' ||
            c == '(' || c == ':' || c == '-' || c == '“' || c == '”'
    }
}

class EngineStats(val learnedWords: Int, val wordsTyped: Float, val tapsLearned: Float)
