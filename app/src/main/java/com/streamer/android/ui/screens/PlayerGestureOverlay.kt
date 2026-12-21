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
import androidx.compose.material.icons.filled.FastRewind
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
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure, deterministic YouTube / VLC / mpvKt-style multi-tap gesture classifier.
 *
 * Behavior:
 * - Tap 1 anywhere: emits [TapGestureAction.ScheduleSingleTapToggle]
 * - Tap 2 within [DOUBLE_TAP_WINDOW_MS] in Left (<30%) or Right (>70%): enters an active seek chain
 *   and emits [TapGestureAction.SeekBackward10s] / [TapGestureAction.SeekForward10s].
 * - Tap 3, 4, ..., N within [SEEK_CHAIN_WINDOW_MS] on Left or Right: IMMEDIATELY emits another ±10s
 *   seek WITHOUT waiting for pairs and WITHOUT toggling controls!
 * - Tap 2 in Center (30%..70%): emits [TapGestureAction.TogglePlayPauseInstant] and ends any chain.
 */
enum class TapGestureAction {
    ScheduleSingleTapToggle,
    SeekBackward10s,
    SeekForward10s,
    TogglePlayPauseInstant
}

class MultiTapSeekStateMachine(
    private val doubleTapWindowMs: Long = DOUBLE_TAP_WINDOW_MS,
    private val seekChainWindowMs: Long = SEEK_CHAIN_WINDOW_MS
) {
    private var lastTapUpTimeMs: Long = 0L
    private var lastTapX: Float = 0f
    private var lastTapY: Float = 0f
    private var lastTapZone: Int = 0 // -1 left, 0 center, +1 right
    private var activeSeekChainSide: Int = 0 // -1 left, 0 none, +1 right
    private var lastSeekChainTapUpMs: Long = 0L

    fun reset() {
        lastTapUpTimeMs = 0L
        lastTapZone = 0
        activeSeekChainSide = 0
        lastSeekChainTapUpMs = 0L
    }

    fun onTapUp(
        nowMs: Long,
        xPx: Float,
        yPx: Float,
        surfaceWidthPx: Float,
        doubleTapSlopPx: Float
    ): TapGestureAction {
        val safeW = surfaceWidthPx.coerceAtLeast(1f)
        val xFrac = (xPx / safeW).coerceIn(0f, 1f)
        val zone = when {
            xFrac < 0.30f -> -1
            xFrac > 0.70f -> 1
            else -> 0
        }

        // 1) Active continuous seek chain: every subsequent tap on left/right within 680ms seeks immediately!
        if (activeSeekChainSide != 0) {
            val chainDt = nowMs - lastSeekChainTapUpMs
            if (zone != 0 && chainDt in 0L..seekChainWindowMs) {
                activeSeekChainSide = zone
                lastSeekChainTapUpMs = nowMs
                lastTapUpTimeMs = nowMs
                lastTapX = xPx
                lastTapY = yPx
                lastTapZone = zone
                return if (zone > 0) TapGestureAction.SeekForward10s else TapGestureAction.SeekBackward10s
            } else {
                activeSeekChainSide = 0
                lastSeekChainTapUpMs = 0L
            }
        }

        // 2) Standard 2nd tap detection within double-tap window & slop
        val dt = nowMs - lastTapUpTimeMs
        val dist = hypot((xPx - lastTapX).toDouble(), (yPx - lastTapY).toDouble()).toFloat()
        if (lastTapUpTimeMs > 0L && dt in 1L..doubleTapWindowMs && (dist <= doubleTapSlopPx || (zone != 0 && zone == lastTapZone))) {
            lastTapUpTimeMs = nowMs
            lastTapX = xPx
            lastTapY = yPx
            lastTapZone = zone
            return when (zone) {
                -1 -> {
                    activeSeekChainSide = -1
                    lastSeekChainTapUpMs = nowMs
                    TapGestureAction.SeekBackward10s
                }
                1 -> {
                    activeSeekChainSide = 1
                    lastSeekChainTapUpMs = nowMs
                    TapGestureAction.SeekForward10s
                }
                else -> {
                    reset()
                    TapGestureAction.TogglePlayPauseInstant
                }
            }
        }

        // 3) First tap: arm double-tap window and schedule delayed single-tap controls toggle
        lastTapUpTimeMs = nowMs
        lastTapX = xPx
        lastTapY = yPx
        lastTapZone = zone
        return TapGestureAction.ScheduleSingleTapToggle
    }

    companion object {
        const val DOUBLE_TAP_WINDOW_MS: Long = 300L
        const val SEEK_CHAIN_WINDOW_MS: Long = 680L
    }
}

/**
 * Anchors consecutive ±10s seeks against the accumulated/locked target position instead of stale
 * pre-seek player timestamps (critical on P2P torrent & HTTP streams where rebuffering takes >300ms!).
 */
class RelativeSeekAccumulator(
    private val seekLockDurationMs: Long = 1_350L,
    private val displayChainTimeoutMs: Long = 1_050L
) {
    var pendingTargetMs: Long? = null
        private set
    var lastCommittedTargetMs: Long? = null
        private set
    var seekLockUntilMs: Long = 0L
        private set
    var accumulatedDeltaMs: Long = 0L
        private set
    private var lastTapAtMs: Long = 0L

    fun reset() {
        pendingTargetMs = null
        lastCommittedTargetMs = null
        seekLockUntilMs = 0L
        accumulatedDeltaMs = 0L
        lastTapAtMs = 0L
    }

    fun isLocked(nowMs: Long): Boolean = pendingTargetMs != null || nowMs < seekLockUntilMs

    /**
     * Records a relative step (e.g. +10_000L or -10_000L) and returns Pair(newTargetMs, totalDeltaMs).
     */
    fun accumulateStep(
        stepMs: Long,
        livePositionMs: Long,
        durationMs: Long,
        nowMs: Long
    ): Pair<Long, Long> {
        val basePos = when {
            pendingTargetMs != null -> pendingTargetMs!!
            nowMs < seekLockUntilMs && lastCommittedTargetMs != null -> lastCommittedTargetMs!!
            else -> livePositionMs.coerceAtLeast(0L)
        }
        val rawTarget = (basePos + stepMs).coerceAtLeast(0L)
        val clampedTarget = if (durationMs > 0L) rawTarget.coerceAtMost(durationMs) else rawTarget

        val continuingVisualChain = (nowMs - lastTapAtMs) <= displayChainTimeoutMs && lastTapAtMs > 0L
        accumulatedDeltaMs = if (continuingVisualChain) accumulatedDeltaMs + stepMs else stepMs
        lastTapAtMs = nowMs
        pendingTargetMs = clampedTarget
        seekLockUntilMs = nowMs + seekLockDurationMs
        return clampedTarget to accumulatedDeltaMs
    }

    /**
     * Marks the current [pendingTargetMs] as committed to the media engine while preserving
     * [lastCommittedTargetMs] and [seekLockUntilMs] so subsequent taps still chain accurately!
     */
    fun consumeCommitTarget(nowMs: Long): Long? {
        val target = pendingTargetMs ?: return null
        pendingTargetMs = null
        lastCommittedTargetMs = target
        seekLockUntilMs = nowMs + seekLockDurationMs
        return target
    }

    fun lockExplicitSeek(targetMs: Long, nowMs: Long) {
        pendingTargetMs = null
        lastCommittedTargetMs = targetMs.coerceAtLeast(0L)
        seekLockUntilMs = nowMs + 850L
        accumulatedDeltaMs = 0L
        lastTapAtMs = 0L
    }
}

/**
 * Isolated full-screen video-surface gesture layer placed BEHIND the player controls overlay.
 *
 * Because it sits in a lower z-layer than Top Bar, Center Transport, and Bottom Dock (`ChapterSeekBar`),
 * touches on the seekbar or any button never conflict with full-screen swipe gestures!
 *
 * Supported gestures:
 * - Single tap: Toggle player controls visibility
 * - Double tap Left (<30%) + continuous rapid taps: Rewind -10s, -20s, -30s...
 * - Double tap Center (30%..70%): Instant Play/Pause WITHOUT showing controls
 * - Double tap Right (>70%) + continuous rapid taps: Forward +10s, +20s, +30s...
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
                val tapStateMachine = MultiTapSeekStateMachine()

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
                            tapStateMachine.reset()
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
                                        // Pure Tap: classify via continuous multi-tap seek chain state machine
                                        when (
                                            tapStateMachine.onTapUp(
                                                nowMs = change.uptimeMillis,
                                                xPx = change.position.x,
                                                yPx = change.position.y,
                                                surfaceWidthPx = size.width.toFloat(),
                                                doubleTapSlopPx = doubleTapSlopPx
                                            )
                                        ) {
                                            TapGestureAction.SeekBackward10s -> {
                                                pendingSingleTapJob?.cancel()
                                                pendingSingleTapJob = null
                                                latestOnSeekRelative10s(false)
                                            }
                                            TapGestureAction.SeekForward10s -> {
                                                pendingSingleTapJob?.cancel()
                                                pendingSingleTapJob = null
                                                latestOnSeekRelative10s(true)
                                            }
                                            TapGestureAction.TogglePlayPauseInstant -> {
                                                pendingSingleTapJob?.cancel()
                                                pendingSingleTapJob = null
                                                latestOnTogglePlayPauseInstant()
                                            }
                                            TapGestureAction.ScheduleSingleTapToggle -> {
                                                pendingSingleTapJob?.cancel()
                                                pendingSingleTapJob = gestureScope.launch {
                                                    delay(250L)
                                                    latestOnToggleControls()
                                                }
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
                                    tapStateMachine.reset()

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

/**
 * Directional Left/Right multi-tap ±10s seek accumulation pill (+10s, +20s, ..., +100s).
 */
@Composable
fun DirectionalSeekFeedbackBadge(
    deltaSec: Long,
    visible: Boolean,
    modifier: Modifier = Modifier
) {
    val isForward = deltaSec >= 0L
    val absSec = abs(deltaSec)
    AnimatedVisibility(
        visible = visible && absSec > 0L,
        enter = fadeIn(tween(90)) + scaleIn(initialScale = 0.88f, animationSpec = tween(110)),
        exit = fadeOut(tween(180)) + scaleOut(targetScale = 0.94f, animationSpec = tween(180)),
        modifier = modifier
    ) {
        Surface(
            color = Color(0xD60C111E),
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(1.2.dp, (if (isForward) CyanAccent else GoldRating).copy(alpha = 0.72f)),
            modifier = Modifier.testTag("player_directional_seek_badge")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isForward) {
                    Icon(
                        imageVector = Icons.Filled.FastRewind,
                        contentDescription = null,
                        tint = GoldRating,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Text(
                    text = if (isForward) "+${absSec}s" else "-${absSec}s",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                    color = Color.White
                )
                if (isForward) {
                    Icon(
                        imageVector = Icons.Filled.FastForward,
                        contentDescription = null,
                        tint = CyanAccent,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }
}

