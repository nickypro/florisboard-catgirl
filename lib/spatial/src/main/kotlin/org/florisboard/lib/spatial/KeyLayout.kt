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

/**
 * One character key of the on-screen keyboard, in the keyboard's own pixel coordinates.
 *
 * @property char The lowercase character this key types.
 */
class KeyGeom(
    val char: Char,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/**
 * The geometry the decoder needs to know about a keyboard: where each letter key is, and where the space bar is.
 *
 * Distances are measured in key units ([unitW] wide, [unitH] tall) so that touch statistics learned on one screen
 * size carry over to another.
 */
class KeyLayout(
    keys: List<KeyGeom>,
    val spaceLeft: Float,
    val spaceTop: Float,
    val spaceRight: Float,
    val spaceBottom: Float,
    /** Identifies the arrangement (not the pixel size), used to keep touch statistics per layout. */
    val profileId: String,
) {
    val keys: Array<KeyGeom> = keys.toTypedArray()
    val unitW: Float
    val unitH: Float
    val hasSpace: Boolean get() = spaceRight > spaceLeft

    private val indexByChar = HashMap<Char, Int>()

    init {
        require(keys.isNotEmpty()) { "A key layout needs at least one key" }
        val widths = keys.map { it.right - it.left }.sorted()
        val heights = keys.map { it.bottom - it.top }.sorted()
        unitW = widths[widths.size / 2].coerceAtLeast(1f)
        unitH = heights[heights.size / 2].coerceAtLeast(1f)
        for ((i, key) in this.keys.withIndex()) {
            indexByChar[key.char] = i
        }
    }

    /** Index of the key typing [char], or -1 if the layout has no such key. */
    fun indexOf(char: Char): Int = indexByChar[char] ?: -1

    companion object {
        /**
         * A plain QWERTY arrangement, used by tests and the simulator. Mirrors the proportions of a phone keyboard:
         * ten keys across, a second row inset by half a key and a third row inset by one and a half.
         */
        fun qwerty(width: Float = 1080f, rowHeight: Float = 150f): KeyLayout {
            val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val insets = floatArrayOf(0f, 0.5f, 1.5f)
            val unit = width / 10f
            val keys = ArrayList<KeyGeom>()
            for ((r, row) in rows.withIndex()) {
                for ((c, char) in row.withIndex()) {
                    val left = (insets[r] + c) * unit
                    keys.add(KeyGeom(char, left, r * rowHeight, left + unit, (r + 1) * rowHeight))
                }
            }
            return KeyLayout(
                keys = keys,
                spaceLeft = 2.5f * unit,
                spaceTop = 3 * rowHeight,
                spaceRight = 7.5f * unit,
                spaceBottom = 4 * rowHeight,
                profileId = "qwertyuiop|asdfghjkl|zxcvbnm",
            )
        }
    }
}

/**
 * A single key press as the decoder sees it.
 *
 * @property x Touch position in keyboard pixels.
 * @property y Touch position in keyboard pixels.
 * @property char The character that was actually typed, as it appears in the editor.
 * @property hasPosition False for characters with no usable touch position (typed from a popup, pasted, or already
 *  in the editor before this word was touched). Such a tap matches only its own character.
 */
class Tap(
    val x: Float,
    val y: Float,
    val char: Char,
    val hasPosition: Boolean = true,
) {
    /** The lowercase, accent-free character used to match this tap against dictionary words. */
    val baseChar: Char = foldChar(char)
    val isUpper: Boolean get() = char.isUpperCase()

    companion object {
        /** A tap for a character with no touch position. */
        fun literal(char: Char) = Tap(Float.NaN, Float.NaN, char, hasPosition = false)
    }
}

/** Folds a character to the form dictionary keys use: lowercase, common Latin accents removed. */
fun foldChar(char: Char): Char {
    val c = char.lowercaseChar()
    if (c < '\u0080') return c
    return when (c) {
        'à', 'á', 'â', 'ã', 'ä', 'å', 'ā' -> 'a'
        'ç', 'ć', 'č' -> 'c'
        'è', 'é', 'ê', 'ë', 'ē', 'ė', 'ę' -> 'e'
        'ì', 'í', 'î', 'ï', 'ī' -> 'i'
        'ñ', 'ń' -> 'n'
        'ò', 'ó', 'ô', 'õ', 'ö', 'ō', 'ø' -> 'o'
        'ù', 'ú', 'û', 'ü', 'ū' -> 'u'
        'ý', 'ÿ' -> 'y'
        'š', 'ś' -> 's'
        'ž', 'ź', 'ż' -> 'z'
        '’', '‘' -> '\''
        else -> c
    }
}

/** Folds a whole word with [foldChar]. */
fun foldWord(word: CharSequence): String {
    val sb = StringBuilder(word.length)
    for (c in word) sb.append(foldChar(c))
    return sb.toString()
}
