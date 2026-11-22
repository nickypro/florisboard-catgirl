/*
 * Copyright (C) 2021-2025 The FlorisBoard Contributors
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

package dev.patrickgold.florisboard.app.settings.typing

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.LocalNavController
import dev.patrickgold.florisboard.app.Routes
import dev.patrickgold.florisboard.app.enumDisplayEntriesOf
import dev.patrickgold.florisboard.ime.keyboard.IncognitoMode
import dev.patrickgold.florisboard.ime.nlp.SpellingLanguageMode
import dev.patrickgold.florisboard.ime.nlp.spatial.AutocorrectLevel
import dev.patrickgold.florisboard.lib.compose.FlorisHyperlinkText
import dev.patrickgold.florisboard.lib.compose.FlorisScreen
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.jetpref.datastore.model.observeAsState
import dev.patrickgold.jetpref.datastore.ui.ExperimentalJetPrefDatastoreUi
import dev.patrickgold.jetpref.datastore.ui.ListPreference
import dev.patrickgold.jetpref.datastore.ui.Preference
import dev.patrickgold.jetpref.datastore.ui.PreferenceGroup
import dev.patrickgold.jetpref.datastore.ui.SwitchPreference
import dev.patrickgold.jetpref.material.ui.JetPrefAlertDialog
import org.florisboard.lib.android.AndroidVersion
import org.florisboard.lib.compose.stringRes
import org.florisboard.lib.spatial.TouchModel

@OptIn(ExperimentalJetPrefDatastoreUi::class)
@Composable
fun TypingScreen() = FlorisScreen {
    title = stringRes(R.string.settings__typing__title)
    previewFieldVisible = true

    val navController = LocalNavController.current
    val nlpManager by LocalContext.current.nlpManager()
    var showResetLearned by remember { mutableStateOf(false) }
    var learnedVersion by remember { mutableIntStateOf(0) }

    content {
        PreferenceGroup(title = stringRes(R.string.pref__suggestion__title)) {
            SwitchPreference(
                prefs.suggestion.enabled,
                title = stringRes(R.string.pref__suggestion__enabled__label),
                summary = stringRes(R.string.pref__suggestion__enabled__summary),
            )
            SwitchPreference(
                prefs.suggestion.blockPossiblyOffensive,
                title = stringRes(R.string.pref__suggestion__block_possibly_offensive__label),
                summary = stringRes(R.string.pref__suggestion__block_possibly_offensive__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true },
            )
            SwitchPreference(
                prefs.suggestion.api30InlineSuggestionsEnabled,
                title = stringRes(R.string.pref__suggestion__api30_inline_suggestions_enabled__label),
                summary = stringRes(R.string.pref__suggestion__api30_inline_suggestions_enabled__summary),
                visibleIf = { AndroidVersion.ATLEAST_API30_R },
            )
            ListPreference(
                prefs.suggestion.incognitoMode,
                icon = ImageVector.vectorResource(id = R.drawable.ic_incognito),
                title = stringRes(R.string.pref__suggestion__incognito_mode__label),
                entries = enumDisplayEntriesOf(IncognitoMode::class),
            )
        }

        PreferenceGroup(title = stringRes(R.string.pref__spatial__title)) {
            SwitchPreference(
                prefs.spatial.autoCorrect,
                title = stringRes(R.string.pref__spatial__auto_correct__label),
                summary = stringRes(R.string.pref__spatial__auto_correct__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true },
            )
            ListPreference(
                prefs.spatial.aggressiveness,
                title = stringRes(R.string.pref__spatial__aggressiveness__label),
                entries = enumDisplayEntriesOf(AutocorrectLevel::class),
                enabledIf = { prefs.suggestion.enabled isEqualTo true && prefs.spatial.autoCorrect isEqualTo true },
            )
            SwitchPreference(
                prefs.spatial.fixCapitalization,
                title = stringRes(R.string.pref__spatial__fix_capitalization__label),
                summary = stringRes(R.string.pref__spatial__fix_capitalization__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true && prefs.spatial.autoCorrect isEqualTo true },
            )
            SwitchPreference(
                prefs.spatial.nextWordPrediction,
                title = stringRes(R.string.pref__spatial__next_word_prediction__label),
                summary = stringRes(R.string.pref__spatial__next_word_prediction__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true },
            )
            SwitchPreference(
                prefs.spatial.adaptiveTargets,
                title = stringRes(R.string.pref__spatial__adaptive_targets__label),
                summary = stringRes(R.string.pref__spatial__adaptive_targets__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true },
            )
            SwitchPreference(
                prefs.spatial.showLikelyKeys,
                title = stringRes(R.string.pref__spatial__show_likely_keys__label),
                summary = stringRes(R.string.pref__spatial__show_likely_keys__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true && prefs.spatial.adaptiveTargets isEqualTo true },
            )
            SwitchPreference(
                prefs.spatial.learnTouch,
                title = stringRes(R.string.pref__spatial__learn_touch__label),
                summary = stringRes(R.string.pref__spatial__learn_touch__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true },
            )
            SwitchPreference(
                prefs.spatial.learnWords,
                title = stringRes(R.string.pref__spatial__learn_words__label),
                summary = stringRes(R.string.pref__spatial__learn_words__summary),
                enabledIf = { prefs.suggestion.enabled isEqualTo true },
            )
            val learned = remember(learnedVersion) { nlpManager.spatial.stats() }
            Preference(
                title = stringRes(R.string.pref__spatial__learned_data__label),
                summary = if (learned == null) {
                    stringRes(R.string.pref__spatial__learned_data__loading)
                } else {
                    stringRes(
                        R.string.pref__spatial__learned_data__summary,
                        "words" to learned.learnedWords,
                        "taps" to learned.tapsLearned.toInt(),
                    )
                },
                onClick = { showResetLearned = true },
            )
        }

        if (showResetLearned) {
            JetPrefAlertDialog(
                title = stringRes(R.string.pref__spatial__learned_data__label),
                confirmLabel = stringRes(R.string.action__ok),
                onConfirm = { showResetLearned = false },
                onDismiss = { showResetLearned = false },
                neutralLabel = stringRes(R.string.action__delete),
                onNeutral = {
                    nlpManager.spatial.resetLearned(words = true, touch = true)
                    learnedVersion++
                    showResetLearned = false
                },
            ) {
                Column {
                    val snapshot = remember(learnedVersion) { nlpManager.spatial.touchSnapshot() }
                    if (snapshot != null && snapshot.keys.isNotEmpty()) {
                        TouchMap(rows = snapshot.rows, keys = snapshot.keys, recent = snapshot.recent)
                        Text(
                            modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
                            text = stringRes(R.string.pref__spatial__learned_data__map_caption),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(stringRes(R.string.pref__spatial__learned_data__reset_message))
                }
            }
        }

        PreferenceGroup(title = stringRes(R.string.pref__correction__title)) {
            SwitchPreference(
                prefs.correction.autoCapitalization,
                title = stringRes(R.string.pref__correction__auto_capitalization__label),
                summary = stringRes(R.string.pref__correction__auto_capitalization__summary),
            )
            val isAutoSpacePunctuationEnabled by prefs.correction.autoSpacePunctuation.observeAsState()
            SwitchPreference(
                prefs.correction.autoSpacePunctuation,
                icon = Icons.Default.SpaceBar,
                title = stringRes(R.string.pref__correction__auto_space_punctuation__label),
                summary = stringRes(R.string.pref__correction__auto_space_punctuation__summary),
            )
            if (isAutoSpacePunctuationEnabled) {
                Card(modifier = Modifier.padding(8.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Text(
                            text = """
                                Auto-space after punctuation is an experimental feature which may break or behave
                                unexpectedly. If you want, please give feedback about it in below linked feedback
                                thread. This helps a lot in improving this feature. Thanks!
                            """.trimIndent().replace('\n', ' '),
                        )
                        FlorisHyperlinkText(
                            text = "Feedback thread (GitHub)",
                            url = "https://github.com/florisboard/florisboard/discussions/1935",
                        )
                    }
                }
            }
            SwitchPreference(
                prefs.correction.rememberCapsLockState,
                title = stringRes(R.string.pref__correction__remember_caps_lock_state__label),
                summary = stringRes(R.string.pref__correction__remember_caps_lock_state__summary),
            )
            SwitchPreference(
                prefs.correction.doubleSpacePeriod,
                title = stringRes(R.string.pref__correction__double_space_period__label),
                summary = stringRes(R.string.pref__correction__double_space_period__summary),
            )
        }

        PreferenceGroup(title = stringRes(R.string.pref__spelling__title)) {
            val florisSpellCheckerEnabled = remember { mutableStateOf(false) }
            SpellCheckerServiceSelector(florisSpellCheckerEnabled)
            ListPreference(
                prefs.spelling.languageMode,
                icon = Icons.Default.Language,
                title = stringRes(R.string.pref__spelling__language_mode__label),
                entries = enumDisplayEntriesOf(SpellingLanguageMode::class),
                enabledIf = { florisSpellCheckerEnabled.value },
            )
            SwitchPreference(
                prefs.spelling.useContacts,
                icon = Icons.Default.Contacts,
                title = stringRes(R.string.pref__spelling__use_contacts__label),
                summary = stringRes(R.string.pref__spelling__use_contacts__summary),
                enabledIf = { florisSpellCheckerEnabled.value },
                visibleIf = { false }, // For now
            )
            SwitchPreference(
                prefs.spelling.useUdmEntries,
                icon = Icons.AutoMirrored.Filled.LibraryBooks,
                title = stringRes(R.string.pref__spelling__use_udm_entries__label),
                summary = stringRes(R.string.pref__spelling__use_udm_entries__summary),
                enabledIf = { florisSpellCheckerEnabled.value },
                visibleIf = { false }, // For now
            )
        }

        PreferenceGroup(title = stringRes(R.string.settings__dictionary__title)) {
            Preference(
                icon = Icons.AutoMirrored.Filled.LibraryBooks,
                title = stringRes(R.string.settings__dictionary__title),
                onClick = { navController.navigate(Routes.Settings.Dictionary) },
            )
        }
    }
}

/**
 * Draws the letter keys of a layout and, on each key the keyboard has learned from, an ellipse showing where the
 * user's taps tend to land (its centre) and how scattered they are (its size, one standard deviation).
 */
@Composable
private fun TouchMap(
    rows: List<String>,
    keys: Map<Char, Pair<Float, TouchModel.KeyParams>>,
    recent: Map<Char, FloatArray>,
) {
    val outline = MaterialTheme.colorScheme.outlineVariant
    val accent = MaterialTheme.colorScheme.primary
    val columns = rows.maxOf { it.length }.coerceAtLeast(1)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(columns / (rows.size * 1.35f)),
    ) {
        val keyWidth = size.width / columns
        val keyHeight = size.height / rows.size
        for ((r, row) in rows.withIndex()) {
            val inset = (columns - row.length) * keyWidth / 2f
            for ((c, char) in row.withIndex()) {
                val left = inset + c * keyWidth
                val top = r * keyHeight
                drawRoundRect(
                    color = outline,
                    topLeft = Offset(left + 2f, top + 2f),
                    size = Size(keyWidth - 4f, keyHeight - 4f),
                    cornerRadius = CornerRadius(6f, 6f),
                    style = Stroke(width = 1.5f),
                )
                val (samples, params) = keys[char] ?: continue
                val cx = left + keyWidth * (0.5f + params.meanX)
                val cy = top + keyHeight * (0.5f + params.meanY)
                // Keys with only a few taps are drawn fainter: their fit still leans on the average.
                val alpha = (0.08f + samples / 400f).coerceAtMost(0.28f)
                drawOval(
                    color = accent.copy(alpha = alpha),
                    topLeft = Offset(cx - params.sdX * keyWidth, cy - params.sdY * keyHeight),
                    size = Size(2f * params.sdX * keyWidth, 2f * params.sdY * keyHeight),
                )
            }
        }
        // The latest taps themselves, on top of everything: a tap may well lie on a neighbouring key.
        for ((r, row) in rows.withIndex()) {
            val inset = (columns - row.length) * keyWidth / 2f
            for ((c, char) in row.withIndex()) {
                val taps = recent[char] ?: continue
                val centerX = inset + (c + 0.5f) * keyWidth
                val centerY = (r + 0.5f) * keyHeight
                for (i in 0 until taps.size / 2) {
                    drawCircle(
                        color = accent.copy(alpha = 0.75f),
                        radius = 2.5f.dp.toPx() / 2f + 1f,
                        center = Offset(centerX + taps[2 * i] * keyWidth, centerY + taps[2 * i + 1] * keyHeight),
                    )
                }
            }
        }
    }
}

