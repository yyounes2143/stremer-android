package com.streamer.android.ui.screens

import android.app.Activity
import android.media.AudioManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.GoldRating
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Isolated full-screen video-surface gesture layer placed BEHIND the player controls overlay.
 *
 * Because it sits in a lower z-layer than Top Bar, Center Transport, and Bottom Dock (`ChapterSeekBar`),
 * touches on the seekbar or any button never conflict with full-screen swipe gestures!
 *
 * Supported gestures:
 * - Single tap: Toggle player controls visibility
 * - Double tap Left (<30%): Rewind -10s
 * - Double tap Center (30%..70%): Instant Play/Pause WITHOUT showing controls
 * - Double tap Right (>70%): Forward +10s
 * - Long press hold (>=360ms): Temporary 2x speed while held; immediately restores previous speed on release
 * - Horizontal drag: Adaptive swipe-to-seek
 * - Left vertical drag: Smooth brightness adjustment
 * - Right vertical drag: Smooth volume adjustment
 */
@Composable
fun PlayerVideoGestureSurface(
    isLocked: Boolean,
    isScrubbing: Boolean,
    playbackSpeed: Float,
    activity: Activity?,
    audioManager: AudioManager,
    getCurrentPositionMs: () -> Long,
    getDurationMs: () -> Long,
    onToggleControls: () -> Unit,
    onTogglePlayPauseInstant: () -> Unit,
    onSeekRelative10s: (isForward: Boolean) -> Unit,
    onHorizontalSwipeUpdate: (active: Boolean, targetMs: Long, deltaMs: Long) -> Unit,
    onHorizontalSwipeCommit: (finalTargetMs: Long) -> Unit,
    onBrightnessOrVolumeChanged: (isBrightness: Boolean, fraction: Float, label: String) -> Unit,
    onSetLiveSpeed: (Float) -> Unit,
    onLongPress2xChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val gestureScope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current

    // Smart System Edge-Exclusion Zone:
    // Any touch starting near the very top (notification shade / quick settings),
    // very bottom (navigation gesture pill / exit swipe), or left/right edges (system Back swipe)
    // is completely ignored so it NEVER accidentally alters brightness, volume, seek, or 2x speed.
    val sysBars = WindowInsets.systemBars
    val sysGestures = WindowInsets.systemGestures
    val topEdgeExclusionPx = with(density) {
        maxOf(
            48.dp.toPx(),
            sysBars.getTop(this).toFloat() + 14.dp.toPx(),
            sysGestures.getTop(this).toFloat()
        )
    }
    val bottomEdgeExclusionPx = with(density) {
        maxOf(
            48.dp.toPx(),
            sysBars.getBottom(this).toFloat() + 14.dp.toPx(),
            sysGestures.getBottom(this).toFloat()
        )
    }
    val leftEdgeExclusionPx = with(density) {
        maxOf(
            22.dp.toPx(),
            sysGestures.getLeft(this, layoutDirection).toFloat()
        )
    }
    val rightEdgeExclusionPx = with(density) {
        maxOf(
            22.dp.toPx(),
            sysGestures.getRight(this, layoutDirection).toFloat()
        )
    }

    val latestIsLocked by rememberUpdatedState(isLocked)
    val latestIsScrubbing by rememberUpdatedState(isScrubbing)
    val latestPlaybackSpeed by rememberUpdatedState(playbackSpeed)
    val latestActivity by rememberUpdatedState(activity)
    val latestGetPos by rememberUpdatedState(getCurrentPositionMs)
    val latestGetDur by rememberUpdatedState(getDurationMs)
    val latestOnToggleControls by rememberUpdatedState(onToggleControls)
    val latestOnTogglePlayPauseInstant by rememberUpdatedState(onTogglePlayPauseInstant)
    val latestOnSeekRelative10s by rememberUpdatedState(onSeekRelative10s)
    val latestOnHorizontalSwipeUpdate by rememberUpdatedState(onHorizontalSwipeUpdate)
    val latestOnHorizontalSwipeCommit by rememberUpdatedState(onHorizontalSwipeCommit)
    val latestOnBrightnessOrVolume by rememberUpdatedState(onBrightnessOrVolumeChanged)
    val latestOnSetLiveSpeed by rememberUpdatedState(onSetLiveSpeed)
    val latestOnLongPress2xChanged by rememberUpdatedState(onLongPress2xChanged)
    val latestTopExcl by rememberUpdatedState(topEdgeExclusionPx)
    val latestBottomExcl by rememberUpdatedState(bottomEdgeExclusionPx)
    val latestLeftExcl by rememberUpdatedState(leftEdgeExclusionPx)
    val latestRightExcl by rememberUpdatedState(rightEdgeExclusionPx)

    Box(
        modifier = modifier
            .pointerInput(Unit) {
                var pendingSingleTapJob: Job? = null
                var lastTapUpTimeMs = 0L
                var lastTapPosition = Offset.Zero

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (latestIsScrubbing) return@awaitEachGesture

                    val touchSlopPx = viewConfiguration.touchSlop
                    val doubleTapSlopPx = 110.dp.toPx()
                    val startX = down.position.x
                    val startY = down.position.y

                    // Ignore gestures initiated in system edge zones (notifications, nav bar, back edges)
                    val maxTop = (size.height * 0.22f).coerceAtLeast(1f)
                    val effectiveTopExcl = latestTopExcl.coerceAtMost(maxTop)
                    val effectiveBottomExcl = latestBottomExcl.coerceAtMost(maxTop)
                    val maxSide = (size.width * 0.12f).coerceAtLeast(1f)
                    val effectiveLeftExcl = latestLeftExcl.coerceAtMost(maxSide)
                    val effectiveRightExcl = latestRightExcl.coerceAtMost(maxSide)
                    val inSystemEdgeZone = startY < effectiveTopExcl ||
                        startY > (size.height - effectiveBottomExcl) ||
                        startX < effectiveLeftExcl ||
                        startX > (size.width - effectiveRightExcl)
                    if (inSystemEdgeZone) {
                        return@awaitEachGesture
                    }

                    // When locked: only allow single tap to reveal/hide the unlock button
                    if (latestIsLocked) {
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (!moved) latestOnToggleControls()
                                break
                            }
                            if (abs(change.position.x - startX) > touchSlopPx ||
                                abs(change.position.y - startY) > touchSlopPx
                            ) {
                                moved = true
                            }
                        }
                        return@awaitEachGesture
                    }

                    var prevX = startX
                    var prevY = startY
                    var prevTimeMs = down.uptimeMillis
                    // 0 = undecided, 1 = horizontal seek, 2 = brightness, 3 = volume, 4 = long-press 2x hold
                    var mode = 0
                    var pointerStillDown = true
                    var preHoldSpeed = latestPlaybackSpeed
                    var committedSwipe = false

                    var accBrightness = 0.5f
                    var maxVol = 15
                    var accVolFloat = 0f
                    var lastAppliedVol = -1
                    var seekStartPosMs = 0L
                    var seekDurationMs = 0L
                    var seekDeltaAccumMs = 0.0
                    var lastSwipeTargetMs = 0L

                    val longPressJob = gestureScope.launch {
                        delay(360L)
                        if (pointerStillDown && mode == 0 && !latestIsLocked && !latestIsScrubbing) {
                            pendingSingleTapJob?.cancel()
                            pendingSingleTapJob = null
                            mode = 4
                            preHoldSpeed = latestPlaybackSpeed
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            latestOnSetLiveSpeed(2.0f)
                            latestOnLongPress2xChanged(true)
                        }
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break

                            if (!change.pressed) {
                                pointerStillDown = false
                                longPressJob.cancel()

                                when (mode) {
                                    1 -> {
                                        committedSwipe = true
                                        latestOnHorizontalSwipeCommit(lastSwipeTargetMs)
                                    }
                                    4 -> {
                                        // Release from 2x hold — speed restored in finally; do NOT toggle controls
                                        change.consume()
                                    }
                                    0 -> {
                                        // Pure Tap: distinguish single-tap vs 3-zone double-tap
                                        val nowUp = change.uptimeMillis
                                        val dt = nowUp - lastTapUpTimeMs
                                        val dist = (change.position - lastTapPosition).getDistance()
                                        if (dt in 1L..290L && dist <= doubleTapSlopPx) {
                                            pendingSingleTapJob?.cancel()
                                            pendingSingleTapJob = null
                                            lastTapUpTimeMs = 0L

                                            val widthF = size.width.toFloat().coerceAtLeast(1f)
                                            val xFrac = change.position.x / widthF
                                            when {
                                                xFrac < 0.30f -> latestOnSeekRelative10s(false)
                                                xFrac > 0.70f -> latestOnSeekRelative10s(true)
                                                else -> latestOnTogglePlayPauseInstant()
                                            }
                                        } else {
                                            lastTapUpTimeMs = nowUp
                                            lastTapPosition = change.position
                                            pendingSingleTapJob?.cancel()
                                            pendingSingleTapJob = gestureScope.launch {
                                                delay(245L)
                                                latestOnToggleControls()
                                            }
                                        }
                                    }
                                }
                                break
                            }

                            if (change.isConsumed || latestIsScrubbing) {
                                break
                            }

                            val curX = change.position.x
                            val curY = change.position.y
                            val nowMs = change.uptimeMillis
                            val stepDx = curX - prevX
                            val stepDy = curY - prevY
                            val dtMs = (nowMs - prevTimeMs).coerceAtLeast(1L)

                            if (mode == 4) {
                                // Keep holding 2x until finger lifts
                                change.consume()
                                prevX = curX
                                prevY = curY
                                prevTimeMs = nowMs
                                continue
                            }

                            if (mode == 0) {
                                val totalDx = curX - startX
                                val totalDy = curY - startY
                                if (abs(totalDx) > touchSlopPx || abs(totalDy) > touchSlopPx) {
                                    longPressJob.cancel()
                                    pendingSingleTapJob?.cancel()
                                    pendingSingleTapJob = null

                                    if (abs(totalDx) > abs(totalDy) * 1.15f) {
                                        seekDurationMs = latestGetDur()
                                        if (seekDurationMs > 0L) {
                                            mode = 1
                                            seekStartPosMs = latestGetPos().coerceIn(0L, seekDurationMs)
                                            seekDeltaAccumMs = 0.0
                                            lastSwipeTargetMs = seekStartPosMs
                                            latestOnHorizontalSwipeUpdate(true, seekStartPosMs, 0L)
                                        }
                                    } else {
                                        if (startX < size.width / 2f) {
                                            mode = 2
                                            val lp = latestActivity?.window?.attributes
                                            accBrightness = if (lp == null || lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                                        } else {
                                            mode = 3
                                            maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                            val initVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                            accVolFloat = initVol.toFloat()
                                            lastAppliedVol = initVol
                                        }
                                    }
                                }
                            }

                            when (mode) {
                                1 -> {
                                    change.consume()
                                    val dpPerPx = 1f / density.density
                                    val stepDp = stepDx * dpPerPx
                                    val speedDpPerSec = (abs(stepDp) / dtMs.toFloat()) * 1000f
                                    val velocityBoost = (1.0 + (speedDpPerSec / 450.0).coerceIn(0.0, 3.8))
                                    val durationScale = (seekDurationMs / 2_400_000.0).coerceIn(0.65, 2.4)
                                    val stepMs = stepDp * 135.0 * velocityBoost * durationScale

                                    seekDeltaAccumMs += stepMs
                                    val rawTarget = (seekStartPosMs + seekDeltaAccumMs.toLong()).coerceIn(0L, seekDurationMs)
                                    seekDeltaAccumMs = (rawTarget - seekStartPosMs).toDouble()
                                    lastSwipeTargetMs = rawTarget
                                    latestOnHorizontalSwipeUpdate(true, rawTarget, rawTarget - seekStartPosMs)
                                }
                                2 -> {
                                    change.consume()
                                    val win = latestActivity?.window
                                    if (win != null) {
                                        val deltaFrac = (-stepDy / (size.height * 0.65f))
                                        accBrightness = (accBrightness + deltaFrac).coerceIn(0.02f, 1.0f)
                                        val lp = win.attributes
                                        lp.screenBrightness = accBrightness
                                        win.attributes = lp
                                        latestOnBrightnessOrVolume(true, accBrightness, "${(accBrightness * 100f).roundToInt()}%")
                                    }
                                }
                                3 -> {
                                    change.consume()
                                    val deltaSteps = (-stepDy / (size.height * 0.65f)) * maxVol.toFloat()
                                    accVolFloat = (accVolFloat + deltaSteps).coerceIn(0f, maxVol.toFloat())
                                    val targetInt = accVolFloat.roundToInt().coerceIn(0, maxVol)
                                    if (targetInt != lastAppliedVol) {
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetInt, 0)
                                        lastAppliedVol = targetInt
                                    }
                                    val frac = (accVolFloat / maxVol.toFloat()).coerceIn(0f, 1f)
                                    latestOnBrightnessOrVolume(false, frac, "${(frac * 100f).roundToInt()}%")
                                }
                            }

                            prevX = curX
                            prevY = curY
                            prevTimeMs = nowMs
                        }
                    } finally {
                        pointerStillDown = false
                        longPressJob.cancel()
                        if (mode == 4) {
                            latestOnSetLiveSpeed(preHoldSpeed)
                            latestOnLongPress2xChanged(false)
                        }
                        if (mode == 1 && !committedSwipe) {
                            latestOnHorizontalSwipeUpdate(false, 0L, 0L)
                        }
                    }
                }
            }
            .testTag("player_video_gesture_surface")
    )
}

/**
 * Sleek floating top pill shown while holding anywhere on the screen for 2x playback speed.
 */
@Composable
fun SpeedHold2xPill(
    visible: Boolean,
    isArabic: Boolean,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(140)) + scaleIn(initialScale = 0.9f, animationSpec = tween(140)),
        exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.92f, animationSpec = tween(140)),
        modifier = modifier
    ) {
        Surface(
            color = Color(0xDF0D1220),
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.2.dp, GoldRating.copy(alpha = 0.85f)),
            modifier = Modifier.testTag("player_2x_hold_pill")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.FastForward,
                    contentDescription = null,
                    tint = GoldRating,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = if (isArabic) "سرعة 2x" else "2x Speed",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                    color = Color.White
                )
            }
        }
    }
}

/**
 * Minimal translucent center icon pulse for instant double-tap Play/Pause without showing controls.
 */
@Composable
fun InstantCenterPlayPausePulse(
    visible: Boolean,
    isPlayingNow: Boolean,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(110)) + scaleIn(initialScale = 0.82f, animationSpec = tween(130)),
        exit = fadeOut(tween(240)) + scaleOut(targetScale = 1.08f, animationSpec = tween(240)),
        modifier = modifier
    ) {
        Surface(
            color = Color(0xBA0A0E1A),
            shape = CircleShape,
            border = BorderStroke(1.25.dp, CyanAccent.copy(alpha = 0.55f)),
            modifier = Modifier
                .size(72.dp)
                .testTag("player_center_double_tap_pulse")
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (isPlayingNow) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                    contentDescription = if (isPlayingNow) "Playing" else "Paused",
                    tint = Color.White,
                    modifier = Modifier.size(38.dp)
                )
            }
        }
    }
}
