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

package dev.patrickgold.florisboard.ime.media

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import dev.patrickgold.florisboard.ime.theme.FlorisImeUi
import org.florisboard.lib.snygg.ui.rememberSnyggThemeQuery

/** The Catgirl Edition orange, for the media panel's own accents. */
val CatgirlOrange = Color(0xFFFFA463)

/** Ink for text drawn on top of a pastel fill. */
private val PastelInk = Color(0xFF2A1A22)

/**
 * Colours for the media panel, worked out from the active theme. Accents are given as pastels; on a dark
 * keyboard they are used as they are, on a light one they are deepened so they still stand out.
 */
@Immutable
class MediaPalette(val isDark: Boolean, val foreground: Color) {
    /** The accent as it should appear for icons, labels and indicators on the keyboard background. */
    fun accent(pastel: Color): Color = if (isDark) pastel else deepen(pastel)

    /** Fill for a selected pill or chip. */
    fun selectedFill(pastel: Color): Color = if (isDark) pastel else deepen(pastel)

    /** Text and icons on top of [selectedFill]. */
    fun onSelectedFill(): Color = if (isDark) PastelInk else Color.White

    /** Soft background for a key of this accent. */
    fun keyFill(pastel: Color, pressed: Boolean): Color = when {
        isDark -> pastel.copy(alpha = if (pressed) 0.42f else 0.21f)
        else -> pastel.copy(alpha = if (pressed) 0.75f else 0.40f)
    }

    /** Text on [keyFill]: the theme's own foreground, nudged toward the accent. */
    fun keyText(pastel: Color): Color = lerp(foreground, accent(pastel), if (isDark) 0.30f else 0.22f)

    private fun deepen(pastel: Color): Color {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(pastel.toArgb(), hsl)
        if (hsl[1] >= 0.3f) hsl[1] = maxOf(hsl[1], 0.75f)
        hsl[2] = 0.42f
        return Color(ColorUtils.HSLToColor(hsl))
    }
}

/** Reads whether the keyboard is light or dark from the foreground the theme gives emoji keys. */
@Composable
fun rememberMediaPalette(): MediaPalette {
    val keyForeground = rememberSnyggThemeQuery(FlorisImeUi.MediaEmojiKey.elementName).foreground()
    val mediaForeground = rememberSnyggThemeQuery(FlorisImeUi.Media.elementName).foreground()
    val systemDark = isSystemInDarkTheme()
    return remember(keyForeground, mediaForeground, systemDark) {
        val fg = when {
            keyForeground.isSpecified -> keyForeground
            mediaForeground.isSpecified -> mediaForeground
            systemDark -> Color(0xFFDCDCDC)
            else -> Color(0xFF121212)
        }
        MediaPalette(isDark = fg.luminance() > 0.5f, foreground = fg)
    }
}
