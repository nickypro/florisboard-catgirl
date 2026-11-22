/*
 * Copyright (C) 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.patrickgold.florisboard.ime.nlp.spatial

import android.content.Context
import android.os.Process
import android.util.Log
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.ime.editor.EditorContent
import dev.patrickgold.florisboard.ime.keyboard.KeyboardMode
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionProvider
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import dev.patrickgold.florisboard.ime.smartbar.CandidatesDisplayMode
import dev.patrickgold.florisboard.ime.text.key.KeyCode
import dev.patrickgold.florisboard.ime.text.key.KeyType
import dev.patrickgold.florisboard.ime.text.key.KeyVariation
import dev.patrickgold.florisboard.editorInstance
import dev.patrickgold.florisboard.ime.text.keyboard.TextKey
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyboard
import dev.patrickgold.florisboard.keyboardManager
import dev.patrickgold.florisboard.lib.devtools.flogError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.florisboard.lib.spatial.EngineStats
import org.florisboard.lib.spatial.KeyGeom
import org.florisboard.lib.spatial.KeyLayout
import org.florisboard.lib.spatial.LanguageModel
import org.florisboard.lib.spatial.SpatialEngine
import org.florisboard.lib.spatial.SuggestResult
import org.florisboard.lib.spatial.Tap
import org.florisboard.lib.spatial.TouchModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Connects the keyboard to the spatial autocorrect engine.
 *
 * The keyboard reports every character key press together with where the finger landed. This class keeps those
 * taps lined up with the word currently being typed in the editor, asks the engine what the taps most likely
 * meant, and turns the answer into suggestion strip candidates, an automatic correction when a word is finished,
 * and an undo when that correction is backspaced.
 */
class SpatialAutocorrect(context: Context) {
    private val appContext = context.applicationContext
    private val prefs by FlorisPreferenceStore
    private val keyboardManager by appContext.keyboardManager()
    private val editorInstance by appContext.editorInstance()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @Volatile
    private var engine: SpatialEngine? = null
    private val loadStarted = AtomicBoolean(false)

    /** Held around decodes, so that the main thread can give up waiting for one (see [onWordFinished]). */
    private val engineLock = ReentrantLock()
    private val saveQueued = AtomicBoolean(false)
    private val userFile get() = File(File(appContext.filesDir, "spatial").also { it.mkdirs() }, "learned.bin")

    /** The candidates' source provider, so that long-pressing a candidate reaches [forget]. */
    var provider: SuggestionProvider? = null

    /**
     * One typed character and, if it came from a plain key press, where the finger landed. The [tap] object is
     * created once and handed to the engine every time, which lets the engine recognise input it has already
     * decoded and only do the work for the newest letter.
     */
    private class Entry(val char: Char, val layout: KeyLayout?, val tap: Tap)

    private class PendingTouch(val code: Int, val x: Float, val y: Float, val layout: KeyLayout)

    /** A correction that a backspace can still undo. */
    private class Revertible(val typed: String, val committed: String, var cursor: Int = -1)

    class Revert(val deleteCount: Int, val replacement: String)

    private val trace = ArrayList<Entry>()
    private var pendingTouch: PendingTouch? = null

    @Volatile
    private var revertible: Revertible? = null

    private class CachedLayout(val layout: KeyLayout?)

    private val _likelyKeys = MutableStateFlow<FloatArray?>(null)

    /**
     * How likely each letter key (a to z, by index) is to be pressed next, for the keyboard to show when the user
     * has asked to see it. Null when there is nothing to show.
     */
    val likelyKeys = _likelyKeys.asStateFlow()

    private val layouts = HashMap<Long, CachedLayout>()
    private var lastLayout: KeyLayout? = null
    private val fallbackLayout by lazy { KeyLayout.qwerty() }

    val isLoaded: Boolean get() = engine != null

    /** Loads the language model and what was learned earlier. Returns immediately; safe to call repeatedly. */
    fun ensureLoaded() {
        if (!loadStarted.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            // Loading and warming up take a while and all of a core. The keyboard is usable without the engine,
            // so this must never compete with the thread that handles key presses.
            val thread = Process.myTid()
            val priority = Process.getThreadPriority(thread)
            Process.setThreadPriority(thread, Process.THREAD_PRIORITY_BACKGROUND)
            try {
                val start = System.currentTimeMillis()
                val model = appContext.assets.open(MODEL_ASSET).use { LanguageModel.load(it) }
                val loaded = SpatialEngine(model)
                val file = userFile
                if (file.exists()) {
                    try {
                        file.inputStream().use { loaded.load(it) }
                    } catch (e: Exception) {
                        flogError { "Could not read learned typing data, starting fresh: $e" }
                        loaded.reset()
                    }
                }
                val loadedAt = System.currentTimeMillis()
                warmUp(loaded)
                engine = loaded
                Log.i(TAG, "model loaded in ${loadedAt - start} ms, warmed up in ${System.currentTimeMillis() - loadedAt} ms")
            } catch (e: Exception) {
                flogError { "Could not load the spatial autocorrect model: $e" }
                loadStarted.set(false)
            } finally {
                // The thread belongs to a shared pool: hand it back as it was.
                Process.setThreadPriority(thread, priority)
            }
        }
    }

    /**
     * Decodes a few words before the engine goes live, so that the runtime has compiled the decoder's inner loops
     * by the time the user's first keystrokes arrive. Nothing is learned from this.
     */
    private fun warmUp(e: SpatialEngine) {
        val keyLayout = fallbackLayout
        val words = listOf("the", "because", "tomorow", "seehow", "something")
        repeat(WARM_UP_ROUNDS) {
            for (word in words) {
                val taps = word.map { char ->
                    val key = keyLayout.keys[keyLayout.indexOf(char)]
                    Tap(key.centerX, key.centerY, char)
                }
                for (k in 1..taps.size) e.suggest(taps.subList(0, k), keyLayout, "we need to ")
            }
        }
    }

    /** Whether corrections and suggestions should be produced for the editor that currently has focus. */
    private fun isUsable(): Boolean {
        val state = keyboardManager.activeState
        return prefs.suggestion.enabled.get() && state.keyVariation == KeyVariation.NORMAL
    }

    private fun configured(): SpatialEngine? {
        val e = engine ?: return null
        val cfg = e.config
        val level = prefs.spatial.aggressiveness.get()
        cfg.autoCorrect = prefs.spatial.autoCorrect.get()
        cfg.thresholdKnown = level.thresholdKnown
        cfg.thresholdUnknown = level.thresholdUnknown
        cfg.preserveLowercase = !prefs.spatial.fixCapitalization.get()
        cfg.learnTouch = prefs.spatial.learnTouch.get()
        cfg.learnWords = prefs.spatial.learnWords.get()
        cfg.learning = cfg.learnTouch || cfg.learnWords
        e.allowOffensive = !prefs.suggestion.blockPossiblyOffensive.get()
        return e
    }

    /**
     * Runs [block], and if it throws, logs the error, forgets the current word's taps and returns [fallback].
     * Autocorrect is a convenience; a fault in it must leave a keyboard that still types.
     */
    private inline fun <T> guarded(fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (e: Exception) {
            flogError { "Spatial autocorrect failed, input left as typed: ${e.stackTraceToString()}" }
            try {
                resetTrace()
                revertible = null
            } catch (_: Exception) {
            }
            fallback
        }
    }

    // --- Choosing the key for a tap (main thread) ---

    /**
     * Called when a finger comes down at ([x], [y]) on [hit], before any key is pressed. Returns the key that
     * should be pressed: [hit] itself, or a neighbouring letter that explains the tap better given where the
     * user's taps usually land and what they are likely to be typing.
     */
    fun resolveKey(keyboard: TextKeyboard, hit: TextKey?, x: Float, y: Float): TextKey? {
        return guarded(hit) { resolveKeyUnguarded(keyboard, hit, x, y) }
    }

    private fun resolveKeyUnguarded(keyboard: TextKeyboard, hit: TextKey?, x: Float, y: Float): TextKey? {
        if (hit == null || !prefs.spatial.adaptiveTargets.get()) return hit
        val e = engine ?: return hit
        if (!isUsable()) return hit
        val data = hit.computedData
        val hitChar = when {
            data.code == KeyCode.SPACE -> ' '
            data.type == KeyType.CHARACTER && data.code in 0x41..0xFFFF && Character.isLetter(data.code) ->
                data.code.toChar().lowercaseChar()
            else -> return hit
        }
        val keyLayout = layoutOf(keyboard) ?: return hit
        if (hitChar != ' ' && keyLayout.indexOf(hitChar) < 0) return hit
        val (typed, before) = wordInProgress(editorInstance.activeContent) ?: return hit
        val resolved = e.resolveKey(keyLayout, x, y, hitChar, typed, before)
        if (resolved == null || resolved == hitChar) return hit
        val target = keyTyping(keyboard, resolved) ?: return hit
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "tap on '$hitChar' given to '$resolved' after \"$typed\"")
        return target
    }

    /**
     * The letters of the word the cursor is at the end of, and the text in front of them. Null where the next key
     * should not be second-guessed: with a selection, with the cursor inside a word, or in the middle of
     * something that is not a word.
     */
    private fun wordInProgress(content: EditorContent): Pair<String, String>? {
        val selection = content.selection
        if (!selection.isValid || selection.isSelectionMode) return null
        // With the cursor inside a word there is no telling what the next letter should be.
        if (content.textAfterSelection.firstOrNull()?.isLetterOrDigit() == true) return null
        val before = content.textBeforeSelection
        var start = before.length
        while (start > 0 && (before[start - 1].isLetter() || before[start - 1] == '\'' || before[start - 1] == '’')) start--
        // Letters glued to a digit or to a symbol such as @ or / are a name, an address or a code, not a word.
        val glue = before.getOrNull(start - 1)
        if (glue != null && !glue.isWhitespace() && glue !in WORD_LEAD_INS) return null
        return before.substring(start) to before.substring(0, start)
    }

    /** Refreshes [likelyKeys] for the text in [content], if the user wants likely letters shown. */
    private fun publishLikelyKeys(e: SpatialEngine?, content: EditorContent) {
        var chances: FloatArray? = null
        if (e != null && prefs.spatial.showLikelyKeys.get() && prefs.spatial.adaptiveTargets.get() && isUsable()) {
            val word = wordInProgress(content)
            if (word != null) chances = e.nextKeyChances(word.first, word.second)
        }
        if (chances != null || _likelyKeys.value != null) _likelyKeys.value = chances
    }

    /** The visible key of [keyboard] that types the letter [char]. */
    private fun keyTyping(keyboard: TextKeyboard, char: Char): TextKey? {
        for (key in keyboard.keys()) {
            if (!key.isVisible || !key.isEnabled) continue
            val data = key.computedData
            if (data.type == KeyType.CHARACTER && data.code in 0x41..0xFFFF &&
                Character.toLowerCase(data.code) == char.code
            ) {
                return key
            }
        }
        return null
    }

    // --- Tap bookkeeping (main thread) ---

    /**
     * Called by the keyboard view just before it dispatches a plain press of a character key, with the position
     * of the touch in keyboard coordinates. The position is attached to the character once it is committed.
     */
    fun onKeyTouched(keyboard: TextKeyboard, code: Int, x: Float, y: Float) {
        val keyLayout = layoutOf(keyboard)
        pendingTouch = if (keyLayout != null) PendingTouch(code, x, y, keyLayout) else null
    }

    fun clearPendingTouch() {
        pendingTouch = null
    }

    /** Called after a character key has put [text] into the editor. */
    fun onCharCommitted(text: String, code: Int) {
        val touch = pendingTouch
        pendingTouch = null
        val char = text.singleOrNull()
        synchronized(trace) {
            if (char == null || !(char.isLetter() || char == '\'' || char == '’')) {
                // A separator: the word is over. A correction just made for it stays undoable.
                trace.clear()
                return
            }
            revertible = null
            if (touch != null && touch.code == code) {
                trace.add(Entry(char, touch.layout, Tap(touch.x, touch.y, char)))
            } else {
                trace.add(Entry(char, null, Tap.literal(char)))
            }
            if (trace.size > MAX_TRACE) trace.removeAt(0)
        }
    }

    /** Called when the character before the cursor is deleted by the user. */
    fun onBackspace() {
        synchronized(trace) {
            if (trace.isNotEmpty()) trace.removeAt(trace.size - 1)
        }
        // Going back into a word means it was not right as committed: do not learn from it.
        engine?.discardPending()
        revertible = null
    }

    /** Forgets the taps of the current word, for anything that puts text in the editor other than key presses. */
    fun resetTrace() {
        synchronized(trace) { trace.clear() }
        pendingTouch = null
    }

    private class Aligned(val taps: List<Tap>, val layout: KeyLayout, val fullyTyped: Boolean)

    /**
     * Lines the recorded taps up with [word], the composing text in the editor. Characters that were not typed in
     * this run (the cursor was moved into an existing word, say) become taps without a position.
     */
    private fun align(word: String): Aligned {
        val entries = synchronized(trace) { ArrayList(trace) }
        // Find the stretch of the trace that matches the longest tail of the word. Typing can run ahead of the
        // editor, so the match may end before the newest taps.
        var bestEnd = entries.size
        var bestLength = 0
        for (end in entries.size downTo maxOf(0, entries.size - 4)) {
            var m = 0
            while (m < word.length && m < end && entries[end - 1 - m].char == word[word.length - 1 - m]) m++
            if (m > bestLength) {
                bestLength = m
                bestEnd = end
            }
        }
        val keyLayout = (0 until bestLength).firstNotNullOfOrNull { entries[bestEnd - 1 - it].layout } ?: fallbackLayout
        val taps = ArrayList<Tap>(word.length)
        val unmatched = word.length - bestLength
        for (i in word.indices) {
            val entry = if (i >= unmatched) entries[bestEnd - bestLength + (i - unmatched)] else null
            when {
                entry == null -> taps.add(Tap.literal(word[i]))
                entry.layout === keyLayout || entry.layout == null -> taps.add(entry.tap)
                // Typed on a different layout (the keyboard was resized mid-word): the position means nothing here.
                else -> taps.add(Tap.literal(word[i]))
            }
        }
        return Aligned(taps, keyLayout, fullyTyped = unmatched == 0)
    }

    /**
     * Describes [keyboard]'s letter keys to the engine. Null for anything that is not a letter layout.
     *
     * The shifted and unshifted keyboards are different objects with the same geometry, and a word usually starts
     * on one and continues on the other. Layouts are therefore cached by geometry, so both yield the same object.
     */
    private fun layoutOf(keyboard: TextKeyboard): KeyLayout? {
        if (keyboard.mode != KeyboardMode.CHARACTERS) return null
        var hash = 17L
        for (key in keyboard.keys()) {
            val bounds = key.touchBounds
            val code = key.computedData.code
            val folded = if (code in 0x41..0xFFFF) Character.toLowerCase(code) else code
            hash = hash * 31 + folded
            hash = hash * 31 + bounds.left.toRawBits()
            hash = hash * 31 + bounds.top.toRawBits()
            hash = hash * 31 + bounds.right.toRawBits()
            hash = hash * 31 + bounds.bottom.toRawBits()
        }
        layouts[hash]?.let { return it.layout }
        val keys = ArrayList<KeyGeom>()
        var spaceLeft = 0f
        var spaceTop = 0f
        var spaceRight = 0f
        var spaceBottom = 0f
        val seen = HashSet<Char>()
        for (key in keyboard.keys()) {
            if (!key.isVisible || key.touchBounds.isEmpty()) continue
            val data = key.computedData
            val bounds = key.touchBounds
            if (data.code == KeyCode.SPACE) {
                spaceLeft = bounds.left; spaceTop = bounds.top; spaceRight = bounds.right; spaceBottom = bounds.bottom
            } else if (data.type == KeyType.CHARACTER && data.code in 0x41..0xFFFF && Character.isLetter(data.code)) {
                val char = data.code.toChar().lowercaseChar()
                if (seen.add(char)) keys.add(KeyGeom(char, bounds.left, bounds.top, bounds.right, bounds.bottom))
            }
        }
        val result = if (keys.size >= MIN_LETTER_KEYS) {
            val unitW = keys.map { it.right - it.left }.sorted()[keys.size / 2]
            val unitH = keys.map { it.bottom - it.top }.sorted()[keys.size / 2]
            // The bottom row's touch area reaches below the keyboard; the bar itself is one row tall.
            spaceBottom = minOf(spaceBottom, spaceTop + unitH)
            // Keys by row, left to right; wide keys (landscape) get their own statistics.
            val rows = keys.groupBy { Math.round(it.centerY / unitH) }.toSortedMap().values
                .joinToString("|") { row -> row.sortedBy { it.centerX }.joinToString("") { it.char.toString() } }
            val shape = if (unitW > unitH) "wide" else "tall"
            KeyLayout(keys, spaceLeft, spaceTop, spaceRight, spaceBottom, "$rows/$shape")
        } else {
            null
        }
        if (layouts.size >= MAX_LAYOUTS) layouts.clear()
        layouts[hash] = CachedLayout(result)
        if (result != null) lastLayout = result
        return result
    }

    // --- Suggestions ---

    /** Candidates for the suggestion strip. May be called from any thread. */
    fun suggest(content: EditorContent, maxCandidateCount: Int): List<SuggestionCandidate> {
        return guarded(emptyList()) { suggestUnguarded(content, maxCandidateCount) }
    }

    private fun suggestUnguarded(content: EditorContent, maxCandidateCount: Int): List<SuggestionCandidate> {
        ensureLoaded()
        val e = configured()
        publishLikelyKeys(e, content)
        if (e == null || !isUsable()) return emptyList()
        val word = content.composingText
        val textBefore = content.textBeforeSelection.dropLast(word.length)
        if (word.isEmpty()) {
            // Right behind a correction, the first thing on offer is the word as it was typed.
            val undo = listOfNotNull(revertCandidate(content))
            if (!prefs.spatial.nextWordPrediction.get() || textBefore.isBlank() || content.selection.isSelectionMode) {
                return undo
            }
            if (!textBefore.last().isWhitespace()) return undo
            val capitalise = prefs.correction.autoCapitalization.get() && e.isSentenceStart(textBefore)
            return undo + e.predictNext(textBefore, count = 3, capitalise = capitalise).map { text ->
                WordSuggestionCandidate(
                    text = text,
                    confidence = 0.5,
                    isEligibleForUserRemoval = false,
                    sourceProvider = provider,
                )
            }
        }
        val aligned = align(word)
        val start = System.nanoTime()
        val result = engineLock.withLock {
            e.suggest(aligned.taps, aligned.layout, textBefore, maxCandidateCount, aligned.fullyTyped)
        }
        // adb shell setprop log.tag.SpatialAutocorrect DEBUG
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            val micros = (System.nanoTime() - start) / 1000
            Log.d(TAG, "decoded ${aligned.taps.size} taps in $micros us (typed in full: ${aligned.fullyTyped})")
        }
        return candidatesFor(result, maxCandidateCount)
    }

    private fun candidatesFor(result: SuggestResult, maxCount: Int): List<SuggestionCandidate> {
        val auto = result.autoCorrection?.let { s ->
            WordSuggestionCandidate(
                text = s.text,
                confidence = s.confidence.toDouble(),
                isEligibleForAutoCommit = true,
                isEligibleForUserRemoval = false,
                sourceProvider = provider,
            )
        }
        val typed = WordSuggestionCandidate(
            text = result.typed,
            confidence = 0.5,
            isEligibleForUserRemoval = false,
            sourceProvider = provider,
            isVerbatim = auto != null,
        )
        val others = result.alternatives.map { s ->
            WordSuggestionCandidate(
                text = s.text,
                confidence = s.confidence.toDouble(),
                isEligibleForUserRemoval = true,
                sourceProvider = provider,
            )
        }
        return buildList {
            if (prefs.suggestion.displayMode.get() == CandidatesDisplayMode.CLASSIC) {
                // Three fixed slots: what a space will commit sits in the middle.
                if (auto != null) {
                    add(typed); add(auto)
                    others.firstOrNull()?.let { add(it) }
                } else if (others.isEmpty()) {
                    add(typed)
                } else {
                    add(others[0]); add(typed)
                    others.getOrNull(1)?.let { add(it) }
                }
            } else {
                if (auto != null) {
                    add(auto); add(typed)
                }
                addAll(others)
            }
        }.take(maxCount.coerceAtLeast(3))
    }

    // --- Finishing a word ---

    /**
     * Called when a word separator is about to be committed after the composing word in [content]. Returns the
     * correction to commit in place of the word, or null to leave it as typed. Either way the word is handed to
     * the engine to learn from.
     *
     * @param revertible Whether a following backspace should be able to undo the correction.
     */
    fun onWordFinished(content: EditorContent, revertible: Boolean): SuggestionCandidate? {
        return guarded(null) { onWordFinishedUnguarded(content, revertible) }
    }

    private fun onWordFinishedUnguarded(content: EditorContent, revertible: Boolean): SuggestionCandidate? {
        this.revertible = null
        val word = content.composingText
        val e = configured()
        if (e == null || word.isEmpty() || !isUsable() || content.selection.isSelectionMode) {
            resetTrace()
            return null
        }
        val textBefore = content.textBeforeSelection.dropLast(word.length)
        val aligned = align(word)
        // This runs on the main thread in the middle of a key press. If a background decode is hogging the
        // engine, typing wins: the word goes in as typed.
        if (!engineLock.tryLock(MAX_MAIN_THREAD_WAIT_MS, TimeUnit.MILLISECONDS)) {
            resetTrace()
            return null
        }
        val result: SuggestResult
        try {
            result = e.suggest(aligned.taps, aligned.layout, textBefore, maxAlternatives = 0, aligned.fullyTyped)
            val committed = result.autoCorrection?.text ?: result.typed
            if (!keyboardManager.activeState.isIncognitoMode && aligned.fullyTyped) {
                e.commit(aligned.taps, aligned.layout, textBefore, result.typed, committed)
                scheduleSave()
            } else {
                e.flush()
            }
        } finally {
            engineLock.unlock()
        }
        val correction = result.autoCorrection
        val committed = correction?.text ?: result.typed
        resetTrace()
        if (correction == null) return null
        if (revertible) this.revertible = Revertible(result.typed, committed)
        return WordSuggestionCandidate(
            text = committed,
            confidence = correction.confidence.toDouble(),
            isEligibleForAutoCommit = true,
            isEligibleForUserRemoval = false,
            sourceProvider = provider,
        )
    }

    /** Called once the separator following a correction is in the editor, with the cursor position after it. */
    fun armRevert(cursor: Int) {
        revertible?.cursor = cursor
    }

    /** The typed word as a strip candidate, while the cursor still sits right behind its correction. */
    private fun revertCandidate(content: EditorContent): SuggestionCandidate? {
        val r = revertible ?: return null
        val selection = content.selection
        if (r.cursor < 0 || !selection.isValid || selection.isSelectionMode || selection.start != r.cursor) return null
        return WordSuggestionCandidate(
            text = r.typed,
            confidence = 1.0,
            isEligibleForUserRemoval = false,
            sourceProvider = provider,
            isRevert = true,
        )
    }

    /**
     * If the cursor still sits right behind an automatic correction, returns how to put the typed word back and
     * tells the engine not to make that correction again. Otherwise returns null and the backspace proceeds.
     */
    fun takeRevert(content: EditorContent, keep: Boolean = false): Revert? {
        return guarded(null) { takeRevertUnguarded(content, keep) }
    }

    /**
     * @param keep True when the user asked for the typed word outright (from the strip) rather than backspacing:
     *  the word is then kept for good straight away.
     */
    private fun takeRevertUnguarded(content: EditorContent, keep: Boolean): Revert? {
        val r = revertible ?: return null
        revertible = null
        val selection = content.selection
        if (r.cursor < 0 || !selection.isValid || selection.isSelectionMode || selection.start != r.cursor) return null
        val before = content.textBeforeSelection
        val at = before.lastIndexOf(r.committed)
        if (at < 0) return null
        val tail = before.substring(at + r.committed.length)
        if (tail.isEmpty() || tail.length > MAX_REVERT_TAIL || tail.any { it.isLetterOrDigit() }) return null
        if (at > 0 && before[at - 1].isLetterOrDigit()) return null
        if (keep) engine?.restoreAndKeep(r.typed) else engine?.revertLast()
        scheduleSave()
        return Revert(deleteCount = before.length - at, replacement = r.typed + tail)
    }

    /** Called when the user taps a candidate in the suggestion strip, before it is committed. */
    fun onCandidatePicked(candidate: SuggestionCandidate, content: EditorContent) {
        guarded(Unit) { onCandidatePickedUnguarded(candidate, content) }
    }

    private fun onCandidatePickedUnguarded(candidate: SuggestionCandidate, content: EditorContent) {
        if (candidate is WordSuggestionCandidate && candidate.isRevert) return // handled by takeRevert
        revertible = null
        val e = configured()
        val word = content.composingText
        if (e != null && word.isNotEmpty() && isUsable() && !keyboardManager.activeState.isIncognitoMode) {
            val aligned = align(word)
            if (aligned.fullyTyped) {
                val textBefore = content.textBeforeSelection.dropLast(word.length)
                val picked = candidate.text.toString()
                e.commit(aligned.taps, aligned.layout, textBefore, word, picked)
                // Picking one's own text over a pending correction says: this is a word.
                if (candidate is WordSuggestionCandidate && candidate.isVerbatim) e.keepWord(word)
                scheduleSave()
            }
        } else {
            e?.flush()
        }
        resetTrace()
    }

    /** Removes a learned word (long press on its candidate). Returns true if there was something to remove. */
    fun forget(word: String): Boolean {
        val removed = engine?.forgetWord(word) == true
        if (removed) scheduleSave()
        return removed
    }

    // --- Spell checking ---

    /** Whether [word] is known, and if not, what it might have been. Null while the model is not loaded. */
    fun spell(word: String, textBefore: String, maxSuggestions: Int): Pair<Boolean, List<String>>? {
        return guarded(null) { spellUnguarded(word, textBefore, maxSuggestions) }
    }

    private fun spellUnguarded(word: String, textBefore: String, maxSuggestions: Int): Pair<Boolean, List<String>>? {
        ensureLoaded()
        val e = configured() ?: return null
        // No touch positions here: place every letter at the centre of its key, which makes the touch model act
        // as a measure of how close two letters are on the keyboard.
        val keyLayout = fallbackLayout
        val taps = word.map { char ->
            val index = keyLayout.indexOf(char.lowercaseChar())
            if (index >= 0) Tap(keyLayout.keys[index].centerX, keyLayout.keys[index].centerY, char) else Tap.literal(char)
        }
        val result = e.suggest(taps, keyLayout, textBefore, maxSuggestions, allowCorrection = true)
        if (result.typedIsKnown) return true to emptyList()
        val suggestions = buildList {
            result.autoCorrection?.let { add(it.text) }
            for (alt in result.alternatives) {
                if (alt.kind != org.florisboard.lib.spatial.Hypothesis.Kind.COMPLETION) add(alt.text)
            }
        }.take(maxSuggestions)
        return false to suggestions
    }

    // --- Learned data ---

    fun stats(): EngineStats? = engine?.stats()

    /**
     * The fitted touch distributions for the layout last typed on (or the most used one), for the settings
     * screen: the layout's rows of letters, and per key its sample count and parameters.
     */
    fun touchSnapshot(): TouchSnapshot? {
        val e = engine ?: return null
        val (id, keys) = e.touchSnapshot(lastLayout?.profileId) ?: return null
        return TouchSnapshot(id.substringBefore('/').split('|'), keys, e.recentTaps(id))
    }

    /**
     * What has been learned about one layout, for display.
     *
     * @property rows The layout's rows of letters, top to bottom.
     * @property keys Per key, how many taps were learned from and the fitted distribution.
     * @property recent Per key, its latest taps as x and y offsets from the key centre in key sizes, alternating.
     */
    class TouchSnapshot(
        val rows: List<String>,
        val keys: Map<Char, Pair<Float, TouchModel.KeyParams>>,
        val recent: Map<Char, FloatArray>,
    )

    fun resetLearned(words: Boolean, touch: Boolean) {
        engine?.reset(words, touch)
        saveNow()
    }

    /** Called when the keyboard is hidden: a good moment to write learned data to disk. */
    fun onFinishInput() {
        resetTrace()
        revertible = null
        _likelyKeys.value = null
        engine?.endSession()
        saveNow()
    }

    private fun scheduleSave() {
        if (!saveQueued.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(SAVE_DELAY_MS)
            saveQueued.set(false)
            save()
        }
    }

    private fun saveNow() {
        scope.launch(Dispatchers.IO) { save() }
    }

    @Synchronized
    private fun save() {
        val e = engine ?: return
        if (!e.needsSave) return
        try {
            // Serialise in memory first: the engine is locked while it writes, and typing must not wait on disk.
            val bytes = ByteArrayOutputStream().also { e.save(it) }.toByteArray()
            val target = userFile
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        } catch (ex: Exception) {
            flogError { "Could not save learned typing data: $ex" }
        }
    }

    companion object {
        private const val TAG = "SpatialAutocorrect"
        private const val MODEL_ASSET = "ime/spatial/en.fslm"
        private const val MAX_TRACE = 64
        private const val MIN_LETTER_KEYS = 20
        private const val MAX_LAYOUTS = 16
        private const val MAX_REVERT_TAIL = 3
        private const val SAVE_DELAY_MS = 20_000L
        private const val MAX_MAIN_THREAD_WAIT_MS = 40L
        private const val WARM_UP_ROUNDS = 6

        /** Characters a word may directly follow and still be an ordinary word: opening quotes, brackets, dashes. */
        private const val WORD_LEAD_INS = "([{\"“‘'-—–,.!?;:…*"
    }
}

/** How readily typed text is replaced. The thresholds are in nats; see [org.florisboard.lib.spatial.EngineConfig]. */
enum class AutocorrectLevel(val thresholdKnown: Float, val thresholdUnknown: Float) {
    CONSERVATIVE(5.5f, 2.5f),
    BALANCED(4.0f, 0.25f),
    AGGRESSIVE(3.0f, -0.5f);
}
