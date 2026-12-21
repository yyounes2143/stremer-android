package com.streamer.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.streamer.android.data.torrent.TorrentBackendRouter
import com.streamer.android.data.torrent.TorrentStreamState
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.GoldRating
import java.util.Locale

/**
 * Formats a concise active engine pill (e.g. "MPV • Webtor-Core", "Exo • libtorrent")
 * so the user always knows which player + torrent engine is serving the stream.
 */
fun resolvePlayerEngineBadge(
    playerLabel: String,
    isLocalOffline: Boolean,
    isRouterNasStream: Boolean,
    isTorrentMode: Boolean,
    activeTorrentEngineId: String,
    torrentTelemetry: TorrentStreamState.Ready?
): String {
    if (isLocalOffline) return "$playerLabel • Offline"
    if (isRouterNasStream) return "$playerLabel • LAN Direct"
    if (isTorrentMode || torrentTelemetry != null) {
        val fromName = torrentTelemetry?.fileName.orEmpty()
        return when {
            fromName.contains("Webtor-Core", ignoreCase = true) ||
                activeTorrentEngineId == TorrentBackendRouter.BACKEND_EMBEDDED_TORRSERVE ->
                "$playerLabel • Webtor-Core"
            fromName.contains("TorrServe", ignoreCase = true) ||
                activeTorrentEngineId == TorrentBackendRouter.BACKEND_TORRSERVE ->
                "$playerLabel • TorrServe"
            else -> "$playerLabel • libtorrent"
        }
    }
    return if (playerLabel == "Exo") "$playerLabel • HTTP/2" else "$playerLabel • Direct"
}

/**
 * Transparent Live Startup Stage HUD shown while opening a stream before Frame 1 renders.
 *
 * Displays:
 * - Single seamless stage progression (1/3 Connecting -> 2/3 Reading headers/Piece 0 -> 3/3 Decoding first frame)
 * - Live elapsed seconds timer (`0.8ث` / `0.8s`) & active player + torrent engine pill
 * - Live torrent status detail, speed & seeds/peers telemetry (plus fallback hint if applicable)
 * - After 6.0s without first frame: 1-tap Rescue Actions (Switch MPV <-> ExoPlayer or Reconnect)
 */
@Composable
fun PlayerStartupStageHud(
    isArabic: Boolean,
    engineBadge: String,
    stageIndex: Int,
    elapsedMs: Long,
    torrentTelemetry: TorrentStreamState.Ready?,
    alternateEngineLabel: String,
    onSwitchEngine: () -> Unit,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier,
    statusDetail: String? = null,
    fallbackNotice: String? = null
) {
    val clampedStage = stageIndex.coerceIn(1, 3)
    val stageTitle = when (clampedStage) {
        1 -> if (isArabic) "الاتصال بالمصدر..." else "Connecting to source..."
        2 -> if (isArabic) "قراءة المدة ورأس الفيديو..." else "Reading duration & headers..."
        else -> if (isArabic) "تجهيز الإطار الأول..." else "Preparing first frame..."
    }
    val elapsedSec = String.format(Locale.US, "%.1f", (elapsedMs.coerceAtLeast(0L)) / 1000.0)
    val elapsedText = if (isArabic) "${elapsedSec}ث" else "${elapsedSec}s"
    val showRescueActions = elapsedMs >= 6_000L

    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, GlassBorder),
        modifier = modifier
            .widthIn(min = 240.dp, max = 390.dp)
            .padding(horizontal = 20.dp)
            .testTag("player_startup_stage_hud")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(26.dp)
                )
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = stageTitle,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (isArabic) "المرحلة $clampedStage من 3 • $elapsedText" else "Stage $clampedStage of 3 • $elapsedText",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 3-segment live progress bar
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (step in 1..3) {
                    val active = step <= clampedStage
                    Box(
                        modifier = Modifier
                            .width(56.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(
                                if (active) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)
                            )
                    )
                }
            }

            if (!statusDetail.isNullOrBlank()) {
                Text(
                    text = statusDetail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Engine & optional live P2P telemetry badges
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Bolt,
                            contentDescription = null,
                            tint = CyanAccent,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = engineBadge,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1
                        )
                    }
                }

                if (torrentTelemetry != null) {
                    BadgePill(
                        text = formatStartupSpeed(torrentTelemetry.downloadSpeedBps),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    BadgePill(
                        text = "${torrentTelemetry.seeds}/${torrentTelemetry.peers}",
                        containerColor = EmeraldContainer,
                        contentColor = EmeraldVerified
                    )
                }
            }

            if (!fallbackNotice.isNullOrBlank()) {
                Text(
                    text = fallbackNotice,
                    style = MaterialTheme.typography.labelSmall,
                    color = GoldRating.copy(alpha = 0.9f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 6-second Stall Rescue Actions
            AnimatedVisibility(
                visible = showRescueActions,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    Text(
                        text = if (isArabic) {
                            "استغرق المصدر وقتاً أطول من المعتاد — يمكنك التبديل فوراً:"
                        } else {
                            "Taking longer than usual — try an instant fallback:"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = onSwitchEngine,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("player_rescue_switch_engine")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.SwapHoriz,
                                contentDescription = alternateEngineLabel,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = alternateEngineLabel,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                maxLines = 1,
                                modifier = Modifier.padding(start = 6.dp)
                            )
                        }
                        OutlinedButton(
                            onClick = onReconnect,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("player_rescue_reconnect")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = if (isArabic) "إعادة الاتصال" else "Reconnect",
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = if (isArabic) "إعادة" else "Retry",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                maxLines = 1,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatStartupSpeed(bps: Long): String {
    if (bps <= 0L) return "0 KB/s"
    val kbps = bps / 1024.0
    return if (kbps >= 1024.0) {
        String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
    } else {
        String.format(Locale.US, "%.0f KB/s", kbps)
    }
}
