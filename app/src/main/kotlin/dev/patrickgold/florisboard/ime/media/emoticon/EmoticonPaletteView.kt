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

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.ime.input.LocalInputFeedbackController
import dev.patrickgold.florisboard.ime.keyboard.FlorisImeSizing
import dev.patrickgold.florisboard.ime.media.MediaPalette
import dev.patrickgold.florisboard.ime.media.emoji.Emoji
import dev.patrickgold.florisboard.ime.media.rememberMediaPalette
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyData
import dev.patrickgold.florisboard.keyboardManager
import dev.patrickgold.jetpref.datastore.model.observeAsState
import kotlinx.coroutines.launch
import org.florisboard.lib.android.AndroidKeyguardManager
import org.florisboard.lib.android.showShortToast
import org.florisboard.lib.android.systemService
import org.florisboard.lib.compose.florisScrollbar
import org.florisboard.lib.compose.stringRes
import kotlin.math.ceil

private val EmoticonMinCellWidth = 84.dp
private val EmoticonKeyHeight = 46.dp
private val EmoticonKeyPadding = 3.dp
private val EmoticonTextPadding = 7.dp
private val EmoticonKeyShape = RoundedCornerShape(14.dp)
private val EmoticonTextStyle = TextStyle(fontSize = 15.sp, textAlign = TextAlign.Center)
private val ChipShape = RoundedCornerShape(percent = 50)

/**
 * The emoticon page of the media panel: a row of colour-coded category chips over a pager of kaomoji,
 * one grid per category. Long kaomoji take two or more cells instead of being shrunk to nothing.
 */
@Composable
fun EmoticonPaletteView(modifier: Modifier = Modifier) {
    val prefs by FlorisPreferenceStore
    val context = LocalContext.current
    val keyboardManager by context.keyboardManager()
    val palette = rememberMediaPalette()
    val scope = rememberCoroutineScope()

    var data by remember { mutableStateOf(EmoticonData.Empty) }
    LaunchedEffect(Unit) {
        data = EmoticonData.get(context)
    }

    val historyEnabled by prefs.emoji.historyEnabled.observeAsState()
    val keyguardManager = remember { context.systemService(AndroidKeyguardManager::class) }
    val deviceLocked = keyguardManager.let { it.isDeviceLocked || it.isKeyguardLocked }

    val categories = remember(historyEnabled) {
        EmoticonCategory.entries.filter { historyEnabled || it != EmoticonCategory.RECENTLY_USED }
    }
    // The recent list is read again only when a page is entered, so tapping a recent emoticon does not
    // reshuffle the grid under the finger.
    var recentVersion by remember { mutableIntStateOf(0) }
    // A recent emoticon keeps the colour of the category it comes from.
    val sourceColors = remember(data) {
        buildMap {
            for ((category, emoticons) in data.byCategory) {
                for (emoticon in emoticons) putIfAbsent(emoticon, category.color)
            }
        }
    }
    val recent = remember(recentVersion, historyEnabled) {
        if (historyEnabled) EmoticonHistory.decode(prefs.emoji.emoticonHistory.get()) else emptyList()
    }

    val onInput: (String) -> Unit = { emoticon ->
        keyboardManager.inputEventDispatcher.sendDownUp(Emoji(emoticon, "", emptyList()))
        scope.launch { EmoticonHistory.markUsed(prefs, emoticon) }
    }

    key(categories) {
        val pagerState = rememberPagerState(
            initialPage = if (categories.first() == EmoticonCategory.RECENTLY_USED && recent.isEmpty()) 1 else 0,
            pageCount = { categories.size },
        )
        val chipListState = rememberLazyListState()
        val currentCategory = categories[pagerState.currentPage.coerceIn(0, categories.lastIndex)]

        LaunchedEffect(pagerState.currentPage) {
            recentVersion++
            chipListState.animateScrollToItem((pagerState.currentPage - 1).coerceAtLeast(0))
        }

        Column(modifier = modifier) {
            LazyRow(
                state = chipListState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(FlorisImeSizing.smartbarHeight),
                contentPadding = PaddingValues(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(categories, key = { _, category -> category.id }) { index, category ->
                    EmoticonChip(
                        label = stringRes(category.labelRes),
                        pastel = category.color,
                        selected = category == currentCategory,
                        palette = palette,
                        onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                    )
                }
            }

            HorizontalPager(pagerState, beyondViewportPageCount = 1) { page ->
                val category = categories[page]
                when {
                    category == EmoticonCategory.RECENTLY_USED && deviceLocked -> PageMessage(
                        palette = palette,
                        text = stringRes(R.string.emoticon__history__phone_locked_message),
                    )
                    category == EmoticonCategory.RECENTLY_USED && recent.isEmpty() -> PageMessage(
                        palette = palette,
                        text = stringRes(R.string.emoticon__history__empty_message),
                        tip = stringRes(R.string.emoticon__history__usage_tip),
                    )
                    category == EmoticonCategory.RECENTLY_USED -> EmoticonGrid(
                        emoticons = recent,
                        colorOf = { sourceColors[it] ?: category.color },
                        palette = palette,
                        onInput = onInput,
                        onLongPress = { emoticon ->
                            scope.launch {
                                EmoticonHistory.remove(prefs, emoticon)
                                recentVersion++
                                context.showShortToast(
                                    R.string.emoticon__history__removal_success_message,
                                    "emoticon" to emoticon,
                                )
                            }
                        },
                    )
                    else -> EmoticonGrid(
                        emoticons = data.byCategory[category].orEmpty(),
                        colorOf = { category.color },
                        palette = palette,
                        onInput = onInput,
                        onLongPress = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmoticonChip(
    label: String,
    pastel: Color,
    selected: Boolean,
    palette: MediaPalette,
    onClick: () -> Unit,
) {
    val inputFeedbackController = LocalInputFeedbackController.current
    val currentOnClick by rememberUpdatedState(onClick)
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(ChipShape)
            .background(
                if (selected) palette.selectedFill(pastel) else palette.accent(pastel).copy(alpha = 0.13f),
            )
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = { inputFeedbackController.keyPress(TextKeyData.UNSPECIFIED) },
                    onTap = { currentOnClick() },
                )
            }
            .padding(horizontal = 13.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = if (selected) palette.onSelectedFill() else palette.accent(pastel),
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun EmoticonGrid(
    emoticons: List<String>,
    colorOf: (String) -> Color,
    palette: MediaPalette,
    onInput: (String) -> Unit,
    onLongPress: ((String) -> Unit)?,
) {
    val lazyGridState = rememberLazyGridState()
    val textMeasurer = rememberTextMeasurer(cacheSize = 0)
    val density = LocalDensity.current

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val columns = (maxWidth / EmoticonMinCellWidth).toInt().coerceAtLeast(2)
            val cellWidthPx = with(density) { maxWidth.toPx() } / columns
            val cells = remember(emoticons, columns, cellWidthPx) {
                val chromePx = with(density) { ((EmoticonKeyPadding + EmoticonTextPadding) * 2).toPx() }
                val sized = emoticons.map { emoticon ->
                    val textWidth = textMeasurer.measure(
                        text = emoticon,
                        style = EmoticonTextStyle,
                        maxLines = 1,
                        softWrap = false,
                    ).size.width
                    EmoticonCell(emoticon, ceil((textWidth + chromePx) / cellWidthPx).toInt().coerceIn(1, columns))
                }
                packRows(sized, columns)
            }
            LazyVerticalGrid(
                modifier = Modifier
                    .fillMaxSize()
                    .florisScrollbar(lazyGridState),
                columns = GridCells.Fixed(columns),
                state = lazyGridState,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            ) {
                items(
                    items = cells,
                    key = { cell -> cell.emoticon },
                    span = { cell -> GridItemSpan(cell.span.coerceAtMost(maxLineSpan)) },
                ) { cell ->
                    EmoticonKey(
                        emoticon = cell.emoticon,
                        pastel = colorOf(cell.emoticon),
                        palette = palette,
                        onTap = onInput,
                        onLongPress = onLongPress,
                    )
                }
            }
        }
    }
}

private data class EmoticonCell(val emoticon: String, val span: Int)

/**
 * Orders cells so that wide ones do not leave holes at the end of a row: when the next cell does not fit in
 * what is left of the row, the first later one that does is moved up. Otherwise the order is kept.
 */
private fun packRows(cells: List<EmoticonCell>, columns: Int): List<EmoticonCell> {
    val pending = cells.toMutableList()
    val packed = ArrayList<EmoticonCell>(cells.size)
    var free = columns
    while (pending.isNotEmpty()) {
        val next = pending.indexOfFirst { it.span <= free }
        if (next == -1) {
            free = columns
            continue
        }
        val cell = pending.removeAt(next)
        packed.add(cell)
        free -= cell.span
        if (free == 0) free = columns
    }
    return packed
}

@Composable
private fun EmoticonKey(
    emoticon: String,
    pastel: Color,
    palette: MediaPalette,
    onTap: (String) -> Unit,
    onLongPress: ((String) -> Unit)?,
) {
    val inputFeedbackController = LocalInputFeedbackController.current
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .padding(EmoticonKeyPadding)
            .fillMaxWidth()
            .height(EmoticonKeyHeight)
            .clip(EmoticonKeyShape)
            .background(palette.keyFill(pastel, pressed))
            .pointerInput(emoticon) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        inputFeedbackController.keyPress(TextKeyData.UNSPECIFIED)
                        tryAwaitRelease()
                        pressed = false
                    },
                    onTap = { currentOnTap(emoticon) },
                    onLongPress = {
                        currentOnLongPress?.let { action ->
                            inputFeedbackController.keyLongPress(TextKeyData.UNSPECIFIED)
                            action(emoticon)
                        }
                    },
                )
            }
            .padding(horizontal = EmoticonTextPadding),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = emoticon,
            style = EmoticonTextStyle.copy(color = palette.keyText(pastel)),
            maxLines = 1,
            softWrap = false,
            autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 15.sp, stepSize = 0.5.sp),
        )
    }
}

@Composable
private fun PageMessage(palette: MediaPalette, text: String, tip: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(all = 12.dp),
    ) {
        BasicText(text = text, style = TextStyle(color = palette.foreground, fontSize = 15.sp))
        if (tip != null) {
            BasicText(
                modifier = Modifier.padding(top = 8.dp),
                text = tip,
                style = TextStyle(
                    color = palette.foreground.copy(alpha = 0.75f),
                    fontSize = 14.sp,
                    fontStyle = FontStyle.Italic,
                ),
            )
        }
    }
}
