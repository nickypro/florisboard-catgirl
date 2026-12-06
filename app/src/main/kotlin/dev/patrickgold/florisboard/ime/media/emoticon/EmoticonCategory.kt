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

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import dev.patrickgold.florisboard.R

/**
 * The tabs of the emoticon page, in display order. [id] is the `## <id>` header in
 * `ime/media/emoticon/kaomoji.txt`; [RECENTLY_USED] has no section there and is filled from history.
 *
 * [color] is a pastel: it is used as is on dark keyboards and deepened on light ones (see
 * [dev.patrickgold.florisboard.ime.media.MediaPalette]).
 */
enum class EmoticonCategory(val id: String, @StringRes val labelRes: Int, val color: Color) {
    RECENTLY_USED("recent", R.string.emoticon__category__recent, Color(0xFFC3CAD9)),
    CATS("cats", R.string.emoticon__category__cats, Color(0xFFFFA463)),
    HAPPY("happy", R.string.emoticon__category__happy, Color(0xFFFFD45C)),
    UWU("uwu", R.string.emoticon__category__uwu, Color(0xFFFF9BD2)),
    LOVE("love", R.string.emoticon__category__love, Color(0xFFFF7A98)),
    SHY("shy", R.string.emoticon__category__shy, Color(0xFFD6A8FF)),
    HUGS("hugs", R.string.emoticon__category__hugs, Color(0xFF7EDDA8)),
    PARTY("party", R.string.emoticon__category__party, Color(0xFFA99BFF)),
    SPARKLE("sparkle", R.string.emoticon__category__sparkle, Color(0xFF7EE3F0)),
    SAD("sad", R.string.emoticon__category__sad, Color(0xFF82B4FF)),
    ANGRY("angry", R.string.emoticon__category__angry, Color(0xFFFF8466)),
    WOW("wow", R.string.emoticon__category__wow, Color(0xFFC6E86E)),
    SLEEPY("sleepy", R.string.emoticon__category__sleepy, Color(0xFF97A6E0)),
    ANIMALS("animals", R.string.emoticon__category__animals, Color(0xFFE0C47E)),
    MEMES("memes", R.string.emoticon__category__memes, Color(0xFFF2A3F0)),
    ASCII("ascii", R.string.emoticon__category__ascii, Color(0xFFB4C8D6));
}
