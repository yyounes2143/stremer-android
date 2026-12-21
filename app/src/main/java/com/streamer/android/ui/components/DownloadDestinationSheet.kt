package com.streamer.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.nas.DownloadStorageTarget
import com.streamer.android.data.nas.RouterPathUtils
import com.streamer.android.data.nas.RouterProtocol
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.SlateText

data class RouterDestinationSummary(
    val isReady: Boolean = false,
    val protocolLabel: String = "SMB 2/3",
    val endpoint: String = "",
    val folderDisplay: String = "/"
) {
    companion object {
        fun fromPreferences(prefs: UserPreferences): RouterDestinationSummary {
            val host = prefs.routerHost.trim()
            val ready = prefs.routerStorageEnabled && prefs.routerDownloadEnabled && host.isNotBlank()
            val proto = RouterProtocol.fromKey(prefs.routerProtocol)
            val folder = RouterPathUtils.normalizeRelativePath(
                prefs.routerDownloadFolderPath.ifBlank { prefs.routerBasePath }
            )
            val endpoint = if (proto == RouterProtocol.SMB && prefs.routerShareName.isNotBlank()) {
                "$host/${prefs.routerShareName.trim('/', '\\')}"
            } else {
                host
            }
            return RouterDestinationSummary(
                isReady = ready,
                protocolLabel = proto.displayName,
                endpoint = endpoint,
                folderDisplay = if (folder.isBlank()) "/" else "/$folder"
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadDestinationSheet(
    titleLabel: String,
    routerSummary: RouterDestinationSummary,
    isArabic: Boolean,
    onSelectTarget: (storageTarget: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.testTag("download_destination_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = if (isArabic) "اختر مكان الحفظ للتنزيل" else "Choose Download Destination",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                if (titleLabel.isNotBlank()) {
                    Text(
                        text = titleLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = SlateText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Option 1: Direct to Router HDD (0 MB Phone Storage)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = EmeraldContainer.copy(alpha = 0.42f),
                border = BorderStroke(1.5.dp, EmeraldVerified.copy(alpha = 0.78f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable {
                        onSelectTarget(DownloadStorageTarget.ROUTER_HDD)
                    }
                    .testTag("download_dest_router_hdd")
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(EmeraldVerified.copy(alpha = 0.18f))
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Storage,
                            contentDescription = if (isArabic) "قرص الراوتر HDD" else "Router HDD",
                            tint = EmeraldVerified,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (isArabic) "قرص الراوتر HDD" else "Router HDD",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White
                            )
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = EmeraldVerified.copy(alpha = 0.2f),
                                border = BorderStroke(0.75.dp, EmeraldVerified.copy(alpha = 0.6f))
                            ) {
                                Text(
                                    text = if (isArabic) "0 MB هاتف ⚡" else "0 MB Phone ⚡",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = EmeraldVerified,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = if (isArabic) {
                                "تنزيل مباشر عبر الرام إلى القرص (${routerSummary.protocolLabel}) • ينظم الأفلام والمسلسلات والترجمة تلقائياً"
                            } else {
                                "Direct RAM-to-HDD stream (${routerSummary.protocolLabel}) • Auto-organized folders + subtitles"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.86f)
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Bolt,
                                contentDescription = null,
                                tint = CyanAccent,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "${routerSummary.endpoint} • ${routerSummary.folderDisplay}",
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanAccent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Option 2: Phone Storage
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = CinemaSurfaceVariant,
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable {
                        onSelectTarget(DownloadStorageTarget.PHONE)
                    }
                    .testTag("download_dest_phone")
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(CinemaIndigo.copy(alpha = 0.2f))
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PhoneAndroid,
                            contentDescription = if (isArabic) "ذاكرة الهاتف" else "Phone storage",
                            tint = CinemaIndigo,
                            modifier = Modifier.size(25.dp)
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = if (isArabic) "ذاكرة الهاتف" else "Phone Storage",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = if (isArabic) {
                                "حفظ داخل مجلد تنزيلات الهاتف للمشاهدة بدون إنترنت في أي مكان"
                            } else {
                                "Save locally on phone for offline viewing anywhere"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = SlateText
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}
