package com.streamer.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.streamer.android.data.nas.RouterProtocol
import com.streamer.android.ui.theme.AmberWarning
import com.streamer.android.ui.theme.CinemaIndigo
import com.streamer.android.ui.theme.CinemaIndigoContainer
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CrimsonError
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.SlateText
import com.streamer.android.ui.viewmodel.RouterScreenTab
import com.streamer.android.ui.viewmodel.RouterStorageUiState
import com.streamer.android.ui.viewmodel.RouterStorageViewModel
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RouterStorageSetupTab(
    state: RouterStorageUiState,
    viewModel: RouterStorageViewModel,
    isArabic: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showPassword by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("router_setup_tab"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1) ASUS Router Auto-Discovery Hero Card
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color.Transparent,
                border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.35f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                CinemaIndigoContainer.copy(alpha = 0.72f),
                                CinemaSurfaceVariant
                            )
                        ),
                        shape = RoundedCornerShape(18.dp)
                    )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(CyanAccent.copy(alpha = 0.16f))
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Router,
                                contentDescription = null,
                                tint = CyanAccent,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isArabic) "اكتشاف راوتر ASUS تلقائياً" else "Auto-Discover ASUS Router",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = if (isArabic) {
                                    "يكتشف عنوان الراوتر على Wi-Fi ويفحص منفذ SMB (445) و FTP (21) فوراً"
                                } else {
                                    "Detects Wi-Fi gateway IP and probes SMB (445) & FTP (21) instantly"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = SlateText
                            )
                        }
                    }

                    Button(
                        onClick = { viewModel.autoDiscoverRouter(context) },
                        enabled = !state.isDiscoveringRouter,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CyanAccent,
                            contentColor = Color(0xFF041C2B)
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("router_auto_discover_button")
                    ) {
                        if (state.isDiscoveringRouter) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF041C2B)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (isArabic) "جاري فحص الشبكة المحلية..." else "Scanning local network...",
                                fontWeight = FontWeight.Bold
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Filled.Radar,
                                contentDescription = null,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (isArabic) "اكتشاف الراوتر والخدمات تلقائياً" else "Auto-Detect Router & Services",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    state.discoveryResult?.let { disc ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ServiceStatusChip(
                                label = "IP: ${disc.gatewayIp ?: "—"}",
                                active = !disc.gatewayIp.isNullOrBlank(),
                                modifier = Modifier.weight(1.2f)
                            )
                            ServiceStatusChip(
                                label = if (disc.smbOpen) "SMB ✓" else "SMB ✕",
                                active = disc.smbOpen,
                                modifier = Modifier.weight(0.9f)
                            )
                            ServiceStatusChip(
                                label = if (disc.ftpOpen) "FTP ✓" else "FTP ✕",
                                active = disc.ftpOpen,
                                modifier = Modifier.weight(0.9f)
                            )
                        }
                    }
                }
            }
        }

        // 2) Protocol Selector (SMB 2/3 Recommended vs FTP)
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = if (isArabic) "بروتوكول الاتصال بالقرص (HDD)" else "Router HDD Protocol",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ProtocolOptionCard(
                            title = "SMB 2/3 ⚡",
                            subtitle = if (isArabic) "موصى به • تقديم خاطف <80ms وجاهز للتنزيل" else "Recommended • Instant seek & future downloads",
                            selected = state.protocol == RouterProtocol.SMB,
                            accent = EmeraldVerified,
                            onClick = { viewModel.setProtocol(RouterProtocol.SMB) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("router_protocol_smb")
                        )
                        ProtocolOptionCard(
                            title = "FTP / FTPS",
                            subtitle = if (isArabic) "يدعم FTP و TLS تلقائياً • بدون اسم مشاركة" else "Auto FTP & FTPS/TLS • Direct root browse",
                            selected = state.protocol == RouterProtocol.FTP,
                            accent = CyanAccent,
                            onClick = { viewModel.setProtocol(RouterProtocol.FTP) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("router_protocol_ftp")
                        )
                    }
                }
            }
        }

        // 3) Server Credentials & Share Name Card
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = null,
                            tint = EmeraldVerified,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (isArabic) "بيانات الاتصال (مشفّرة محلياً بـ Keystore)" else "Connection Details (Keystore Encrypted)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = state.host,
                            onValueChange = viewModel::setHost,
                            label = { Text(if (isArabic) "عنوان IP الراوتر" else "Router IP / Host") },
                            placeholder = { Text("192.168.50.1") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1.7f)
                                .testTag("router_host_input")
                        )
                        OutlinedTextField(
                            value = state.portText,
                            onValueChange = viewModel::setPortText,
                            label = { Text(if (isArabic) "المنفذ" else "Port") },
                            placeholder = { Text(state.protocol.defaultPort.toString()) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier
                                .weight(0.8f)
                                .testTag("router_port_input")
                        )
                    }

                    OutlinedTextField(
                        value = state.username,
                        onValueChange = viewModel::setUsername,
                        label = {
                            Text(
                                if (isArabic) {
                                    if (state.protocol == RouterProtocol.FTP) {
                                        "اسم المستخدم في الراوتر"
                                    } else {
                                        "اسم المستخدم (اتركه فارغاً للضيف / Guest)"
                                    }
                                } else {
                                    if (state.protocol == RouterProtocol.FTP) "Router Username" else "Username (blank for Guest)"
                                }
                            )
                        },
                        placeholder = { Text("admin") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("router_username_input")
                    )

                    OutlinedTextField(
                        value = state.password,
                        onValueChange = viewModel::setPassword,
                        label = {
                            Text(
                                if (isArabic) {
                                    if (state.protocol == RouterProtocol.FTP) "كلمة المرور" else "كلمة المرور (اختيارية للضيف)"
                                } else {
                                    if (state.protocol == RouterProtocol.FTP) "Password" else "Password (optional for Guest)"
                                }
                            )
                        },
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(
                                    imageVector = if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (isArabic) "إظهار/إخفاء كلمة المرور" else "Toggle password visibility"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("router_password_input")
                    )

                    AnimatedVisibility(visible = state.protocol == RouterProtocol.SMB) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = state.shareName,
                                    onValueChange = viewModel::setShareName,
                                    label = {
                                        Text(
                                            if (isArabic) {
                                                "اسم المشاركة (اختياري — فارغ لعرض الكل)"
                                            } else {
                                                "SMB Share Name (optional — blank lists all)"
                                            }
                                        )
                                    },
                                    placeholder = { Text(if (isArabic) "اتركه فارغاً للتصفح التلقائي" else "Leave blank to auto-list") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("router_share_input")
                                )
                                OutlinedButton(
                                    onClick = { viewModel.discoverSmbShares(silentIfEmpty = false) },
                                    enabled = !state.isDiscoveringShares && state.host.isNotBlank(),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .height(54.dp)
                                        .testTag("router_discover_shares_button")
                                ) {
                                    if (state.isDiscoveringShares) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(
                                            imageVector = Icons.Filled.Search,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(if (isArabic) "اكتشاف" else "Find")
                                    }
                                }
                            }

                            if (state.discoveredShares.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = if (isArabic) "المشاركات المكتشفة على الراوتر (اضغط للاختيار):" else "Discovered shares (tap to select):",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = EmeraldVerified
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        state.discoveredShares.forEach { share ->
                                            val isSelected = state.shareName.equals(share, ignoreCase = true)
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = if (isSelected) EmeraldContainer else CinemaSurfaceVariant,
                                                border = BorderStroke(
                                                    1.dp,
                                                    if (isSelected) EmeraldVerified else GlassBorder
                                                ),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .clickable { viewModel.setShareName(share) }
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Filled.FolderOpen,
                                                        contentDescription = null,
                                                        tint = if (isSelected) EmeraldVerified else CyanAccent,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                    Text(
                                                        text = share,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                        color = if (isSelected) EmeraldVerified else Color.White
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = state.basePath,
                        onValueChange = viewModel::setBasePath,
                        label = { Text(if (isArabic) "مجلد البداية (اختياري — مثل Movies)" else "Starting Folder (optional)") },
                        placeholder = { Text("/") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("router_base_path_input")
                    )
                }
            }
        }

        // 4) Ultra-Speed Zero-Stutter Streaming Engine Tuning Card
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Bolt,
                            contentDescription = null,
                            tint = AmberWarning,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = if (isArabic) "محرك البث الفائق بدون تقطيع (RAM Ring-Buffer)" else "Ultra-Speed Zero-Stutter Engine",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Text(
                        text = if (isArabic) {
                            "يقرأ الفيديو مسبقاً في ذاكرة RAM بكتل 1MB مع تخزين الترويسة والنهاية للبدء الفوري ومنع أي تقطيع حتى لأفلام 4K HDR الضخمة."
                        } else {
                            "Prefetches 1 MB blocks ahead into a circular RAM buffer with header/tail caching for instant start and zero-stutter 4K HDR playback."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            16 to (if (isArabic) "16 MB" else "16 MB"),
                            32 to (if (isArabic) "32 MB ⚡ موصى به" else "32 MB ⚡ Best"),
                            64 to (if (isArabic) "64 MB (4K)" else "64 MB (4K)")
                        ).forEach { (sizeMb, label) ->
                            val selected = state.bufferSizeMb == sizeMb
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) CinemaIndigo.copy(alpha = 0.22f) else CinemaSurfaceVariant,
                                border = BorderStroke(1.dp, if (selected) CinemaIndigo else GlassBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { viewModel.setBufferSizeMb(sizeMb) }
                                    .testTag("router_buffer_${sizeMb}mb")
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 11.dp)
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) Color.White else SlateText,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.45f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isArabic) "التخزين المسبق التيربو (Turbo Prefetch)" else "Turbo Read-Ahead Prefetch",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isArabic) {
                                    "سحب مستمر بأقصى سرعة الواي فاي لتعبئة ذاكرة RAM بالكامل"
                                } else {
                                    "Continuously saturates Wi-Fi throughput to keep RAM ring buffer full"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = state.turboPrefetch,
                            onCheckedChange = viewModel::setTurboPrefetch,
                            modifier = Modifier.testTag("router_turbo_prefetch_switch")
                        )
                    }
                }
            }
        }

        // 4.5) Direct-to-HDD Zero-Phone-Storage Download Settings Card
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(
                    1.dp,
                    if (state.downloadEnabled) EmeraldVerified.copy(alpha = 0.6f) else GlassBorder
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(EmeraldContainer.copy(alpha = 0.65f))
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CloudDownload,
                                contentDescription = null,
                                tint = EmeraldVerified,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isArabic) "التنزيل المباشر إلى قرص HDD" else "Direct Download to Router HDD",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = if (isArabic) {
                                    "توجيه HTTP و Debrid والتورنت مباشرة للقرص (0 MB من مساحة الهاتف)"
                                } else {
                                    "Stream HTTP, Debrid & Torrents directly to HDD (0 MB phone storage)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = SlateText
                            )
                        }
                        Switch(
                            checked = state.downloadEnabled,
                            onCheckedChange = { viewModel.toggleRouterDownloadEnabled(it) },
                            modifier = Modifier.testTag("router_download_enabled_switch")
                        )
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.45f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isArabic) "مجلد الحفظ المحدد على القرص:" else "Selected HDD Save Folder:",
                                style = MaterialTheme.typography.labelSmall,
                                color = SlateText
                            )
                            Text(
                                text = "/${state.downloadFolderPath.ifBlank { state.basePath.ifBlank { "HDD" } }}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = CyanAccent
                            )
                        }
                        OutlinedButton(
                            onClick = { viewModel.selectTab(RouterScreenTab.BROWSER) },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.testTag("router_pick_folder_in_browser_button")
                        ) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(if (isArabic) "تحديد من المتصفح" else "Browse")
                        }
                    }

                    OutlinedButton(
                        onClick = { viewModel.testDownloadFolderWrite() },
                        enabled = !state.isTestingWrite && state.host.isNotBlank(),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .testTag("router_test_write_button")
                    ) {
                        if (state.isTestingWrite) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (isArabic) "جاري فحص صلاحية الكتابة..." else "Testing write permission...")
                        } else {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (isArabic) "فحص صلاحية الكتابة والمساحة الحرة" else "Verify Write Access & Free Space",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    state.writeTestResult?.let { wRes ->
                        val freeLabel = wRes.freeSpaceBytes?.let { free ->
                            val freeGb = free / (1024.0 * 1024.0 * 1024.0)
                            val totalGb = wRes.totalSpaceBytes?.let { it / (1024.0 * 1024.0 * 1024.0) }
                            if (totalGb != null && totalGb > 0.0) {
                                String.format(Locale.US, " • متاح %.1f GB من %.0f GB", freeGb, totalGb)
                            } else {
                                String.format(Locale.US, " • متاح %.1f GB", freeGb)
                            }
                        }.orEmpty()
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (wRes.writable) EmeraldContainer.copy(alpha = 0.5f) else CrimsonError.copy(alpha = 0.14f),
                            border = BorderStroke(
                                1.dp,
                                if (wRes.writable) EmeraldVerified.copy(alpha = 0.65f) else CrimsonError.copy(alpha = 0.65f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "${wRes.message}$freeLabel",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }
        }

        // 5) Feedback / Test Result Banner
        if (state.statusBanner != null || state.connectionResult != null) {
            item {
                val res = state.connectionResult
                val isOk = res?.success == true || (res == null && state.statusBanner?.contains("✓") == true)
                val borderColor = if (isOk) EmeraldVerified else CrimsonError
                val bgColor = if (isOk) EmeraldContainer.copy(alpha = 0.55f) else CrimsonError.copy(alpha = 0.14f)
                val message = when {
                    res != null && res.success -> {
                        val protoInfo = res.serverInfo.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                        if (isArabic) {
                            "متصل بنجاح عبر ${res.protocol.displayName}$protoInfo خلال ${res.latencyMs}ms • تم العثور على ${res.rootItemCount} عنصر"
                        } else {
                            "Connected via ${res.protocol.displayName}$protoInfo in ${res.latencyMs}ms • ${res.rootItemCount} items"
                        }
                    }
                    res != null -> res.errorMessage ?: (if (isArabic) "فشل الاتصال بالراوتر" else "Connection failed")
                    else -> state.statusBanner.orEmpty()
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = bgColor,
                    border = BorderStroke(1.dp, borderColor.copy(alpha = 0.65f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = if (isOk) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                            contentDescription = null,
                            tint = borderColor,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = Color.White
                        )
                    }
                }
            }
        }

        // 6) Primary Action Buttons: Test Connection + Save & Browse HDD
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = viewModel::testConnection,
                    enabled = !state.isTestingConnection && state.host.isNotBlank(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                        .testTag("router_test_connection_button")
                ) {
                    if (state.isTestingConnection) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Speed,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isArabic) "اختبار الاتصال" else "Test",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Button(
                    onClick = viewModel::saveAndBrowse,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CinemaIndigo,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1.4f)
                        .height(52.dp)
                        .testTag("router_save_and_browse_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Save,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isArabic) "حفظ وتصفح القرص" else "Save & Browse HDD",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ProtocolOptionCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) accent.copy(alpha = 0.14f) else CinemaSurfaceVariant,
        border = BorderStroke(1.2.dp, if (selected) accent else GlassBorder),
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.ExtraBold,
                color = if (selected) accent else Color.White
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = SlateText,
                maxLines = 2
            )
        }
    }
}

@Composable
private fun ServiceStatusChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (active) EmeraldContainer.copy(alpha = 0.7f) else CinemaSurfaceVariant,
        border = BorderStroke(1.dp, if (active) EmeraldVerified.copy(alpha = 0.65f) else GlassBorder),
        modifier = modifier
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = if (active) EmeraldVerified else SlateText,
                maxLines = 1
            )
        }
    }
}
