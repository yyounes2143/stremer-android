package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.ui.AspectRatioFrameLayout
import com.streamer.android.data.player.ActiveCodecInfo
import com.streamer.android.data.player.DecoderMode
import com.streamer.android.data.player.MediaChapter
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import com.streamer.android.ui.theme.subtitleFontFamilyForId
import java.util.Locale

/**
 * Modern frosted-glass circular icon button for Player top chrome & center transport.
 */
@Composable
fun GlassCircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    iconSize: Dp = 21.dp,
    tint: Color = Color.White,
    containerColor: Color = Color(0x7A0C101C),
    borderColor: Color = Color.White.copy(alpha = 0.16f)
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier.size(size)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/**
 * Dual-pass Cinema Subtitle Renderer:
 * Draws a clean rounded stroke outline behind the filled text so Arabic cursive ligatures remain
 * 100% connected and razor-sharp over bright scenes, with optional drop shadow & translucent box.
 */
@Composable
fun StyledSubtitleText(
    text: String,
    fontId: Int,
    fontSizeSp: Float,
    isBold: Boolean,
    textColor: Color,
    outlineWidth: Float,
    outlineColorIndex: Int,
    shadowBlur: Float,
    bgOpacity: Float,
    bgCornerRadiusDp: Float,
    isGhostPreview: Boolean = false,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val fontFamily = remember(fontId) { subtitleFontFamilyForId(fontId) }
    val outlineColor = remember(outlineColorIndex) { subtitleOutlineColorForIndex(outlineColorIndex) }
    val weight = if (isBold) FontWeight.Bold else FontWeight.Medium
    val lineHeightSp = (fontSizeSp * 1.34f).sp
    val cornerShape = RoundedCornerShape(bgCornerRadiusDp.dp)
    val effectiveBgAlpha = if (isGhostPreview) maxOf(0.45f, bgOpacity) else bgOpacity

    Box(
        modifier = modifier
            .clip(cornerShape)
            .then(
                if (effectiveBgAlpha > 0.01f) {
                    Modifier.background(Color.Black.copy(alpha = effectiveBgAlpha))
                } else {
                    Modifier
                }
            )
            .then(
                if (isGhostPreview) {
                    Modifier.border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f), cornerShape)
                } else {
                    Modifier
                }
            )
            .padding(
                horizontal = if (effectiveBgAlpha > 0.01f) 14.dp else 6.dp,
                vertical = if (effectiveBgAlpha > 0.01f) 6.dp else 2.dp
            ),
        contentAlignment = Alignment.Center
    ) {
        val strokePx = with(density) { (outlineWidth * 1.6f).dp.toPx() }
        if (outlineWidth > 0.1f) {
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = fontFamily,
                    fontSize = fontSizeSp.sp,
                    fontWeight = weight,
                    color = if (isGhostPreview) outlineColor.copy(alpha = 0.72f) else outlineColor,
                    textAlign = TextAlign.Center,
                    lineHeight = lineHeightSp,
                    drawStyle = Stroke(
                        width = strokePx,
                        join = StrokeJoin.Round
                    )
                )
            )
        }

        Text(
            text = text,
            style = TextStyle(
                fontFamily = fontFamily,
                fontSize = fontSizeSp.sp,
                fontWeight = weight,
                color = if (isGhostPreview) textColor.copy(alpha = 0.78f) else textColor,
                textAlign = TextAlign.Center,
                lineHeight = lineHeightSp,
                shadow = if (shadowBlur > 0.2f) {
                    Shadow(
                        color = Color.Black.copy(alpha = 0.92f),
                        offset = Offset(1.5f, 2f),
                        blurRadius = shadowBlur * 2.2f
                    )
                } else null
            )
        )
    }
}

fun subtitleOutlineColorForIndex(index: Int): Color = when (index) {
    1 -> Color(0xFF0A1432) // Deep Cinema Navy
    2 -> Color(0xFF232733) // Dark Charcoal
    else -> Color.Black
}

/**
 * Custom Precision Cinema Timeline SeekBar with visual Chapter Divider Notches,
 * buffered progress bar, and smooth scrubbing thumb.
 */
@Composable
fun ChapterSeekBar(
    positionMs: Long,
    bufferedPositionMs: Long,
    durationMs: Long,
    chapters: List<MediaChapter>,
    onScrubChange: (Long) -> Unit,
    onScrubFinish: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = MaterialTheme.colorScheme.primary
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }

    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestOnScrubChange by rememberUpdatedState(onScrubChange)
    val latestOnScrubFinish by rememberUpdatedState(onScrubFinish)

    val progressFraction = if (isDragging) {
        dragFraction
    } else if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val bufferedFraction = if (durationMs > 0L) {
        (bufferedPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    // Always force LTR for timeline progress & touch mapping even in Arabic RTL UI
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(42.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val dur = latestDurationMs
                        if (dur <= 0L || size.width <= 0) return@awaitEachGesture

                        down.consume()
                        isDragging = true
                        var frac = (down.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        dragFraction = frac
                        latestOnScrubChange((frac * dur).toLong())

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                change.consume()
                                val curDur = latestDurationMs.coerceAtLeast(dur)
                                frac = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                                dragFraction = frac
                                latestOnScrubChange((frac * curDur).toLong())
                            }
                        } finally {
                            val finalDur = latestDurationMs.coerceAtLeast(dur)
                            val finalTarget = (dragFraction * finalDur).toLong().coerceIn(0L, finalDur)
                            latestOnScrubFinish(finalTarget)
                            isDragging = false
                        }
                    }
                }
                .testTag("player_chapter_seekbar"),
            contentAlignment = Alignment.Center
        ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp)
        ) {
            val trackHeight = if (isDragging) 6.dp.toPx() else 4.5.dp.toPx()
            val centerY = size.height / 2f
            val topY = centerY - trackHeight / 2f
            val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

            // 1) Inactive Track
            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(0f, topY),
                size = Size(size.width, trackHeight),
                cornerRadius = corner
            )

            // 2) Buffered Track
            if (bufferedFraction > 0f) {
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.36f),
                    topLeft = Offset(0f, topY),
                    size = Size(size.width * bufferedFraction, trackHeight),
                    cornerRadius = corner
                )
            }

            // 3) Active Progress Track
            val activeWidth = (size.width * progressFraction).coerceIn(0f, size.width)
            if (activeWidth > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(0f, topY),
                    size = Size(activeWidth, trackHeight),
                    cornerRadius = corner
                )
            }

            // 4) Chapter Divider Markers along the timeline
            if (durationMs > 0L && chapters.size > 1) {
                val notchWidth = 2.dp.toPx()
                val notchHeight = trackHeight + 5.dp.toPx()
                chapters.forEach { ch ->
                    if (ch.startMs > 1_000L && ch.startMs < durationMs - 1_000L) {
                        val frac = (ch.startMs.toFloat() / durationMs.toFloat()).coerceIn(0.01f, 0.99f)
                        val x = size.width * frac
                        val notchColor = if (ch.isSkippableIntro) {
                            GoldRating.copy(alpha = 0.95f)
                        } else {
                            Color.White.copy(alpha = 0.85f)
                        }
                        drawRoundRect(
                            color = Color.Black.copy(alpha = 0.7f),
                            topLeft = Offset(x - notchWidth * 0.9f, centerY - notchHeight / 2f),
                            size = Size(notchWidth * 1.8f, notchHeight),
                            cornerRadius = CornerRadius(2f, 2f)
                        )
                        drawRoundRect(
                            color = notchColor,
                            topLeft = Offset(x - notchWidth / 2f, centerY - notchHeight / 2f),
                            size = Size(notchWidth, notchHeight),
                            cornerRadius = CornerRadius(2f, 2f)
                        )
                    }
                }
            }

            // 5) Glowing Thumb Halo + Solid Thumb
            val thumbRadius = if (isDragging) 9.dp.toPx() else 6.8.dp.toPx()
            val thumbX = activeWidth.coerceIn(thumbRadius, (size.width - thumbRadius).coerceAtLeast(thumbRadius))
            drawCircle(
                color = activeColor.copy(alpha = if (isDragging) 0.35f else 0.22f),
                radius = thumbRadius * 1.75f,
                center = Offset(thumbX, centerY)
            )
            drawCircle(
                color = Color.White,
                radius = thumbRadius,
                center = Offset(thumbX, centerY)
            )
            drawCircle(
                color = activeColor,
                radius = thumbRadius * 0.58f,
                center = Offset(thumbX, centerY)
            )
        }
        }
    }
}

/**
 * MPV / Next-Player inspired Hardware & Software Decoder Mode Sheet.
 * Matches the user's attached screenshot with 4 clean radio cards (Auto, SW, HW, +HW),
 * pill tags (AutoCopy, SW, HW, +HW), technical subtitles, and live codec info header.
 */
@Composable
fun PlayerDecoderModalSheet(
    selectedMode: DecoderMode,
    activeCodecInfo: ActiveCodecInfo,
    onSelectMode: (DecoderMode) -> Unit,
    onDismiss: () -> Unit
) {
    val isArabic = LocalAppStrings.current.isArabic

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.58f))
                .clickable(onClick = onDismiss)
                .safeDrawingPadding(),
            contentAlignment = Alignment.BottomCenter
        ) {
            val isLandscape = maxWidth > maxHeight
            val sheetMaxWidth = if (isLandscape) 620.dp else maxWidth

            Surface(
                color = Color(0xFF161923),
                shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)),
                modifier = Modifier
                    .widthIn(max = sheetMaxWidth)
                    .fillMaxWidth()
                    .clickable(enabled = false) {}
                    .testTag("player_decoder_sheet")
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Centered top drag pill handle (just like screenshot)
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(38.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.35f))
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isArabic) "وضع فك الترميز (Decoder)" else "Hardware / Software Decoder",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color.White
                            )
                            if (activeCodecInfo.summaryLine.isNotBlank()) {
                                Text(
                                    text = activeCodecInfo.summaryLine,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = CyanAccent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = if (isArabic) "إغلاق" else "Close",
                                tint = Color.White.copy(alpha = 0.78f)
                            )
                        }
                    }

                    DecoderMode.entries.forEach { mode ->
                        val isSelected = mode == selectedMode
                        val accentColor = Color(0xFF8FB4FF)
                        val cardBg = if (isSelected) Color(0xFF20283B) else Color(0xFF1D212E)
                        val cardBorder = if (isSelected) accentColor.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.06f)

                        Surface(
                            onClick = { onSelectMode(mode) },
                            color = cardBg,
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(if (isSelected) 1.4.dp else 1.dp, cardBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("decoder_option_${mode.id.lowercase()}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { onSelectMode(mode) },
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = accentColor,
                                        unselectedColor = Color.White.copy(alpha = 0.6f)
                                    ),
                                    modifier = Modifier.size(22.dp)
                                )

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = mode.titleEn,
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                            color = if (isSelected) accentColor else Color.White
                                        )
                                        Text(
                                            text = mode.techSubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Color.White.copy(alpha = 0.58f)
                                        )
                                    }
                                    Text(
                                        text = if (isArabic) mode.descAr else mode.descEn,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.72f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                // Tech pill badge matching screenshot (AutoCopy, SW, HW, +HW)
                                Surface(
                                    color = if (isSelected) accentColor.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(
                                        0.75.dp,
                                        if (isSelected) accentColor.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.12f)
                                    )
                                ) {
                                    Text(
                                        text = mode.badgeTag,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = if (isSelected) accentColor else Color.White.copy(alpha = 0.85f),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                }
            }
        }
    }
}

/**
 * Chapters List & Quick Jump Modal Sheet.
 */
@Composable
fun PlayerChaptersModalSheet(
    chapters: List<MediaChapter>,
    currentPositionMs: Long,
    durationMs: Long,
    onJumpToChapter: (MediaChapter) -> Unit,
    onDismiss: () -> Unit
) {
    val isArabic = LocalAppStrings.current.isArabic
    val activeIdx = remember(chapters, currentPositionMs) {
        chapters.indexOfLast { currentPositionMs >= it.startMs }.coerceAtLeast(0)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.58f))
                .clickable(onClick = onDismiss)
                .safeDrawingPadding(),
            contentAlignment = Alignment.BottomCenter
        ) {
            val isLandscape = maxWidth > maxHeight
            val sheetMaxWidth = if (isLandscape) 600.dp else maxWidth

            Surface(
                color = Color(0xFF141824),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier
                    .widthIn(max = sheetMaxWidth)
                    .fillMaxWidth()
                    .fillMaxHeight(if (isLandscape) 0.86f else 0.68f)
                    .clickable(enabled = false) {}
                    .testTag("player_chapters_sheet")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(38.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.35f))
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Bookmarks,
                                contentDescription = null,
                                tint = CyanAccent,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = if (isArabic) "فصول الفيديو (${chapters.size})" else "Chapters (${chapters.size})",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color.White
                            )
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                        }
                    }

                    // Quick Chapter Jump Strip: Prev / Restart Current / Next
                    if (chapters.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val prevCh = chapters.getOrNull(activeIdx - 1)
                            val curCh = chapters.getOrNull(activeIdx)
                            val nextCh = chapters.getOrNull(activeIdx + 1)

                            QuickChapterActionButton(
                                icon = Icons.Filled.SkipPrevious,
                                label = if (isArabic) "السابق" else "Prev",
                                enabled = prevCh != null,
                                onClick = { prevCh?.let { onJumpToChapter(it); onDismiss() } },
                                modifier = Modifier.weight(1f)
                            )
                            QuickChapterActionButton(
                                icon = Icons.Filled.Replay,
                                label = if (isArabic) "بداية الفصل" else "Restart",
                                enabled = curCh != null,
                                onClick = { curCh?.let { onJumpToChapter(it); onDismiss() } },
                                modifier = Modifier.weight(1f)
                            )
                            QuickChapterActionButton(
                                icon = Icons.Filled.SkipNext,
                                label = if (isArabic) "التالي" else "Next",
                                enabled = nextCh != null,
                                onClick = { nextCh?.let { onJumpToChapter(it); onDismiss() } },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    HorizontalDivider(color = GlassBorder)

                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                        contentPadding = PaddingValues(bottom = 12.dp)
                    ) {
                        items(chapters, key = { "${it.index}_${it.startMs}" }) { ch ->
                            val isActive = ch.index == activeIdx
                            val endMs = ch.endMs ?: durationMs.takeIf { it > ch.startMs }
                            val spanSec = endMs?.let { ((it - ch.startMs) / 1000L).coerceAtLeast(0L) }

                            Surface(
                                onClick = {
                                    onJumpToChapter(ch)
                                    onDismiss()
                                },
                                color = if (isActive) CinemaIndigo.copy(alpha = 0.22f) else Color(0xFF1C2130),
                                shape = RoundedCornerShape(13.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (isActive) CinemaIndigo else Color.White.copy(alpha = 0.08f)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("chapter_row_${ch.index}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Surface(
                                        shape = CircleShape,
                                        color = if (isActive) CinemaIndigo else Color.White.copy(alpha = 0.1f),
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            if (isActive) {
                                                Icon(
                                                    imageVector = Icons.Filled.PlayArrow,
                                                    contentDescription = null,
                                                    tint = Color.White,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            } else {
                                                Text(
                                                    text = "${ch.index + 1}",
                                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                                    color = Color.White
                                                )
                                            }
                                        }
                                    }

                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = ch.title,
                                                style = MaterialTheme.typography.titleSmall.copy(
                                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.SemiBold
                                                ),
                                                color = if (isActive) Color.White else Color.White.copy(alpha = 0.9f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (ch.isSkippableIntro) {
                                                Surface(
                                                    color = GoldRating.copy(alpha = 0.18f),
                                                    shape = RoundedCornerShape(6.dp)
                                                ) {
                                                    Text(
                                                        text = if (isArabic) "مقدمة" else "Intro",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = GoldRating,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        if (spanSec != null && spanSec > 0L) {
                                            val mins = spanSec / 60L
                                            val secs = spanSec % 60L
                                            val durLabel = if (mins > 0L) "${mins}m ${secs}s" else "${secs}s"
                                            Text(
                                                text = if (isArabic) "المدة: $durLabel" else "Duration: $durLabel",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color.White.copy(alpha = 0.56f)
                                            )
                                        }
                                    }

                                    Surface(
                                        color = if (isActive) CinemaIndigo.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.08f),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Text(
                                            text = formatChapterTimestamp(ch.startMs),
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                            color = if (isActive) CyanAccent else Color.White.copy(alpha = 0.85f),
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickChapterActionButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = if (enabled) Color(0xFF1F2536) else Color(0xFF171B26),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (enabled) GlassBorder else Color.White.copy(alpha = 0.05f)),
        modifier = modifier.height(40.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) CyanAccent else Color.White.copy(alpha = 0.3f),
                modifier = Modifier.size(17.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (enabled) Color.White else Color.White.copy(alpha = 0.35f),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/**
 * Modern Frosted-Glass "More / Player Settings" Sheet accessed from the circular top-bar menu icon.
 * Keeps the player top bar minimal, sleek, and uncluttered while keeping every tool 1 tap away.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun PlayerMoreSettingsSheet(
    currentEngine: String = "MPV",
    decoderMode: DecoderMode,
    activeCodecInfo: ActiveCodecInfo,
    playbackSpeed: Float,
    resizeMode: Int,
    hasAudioTracks: Boolean,
    chapterCount: Int,
    onSelectEngine: (String) -> Unit = {},
    onOpenDecoderSheet: () -> Unit,
    onOpenAudioSheet: () -> Unit,
    onOpenChaptersSheet: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectResizeMode: (Int) -> Unit,
    onToggleOrientation: () -> Unit,
    onCastStream: () -> Unit,
    onOpenExternalPlayer: () -> Unit,
    onDismiss: () -> Unit
) {
    val isArabic = LocalAppStrings.current.isArabic
    val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.56f))
                .clickable(onClick = onDismiss)
                .safeDrawingPadding(),
            contentAlignment = Alignment.BottomCenter
        ) {
            val isLandscape = maxWidth > maxHeight
            val sheetMaxWidth = if (isLandscape) 620.dp else maxWidth

            Surface(
                color = Color(0xFF141824),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier
                    .widthIn(max = sheetMaxWidth)
                    .fillMaxWidth()
                    .clickable(enabled = false) {}
                    .testTag("player_more_settings_sheet")
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(38.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.35f))
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isArabic) "إعدادات المشغل" else "Player Settings",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = Color.White
                        )
                        IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                        }
                    }

                    // 0) Player Engine Selector (REX MPV libmpv+libass vs ExoPlayer Media3)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (isArabic) "محرك التشغيل" else "Player Engine",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val isMpv = !currentEngine.equals("EXO", ignoreCase = true)
                            Surface(
                                onClick = {
                                    if (!isMpv) {
                                        onSelectEngine("MPV")
                                        onDismiss()
                                    }
                                },
                                color = if (isMpv) CinemaIndigo.copy(alpha = 0.3f) else Color(0xFF1D2232),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.2.dp, if (isMpv) CyanAccent else GlassBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("player_engine_mpv_button")
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = "REX MPV (libmpv)",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = if (isMpv) CyanAccent else Color.White,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = if (isArabic) "libass + أنمي + 10-bit" else "libass + Anime + 10-bit",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White.copy(alpha = 0.62f),
                                        maxLines = 1
                                    )
                                }
                            }
                            Surface(
                                onClick = {
                                    if (isMpv) {
                                        onSelectEngine("EXO")
                                        onDismiss()
                                    }
                                },
                                color = if (!isMpv) CinemaIndigo.copy(alpha = 0.3f) else Color(0xFF1D2232),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.2.dp, if (!isMpv) CyanAccent else GlassBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("player_engine_exo_button")
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = "ExoPlayer",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = if (!isMpv) CyanAccent else Color.White,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = if (isArabic) "محرك أندرويد البديل" else "Android Media3",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White.copy(alpha = 0.62f),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    // 1) Decoder Mode Quick Card
                    MoreSettingRowCard(
                        icon = Icons.Filled.Memory,
                        iconTint = CyanAccent,
                        title = if (isArabic) "وضع فك الترميز (Decoder)" else "Decoder Mode",
                        subtitle = activeCodecInfo.summaryLine.ifBlank {
                            "${decoderMode.titleEn} • ${decoderMode.techSubtitle}"
                        },
                        trailingPill = decoderMode.badgeTag,
                        onClick = {
                            onDismiss()
                            onOpenDecoderSheet()
                        }
                    )

                    // 2) Playback Speed Pill Row
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Filled.Speed, contentDescription = null, tint = GoldRating, modifier = Modifier.size(16.dp))
                            Text(
                                text = if (isArabic) "سرعة التشغيل" else "Playback Speed",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            speeds.forEach { spd ->
                                val selected = spd == playbackSpeed
                                Surface(
                                    onClick = { onSelectSpeed(spd) },
                                    color = if (selected) CinemaIndigo else Color(0xFF1D2232),
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, if (selected) CinemaIndigo else GlassBorder),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(36.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "${spd}x",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = Color.White,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 3) Aspect Ratio Pill Row
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Filled.AspectRatio, contentDescription = null, tint = EmeraldVerified, modifier = Modifier.size(16.dp))
                            Text(
                                text = if (isArabic) "أبعاد الشاشة" else "Aspect Ratio",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White
                            )
                        }
                        val modes = listOf(
                            AspectRatioFrameLayout.RESIZE_MODE_FIT to (if (isArabic) "ملائم" else "Fit"),
                            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to (if (isArabic) "تكبير (ملء)" else "Zoom"),
                            AspectRatioFrameLayout.RESIZE_MODE_FILL to (if (isArabic) "تمديد" else "Stretch")
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            modes.forEach { (modeInt, lbl) ->
                                val selected = resizeMode == modeInt
                                Surface(
                                    onClick = { onSelectResizeMode(modeInt) },
                                    color = if (selected) EmeraldVerified.copy(alpha = 0.22f) else Color(0xFF1D2232),
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, if (selected) EmeraldVerified else GlassBorder),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = lbl,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                            color = if (selected) EmeraldVerified else Color.White,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 4) Action Tiles Grid (Audio, Chapters, Rotate, Cast, External Player)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (hasAudioTracks) {
                            MoreActionTile(
                                icon = Icons.Filled.Audiotrack,
                                label = if (isArabic) "الصوت" else "Audio",
                                onClick = {
                                    onDismiss()
                                    onOpenAudioSheet()
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (chapterCount > 0) {
                            MoreActionTile(
                                icon = Icons.Filled.Bookmarks,
                                label = if (isArabic) "الفصول ($chapterCount)" else "Chapters",
                                onClick = {
                                    onDismiss()
                                    onOpenChaptersSheet()
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        MoreActionTile(
                            icon = Icons.Filled.ScreenRotation,
                            label = if (isArabic) "تدوير" else "Rotate",
                            onClick = {
                                onToggleOrientation()
                                onDismiss()
                            },
                            modifier = Modifier.weight(1f)
                        )
                        MoreActionTile(
                            icon = Icons.Filled.Cast,
                            label = if (isArabic) "بث" else "Cast",
                            onClick = {
                                onDismiss()
                                onCastStream()
                            },
                            modifier = Modifier.weight(1f)
                        )
                        MoreActionTile(
                            icon = Icons.Filled.OpenInNew,
                            label = if (isArabic) "خارجي" else "External",
                            onClick = {
                                onDismiss()
                                onOpenExternalPlayer()
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                }
            }
        }
    }
}

@Composable
private fun MoreSettingRowCard(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    trailingPill: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = Color(0xFF1D2232),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, GlassBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = iconTint.copy(alpha = 0.16f),
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(19.dp))
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    maxLines = 1
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.65f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Surface(
                color = CinemaIndigo.copy(alpha = 0.25f),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(0.75.dp, CinemaIndigo.copy(alpha = 0.6f))
            ) {
                Text(
                    text = trailingPill,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun MoreActionTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        color = Color(0xFF1D2232),
        shape = RoundedCornerShape(13.dp),
        border = BorderStroke(1.dp, GlassBorder),
        modifier = modifier.height(60.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun formatChapterTimestamp(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}
