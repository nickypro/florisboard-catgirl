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

package dev.patrickgold.florisboard.ime.media.emoticon

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import dev.patrickgold.florisboard.lib.devtools.flogDebug
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.florisboard.lib.android.bufferedReader

const val EmoticonAssetPath = "ime/media/emoticon/kaomoji.txt"

/** The emoticons of each category, as read from [EmoticonAssetPath], minus any the device cannot draw. */
class EmoticonData(val byCategory: Map<EmoticonCategory, List<String>>) {
    companion object {
        val Empty = EmoticonData(emptyMap())

        @Volatile
        private var cached: EmoticonData? = null

        suspend fun get(context: Context): EmoticonData {
            cached?.let { return it }
            return withContext(Dispatchers.IO) {
                val data = runCatching { load(context.applicationContext) }.getOrElse { Empty }
                cached = data
                data
            }
        }

        private fun load(context: Context): EmoticonData {
            val paint = Paint().apply { typeface = Typeface.DEFAULT }
            val byCategory = mutableMapOf<EmoticonCategory, MutableList<String>>()
            var current: EmoticonCategory? = null
            var dropped = 0
            context.assets.bufferedReader(EmoticonAssetPath).useLines { lines ->
                for (raw in lines) {
                    val line = raw.trimEnd()
                    when {
                        line.isBlank() || line.startsWith("# ") || line == "#" -> continue
                        line.startsWith("## ") -> {
                            val id = line.removePrefix("## ").trim()
                            current = EmoticonCategory.entries.find { it.id == id }
                        }
                        else -> {
                            val category = current ?: continue
                            val list = byCategory.getOrPut(category) { mutableListOf() }
                            if (line in list) continue
                            if (canDraw(paint, line)) list.add(line) else dropped++
                        }
                    }
                }
            }
            flogDebug { "Loaded ${byCategory.values.sumOf { it.size }} emoticons, dropped $dropped without glyphs" }
            return EmoticonData(byCategory)
        }

        /**
         * Whether the font fallback chain has a glyph for every visible character of [text]. Combining marks,
         * format characters, variation selectors and spaces are skipped: they have no glyph of their own to check.
         */
        private fun canDraw(paint: Paint, text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) continue
                when (Character.getType(cp)) {
                    Character.NON_SPACING_MARK.toInt(),
                    Character.ENCLOSING_MARK.toInt(),
                    Character.COMBINING_SPACING_MARK.toInt(),
                    Character.FORMAT.toInt(),
                    Character.CONTROL.toInt() -> continue
                }
                if (cp in 0xFE00..0xFE0F) continue
                if (!paint.hasGlyph(String(Character.toChars(cp)))) return false
            }
            return true
        }
    }
}
