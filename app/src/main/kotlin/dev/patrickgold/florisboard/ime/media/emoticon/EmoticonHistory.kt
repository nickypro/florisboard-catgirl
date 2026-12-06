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

import dev.patrickgold.florisboard.app.FlorisPreferenceModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Recently used emoticons, newest first, stored as one newline-separated string pref. Follows the emoji
 * history switch: when emoji history is off, nothing is recorded or shown.
 */
object EmoticonHistory {
    const val MaxSize = 32

    private val guard = Mutex()

    fun decode(raw: String): List<String> = raw.split('\n').filter { it.isNotEmpty() }

    suspend fun markUsed(prefs: FlorisPreferenceModel, emoticon: String): Unit = guard.withLock {
        if (!prefs.emoji.historyEnabled.get() || emoticon.isEmpty() || '\n' in emoticon) return
        val updated = listOf(emoticon) + decode(prefs.emoji.emoticonHistory.get()).filter { it != emoticon }
        prefs.emoji.emoticonHistory.set(updated.take(MaxSize).joinToString("\n"))
    }

    suspend fun remove(prefs: FlorisPreferenceModel, emoticon: String): Unit = guard.withLock {
        val updated = decode(prefs.emoji.emoticonHistory.get()).filter { it != emoticon }
        prefs.emoji.emoticonHistory.set(updated.joinToString("\n"))
    }
}
