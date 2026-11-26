package com.streamer.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamer.android.BuildConfig
import com.streamer.android.data.download.StorageAccessStatus
import com.streamer.android.data.model.AddonPresets
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.AmberWarning
import com.streamer.android.ui.theme.CinemaSurfaceVariant
import com.streamer.android.ui.theme.CyanAccent
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.theme.SlateText
import com.streamer.android.ui.viewmodel.SettingsViewModel

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onOpenStremioAddons: () -> Unit,
    onOpenUniversalResolvers: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val installedAddons by viewModel.installedAddons.collectAsStateWithLifecycle()
    val traktMessage by viewModel.traktMessage.collectAsStateWithLifecycle()
    val subsourceMessage by viewModel.subsourceMessage.collectAsStateWithLifecycle()
    val isVerifyingSubsource by viewModel.isVerifyingSubsource.collectAsStateWithLifecycle()
    val torrServerStatus by viewModel.torrServerStatus.collectAsStateWithLifecycle()
    val isTestingTorrServer by viewModel.isTestingTorrServer.collectAsStateWithLifecycle()
    val torrServerMessage by viewModel.torrServerMessage.collectAsStateWithLifecycle()

    var showSubtitleLangDialog by remember { mutableStateOf(false) }
    var showSubsourceDialog by remember { mutableStateOf(false) }
    var showAppLangDialog by remember { mutableStateOf(false) }
    var showTraktDialog by remember { mutableStateOf(false) }
    var showSeasonZeroDialog by remember { mutableStateOf(false) }

    val downloadFolderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            viewModel.onCustomDownloadFolderSelected(treeUri)
            Toast.makeText(
                context,
                if (strings.isArabic) "تم تحديث مجلد حفظ التنزيلات ومنح الصلاحية" else "Download save folder updated",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val activeResolversCount = preferences.resolverStates.count { it.isVerified }
    val currentLangName = AddonPresets.subtitleLanguages
        .firstOrNull { it.first == preferences.preferredSubtitleLang }
        ?.second ?: "Arabic"
    val storageStatus = remember(preferences.customDownloadTreeUri, preferences.downloadStorageConfirmed) {
        viewModel.checkStorageStatus(preferences)
    }
    val folderLabel = remember(preferences.customDownloadTreeUri, preferences.customDownloadDisplayName) {
        viewModel.getFriendlyFolderLabel(preferences)
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .testTag("settings_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = strings.settingsTitle,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = strings.settingsSubtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item {
            SettingsActionTile(
                icon = Icons.Filled.Extension,
                title = strings.stremioAddonsTitle,
                subtitle = strings.addonsSummary(installedAddons.count { it.isEnabled }, installedAddons.size),
                onClick = onOpenStremioAddons,
                testTag = "settings_stremio_addons_row"
            )
        }

        item {
            SettingsActionTile(
                icon = Icons.Filled.Hub,
                title = strings.universalResolversRow,
                subtitle = if (activeResolversCount > 0) strings.resolversActiveSummary(activeResolversCount) else strings.resolversDefaultSummary,
                onClick = onOpenUniversalResolvers,
                testTag = "settings_universal_resolvers_row"
            )
        }

        item {
            SettingsActionTile(
                icon = Icons.Filled.Sync,
                title = strings.traktIntegration,
                subtitle = if (preferences.traktUsername.isNotBlank()) strings.traktConnectedAs(preferences.traktUsername) else strings.traktDefaultSummary,
                onClick = { showTraktDialog = true },
                testTag = "settings_trakt_row"
            )
        }

        item {
            SettingsActionTile(
                icon = Icons.Filled.Subtitles,
                title = strings.preferredSubtitleLang,
                subtitle = "$currentLangName (OpenSubtitles, SubDL & SubSource)",
                onClick = { showSubtitleLangDialog = true },
                testTag = "settings_subtitle_lang_row"
            )
        }

        item {
            val isAr = strings.isArabic
            val hasSubsourceKey = preferences.subsourceApiKey.isNotBlank()
            SettingsActionTile(
                icon = Icons.Filled.Key,
                title = if (isAr) "ترجمات SubSource (API Key)" else "SubSource Subtitles (API Key)",
                subtitle = if (hasSubsourceKey) {
                    if (isAr) "مفعّل • مفتاح SubSource API محفوظ" else "Active • SubSource API key saved"
                } else {
                    if (isAr) "أضف مفتاح API من subsource.net للحصول على ترجمات عربية متنوعة" else "Add your subsource.net API key for rich release-matched subtitles"
                },
                onClick = { showSubsourceDialog = true },
                testTag = "settings_subsource_api_row"
            )
        }

        item {
            SettingsActionTile(
                icon = Icons.Filled.Language,
                title = strings.appLanguageTitle,
                subtitle = if (preferences.appLanguage == "ar") "العربية (RTL)" else "English (LTR)",
                onClick = { showAppLangDialog = true },
                testTag = "settings_app_language_row"
            )
        }

        item {
            val isAr = strings.isArabic
            val isSpecialsEnd = preferences.seasonZeroMode.equals("SPECIALS_END", ignoreCase = true)
            SettingsActionTile(
                icon = Icons.Filled.Tv,
                title = if (isAr) "الموسم 0 (الحلقات الخاصة)" else "Season 0 (Specials)",
                subtitle = if (isSpecialsEnd) {
                    if (isAr) "نقله لآخر القائمة باسم «حلقات خاصة» (مع البدء من الموسم 1)" else "Move to end as \"Specials\" (always start at Season 1)"
                } else {
                    if (isAr) "مخفي نهائياً (الافتراضي — يبدأ دائماً من الموسم 1)" else "Hidden completely (Default — always starts at Season 1)"
                },
                onClick = { showSeasonZeroDialog = true },
                testTag = "settings_season_zero_row"
            )
        }

        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayCircleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.preferExternalPlayerTitle,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = strings.preferExternalPlayerDesc,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = preferences.preferExternalPlayer,
                            onCheckedChange = viewModel::setPreferExternalPlayer,
                            modifier = Modifier.testTag("prefer_external_switch")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Spacer(modifier = Modifier.width(38.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.autoPlayNextTitle,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = strings.autoPlayNextDesc,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = preferences.autoPlayNextEpisode,
                            onCheckedChange = viewModel::setAutoPlayNext
                        )
                    }
                }
            }
        }

        // Downloads, Multi-Segment Acceleration & Continue Watching Settings Card
        item {
            val isAr = strings.isArabic
            val needsStorageSetup = storageStatus == StorageAccessStatus.NEEDS_SETUP ||
                storageStatus == StorageAccessStatus.CUSTOM_PERMISSION_REVOKED
            val storageTint = if (needsStorageSetup) AmberWarning else EmeraldVerified

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            tint = CyanAccent
                        )
                        Text(
                            text = if (isAr) "إعدادات التنزيل ومتابعة المشاهدة" else "Downloads & Continue Watching",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // 1) Continue Watching Auto-Advance after 90% toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isAr) {
                                    "الانتقال التلقائي للحلقة التالية بعد 90%"
                                } else {
                                    "Auto-advance Continue Watching after 90%"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isAr) {
                                    "عند إتمام 90% من حلقة محمّلة، يقترح زر «متابعة» أعلى المسلسل الحلقة المحمّلة التالية تلقائياً"
                                } else {
                                    "When a downloaded episode reaches 90%, the series Continue button advances to the next downloaded episode"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = preferences.continueWatchingAutoAdvance,
                            onCheckedChange = viewModel::setContinueWatchingAutoAdvance,
                            modifier = Modifier.testTag("settings_continue_auto_advance_switch")
                        )
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.5f))

                    // 1B) Adaptive Turbo Network Mode (Wi-Fi Turbo / Always Turbo / Data Saver)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = if (isAr) "وضع تسريع التورنت والتحميل (التيربو ⚡)" else "Turbo P2P & Download Mode ⚡",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (isAr) {
                                "الوضع التلقائي يفعّل أقصى سرعة (400 اتصال و16 جزءاً) على الواي فاي ويخفّض الاستهلاك تلقائياً على بيانات الهاتف"
                            } else {
                                "Adaptive mode runs full turbo on Wi-Fi (400 peers, 16 segments) and steps down automatically on cellular data"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val turboModes = listOf(
                                "ADAPTIVE" to (if (isAr) "تلقائي Wi-Fi ⚡" else "Adaptive ⚡"),
                                "ALWAYS_TURBO" to (if (isAr) "تيربو دائماً" else "Always"),
                                "DATA_SAVER" to (if (isAr) "توفير بيانات" else "Saver")
                            )
                            turboModes.forEach { (key, label) ->
                                val selected = preferences.turboNetworkMode.equals(key, ignoreCase = true)
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) EmeraldVerified.copy(alpha = 0.16f) else CinemaSurfaceVariant,
                                    border = BorderStroke(
                                        1.dp,
                                        if (selected) EmeraldVerified else GlassBorder
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { viewModel.setTurboNetworkMode(key) }
                                        .testTag("settings_turbo_mode_${key.lowercase()}")
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp)
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                            ),
                                            color = if (selected) EmeraldVerified else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.5f))

                    // 1C) Embedded TorrServer MatriX.151 (Default) vs External TorrServe vs Fallback
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val activeEngineMode = com.streamer.android.data.torrent.TorrentEngineMode.fromKey(preferences.torrentEngineMode)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (isAr) "محرك بث التورنت (Webtor-Core المدمج)" else "Torrent Stream Engine (Embedded Webtor-Core)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (torrServerStatus.isAvailable) {
                                    EmeraldVerified.copy(alpha = 0.16f)
                                } else {
                                    CinemaSurfaceVariant
                                }
                            ) {
                                Text(
                                    text = if (torrServerStatus.isAvailable) {
                                        val isWebtor = torrServerStatus.version.contains("Webtor", ignoreCase = true)
                                        if (isWebtor) {
                                            if (isAr) "Webtor-Core متصل ✓" else "Webtor-Core Online ✓"
                                        } else {
                                            if (isAr) "TorrServer متصل ✓" else "TorrServer Online ✓"
                                        }
                                    } else {
                                        if (isAr) "وضع libtorrent المطوّر" else "Enhanced Fallback"
                                    },
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (torrServerStatus.isAvailable) EmeraldVerified else SlateText,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }

                        Text(
                            text = if (isAr) {
                                "محرك Webtor-Core مدمج (anacrolix/torrent + Responsive + Linger + Warmup) يعمل داخل ذاكرة RAM لتشغيل فوري وتقديم خاطف بدون أي تطبيق خارجي، مع محرك libtorrent المطوّر كاحتياط."
                            } else {
                                "Embedded Webtor-Core (anacrolix/torrent + Responsive + Linger + Warmup) runs in RAM for instant start and sub-2s seeking with zero external apps, backed by enhanced libtorrent fallback."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val engineModes = listOf(
                                "EMBEDDED_TORRSERVE" to (if (isAr) "Webtor مدمج ⚡" else "Webtor ⚡"),
                                "EXTERNAL_TORRSERVE" to (if (isAr) "خارجي" else "External"),
                                "BUILTIN_ONLY" to (if (isAr) "libtorrent ⚡" else "libtorrent")
                            )
                            engineModes.forEach { (key, label) ->
                                val selected = activeEngineMode.key.equals(key, ignoreCase = true)
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) EmeraldVerified.copy(alpha = 0.16f) else CinemaSurfaceVariant,
                                    border = BorderStroke(
                                        1.dp,
                                        if (selected) EmeraldVerified else GlassBorder
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { viewModel.setTorrentEngineMode(key) }
                                        .testTag("settings_engine_mode_${key.lowercase()}")
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp)
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                            ),
                                            color = if (selected) EmeraldVerified else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }

                        if (activeEngineMode != com.streamer.android.data.torrent.TorrentEngineMode.BUILTIN_ONLY) {
                            var torrUrlDraft by remember(preferences.torrServeUrl) {
                                mutableStateOf(preferences.torrServeUrl)
                            }
                            if (activeEngineMode == com.streamer.android.data.torrent.TorrentEngineMode.EXTERNAL_TORRSERVE) {
                                OutlinedTextField(
                                    value = torrUrlDraft,
                                    onValueChange = { torrUrlDraft = it },
                                    label = {
                                        Text(if (isAr) "عنوان خادم TorrServe الخارجي" else "External TorrServe URL")
                                    },
                                    placeholder = { Text("http://127.0.0.1:8090") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("settings_torrserve_url_input")
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    val urlToTest = if (activeEngineMode == com.streamer.android.data.torrent.TorrentEngineMode.EXTERNAL_TORRSERVE) {
                                        torrUrlDraft
                                    } else {
                                        null
                                    }
                                    viewModel.testAndTuneTorrServer(
                                        url = urlToTest,
                                        applyAutoTune = preferences.torrServeAutoTune
                                    )
                                },
                                enabled = !isTestingTorrServer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_torrserve_test_button")
                            ) {
                                if (isTestingTorrServer) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.Bolt,
                                        contentDescription = null,
                                        tint = EmeraldVerified,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = if (activeEngineMode == com.streamer.android.data.torrent.TorrentEngineMode.EMBEDDED_TORRSERVE) {
                                        if (isAr) "فحص جاهزية Webtor-Core المدمج" else "Check Embedded Webtor-Core"
                                    } else {
                                        if (isAr) "اختبار الاتصال وضبط السرعة" else "Test Connection & Apply Fast Tuning"
                                    },
                                    color = EmeraldVerified
                                )
                            }

                            torrServerMessage?.let { msg ->
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (torrServerStatus.isAvailable) EmeraldVerified else AmberWarning
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.5f))

                    // 1D) Torrent Download Engine Selector (Ghost-Downloader-3 vs TorrServer HTTP)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (isAr) "محرك تنزيل التورنت" else "Torrent Download Engine",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (isAr) {
                                "اختر بين أسلوب Ghost-Downloader-3 المباشر بدون قيود (الافتراضي) أو السحب عبر TorrServer HTTP"
                            } else {
                                "Switch between Ghost-Downloader-3 pure libtorrent (Default) or TorrServer HTTP stream downloading"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val isGhost = !preferences.torrentDownloadEngine.equals("TORRSERVE_HTTP", ignoreCase = true)
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isGhost) EmeraldVerified.copy(alpha = 0.16f) else CinemaSurfaceVariant,
                                border = BorderStroke(1.dp, if (isGhost) EmeraldVerified else GlassBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { viewModel.setTorrentDownloadEngine("GHOST_LIBTORRENT") }
                                    .testTag("settings_dl_engine_ghost")
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                                ) {
                                    Text(
                                        text = "Ghost-Downloader-3 ⚡",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = if (isGhost) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = if (isGhost) EmeraldVerified else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (!isGhost) CyanAccent.copy(alpha = 0.16f) else CinemaSurfaceVariant,
                                border = BorderStroke(1.dp, if (!isGhost) CyanAccent else GlassBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { viewModel.setTorrentDownloadEngine("TORRSERVE_HTTP") }
                                    .testTag("settings_dl_engine_torrserve")
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                                ) {
                                    Text(
                                        text = "TorrServer HTTP ⚡",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = if (!isGhost) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = if (!isGhost) CyanAccent else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.5f))

                    // 2) Parallel Download Segments (2..16)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Bolt,
                                contentDescription = null,
                                tint = EmeraldVerified,
                                modifier = Modifier.size(20.dp)
                            )
                            Column {
                                Text(
                                    text = if (isAr) "أجزاء التحميل المتوازية (2–16)" else "Parallel Download Segments (2–16)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = if (isAr) {
                                        "تقسيم الملف ديناميكياً لاستغلال أقصى سرعة إنترنت متوفرة"
                                    } else {
                                        "Dynamic segmented downloading to saturate bandwidth"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = CinemaSurfaceVariant,
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = preferences.httpDownloadSegments > 2) {
                                        viewModel.setHttpDownloadSegments((preferences.httpDownloadSegments - 2).coerceAtLeast(2))
                                    }
                                    .testTag("settings_segments_minus_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.Remove,
                                        contentDescription = if (isAr) "تقليل الأجزاء" else "Decrease segments",
                                        tint = if (preferences.httpDownloadSegments > 2) Color.White else SlateText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Text(
                                text = "${preferences.httpDownloadSegments}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = EmeraldVerified,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                            Surface(
                                shape = CircleShape,
                                color = CinemaSurfaceVariant,
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = preferences.httpDownloadSegments < 16) {
                                        viewModel.setHttpDownloadSegments((preferences.httpDownloadSegments + 2).coerceAtMost(16))
                                    }
                                    .testTag("settings_segments_plus_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.Add,
                                        contentDescription = if (isAr) "زيادة الأجزاء" else "Increase segments",
                                        tint = if (preferences.httpDownloadSegments < 16) Color.White else SlateText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.5f))

                    // 3) Max Concurrent Downloads (1..6)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isAr) "التنزيلات المتزامنة (1–6)" else "Concurrent Downloads (1–6)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isAr) "عدد الملفات التي تنزل معاً في نفس الوقت" else "Files downloaded simultaneously",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = CinemaSurfaceVariant,
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = preferences.maxConcurrentDownloads > 1) {
                                        viewModel.setMaxConcurrentDownloads(preferences.maxConcurrentDownloads - 1)
                                    }
                                    .testTag("settings_concurrency_minus_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.Remove,
                                        contentDescription = if (isAr) "تقليل" else "Decrease",
                                        tint = if (preferences.maxConcurrentDownloads > 1) Color.White else SlateText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Text(
                                text = "${preferences.maxConcurrentDownloads}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = CyanAccent,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                            Surface(
                                shape = CircleShape,
                                color = CinemaSurfaceVariant,
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = preferences.maxConcurrentDownloads < 6) {
                                        viewModel.setMaxConcurrentDownloads(preferences.maxConcurrentDownloads + 1)
                                    }
                                    .testTag("settings_concurrency_plus_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Filled.Add,
                                        contentDescription = if (isAr) "زيادة" else "Increase",
                                        tint = if (preferences.maxConcurrentDownloads < 6) Color.White else SlateText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = GlassBorder.copy(alpha = 0.5f))

                    // 4) Download Save Folder & Write Access Status
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = if (needsStorageSetup) Icons.Filled.Warning else Icons.Filled.FolderOpen,
                            contentDescription = null,
                            tint = if (needsStorageSetup) AmberWarning else CyanAccent,
                            modifier = Modifier.size(22.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isAr) "مجلد حفظ التنزيلات" else "Download Save Folder",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = folderLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = when (storageStatus) {
                                    StorageAccessStatus.CUSTOM_PERMISSION_REVOKED ->
                                        if (isAr) "صلاحية الكتابة ملغاة — أعد اختيار المجلد" else "Write permission revoked — re-select folder"
                                    StorageAccessStatus.NEEDS_SETUP ->
                                        if (isAr) "غير مؤكد — اختر مجلداً أو اعتمد الافتراضي" else "Unconfirmed — pick folder or confirm default"
                                    StorageAccessStatus.READY_CUSTOM_SAF ->
                                        if (isAr) "✓ صلاحية الكتابة مفعّلة" else "✓ Write access active"
                                    StorageAccessStatus.READY_DEFAULT_MEDIASTORE ->
                                        if (isAr) "✓ جاهز للحفظ التلقائي" else "✓ Default storage ready"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = storageTint
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { downloadFolderPicker.launch(null) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_pick_download_folder_button"),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            border = BorderStroke(1.dp, if (needsStorageSetup) AmberWarning else GlassBorder)
                        ) {
                            Text(
                                text = if (isAr) {
                                    if (needsStorageSetup) "تحديد ومنح الصلاحية" else "تغيير المجلد"
                                } else {
                                    if (needsStorageSetup) "Select & Grant Access" else "Change Folder"
                                },
                                fontSize = 12.sp,
                                color = if (needsStorageSetup) AmberWarning else MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (preferences.customDownloadTreeUri.isNotBlank() || needsStorageSetup) {
                            OutlinedButton(
                                onClick = {
                                    viewModel.resetDownloadFolderToDefault()
                                    Toast.makeText(
                                        context,
                                        if (isAr) "تم اعتماد Downloads/Streamer الافتراضي" else "Default Downloads/Streamer confirmed",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                modifier = Modifier.testTag("settings_default_download_folder_button"),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = if (isAr) "اعتماد الافتراضي" else "Use Default",
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = strings.diagnosticsVersion,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${strings.brandName} v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.userIdentifier,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Text(
                                text = preferences.userId.ifBlank { strings.generating },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Streamer User ID", preferences.userId))
                                Toast.makeText(context, strings.userIdCopied, Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ContentCopy,
                                contentDescription = strings.userIdentifier
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAppLangDialog) {
        AlertDialog(
            onDismissRequest = { showAppLangDialog = false },
            title = { Text(strings.appLanguageTitle) },
            text = {
                Column {
                    listOf("ar" to "العربية (Arabic)", "en" to "English").forEach { (code, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.setAppLanguage(code)
                                    showAppLangDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = preferences.appLanguage == code,
                                onClick = {
                                    viewModel.setAppLanguage(code)
                                    showAppLangDialog = false
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAppLangDialog = false }) { Text(strings.close) }
            }
        )
    }

    if (showSeasonZeroDialog) {
        val isAr = strings.isArabic
        AlertDialog(
            onDismissRequest = { showSeasonZeroDialog = false },
            title = {
                Text(if (isAr) "طريقة عرض الموسم 0 في المسلسلات" else "Season 0 Display in Series")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isAr) {
                            "بعض المسلسلات تحتوي على «الموسم 0» لحلقات إضافية أو خلف الكواليس. اختر كيف يظهر:"
                        } else {
                            "Some TV series include Season 0 for extras/OVAs. Choose how to handle it:"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val options = listOf(
                        "HIDE" to if (isAr) "إخفاء الموسم 0 نهائياً (افتراضي)" else "Hide Season 0 completely (Default)",
                        "SPECIALS_END" to if (isAr) "نقله لآخر القائمة باسم «حلقات خاصة»" else "Move to end as \"Specials\""
                    )
                    options.forEach { (modeKey, label) ->
                        val selected = preferences.seasonZeroMode.equals(modeKey, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.setSeasonZeroMode(modeKey)
                                    showSeasonZeroDialog = false
                                }
                                .padding(vertical = 8.dp)
                                .testTag("season_zero_option_$modeKey"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = {
                                    viewModel.setSeasonZeroMode(modeKey)
                                    showSeasonZeroDialog = false
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSeasonZeroDialog = false }) { Text(strings.close) }
            }
        )
    }

    if (showSubtitleLangDialog) {
        AlertDialog(
            onDismissRequest = { showSubtitleLangDialog = false },
            title = { Text(strings.preferredSubtitleLang) },
            text = {
                Column {
                    AddonPresets.subtitleLanguages.forEach { (code, name) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.setSubtitleLanguage(code)
                                    showSubtitleLangDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = preferences.preferredSubtitleLang == code,
                                onClick = {
                                    viewModel.setSubtitleLanguage(code)
                                    showSubtitleLangDialog = false
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(name, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSubtitleLangDialog = false }) { Text(strings.close) }
            }
        )
    }

    if (showTraktDialog) {
        var username by remember(preferences.traktUsername) { mutableStateOf(preferences.traktUsername) }
        var clientId by remember(preferences.traktClientId) { mutableStateOf(preferences.traktClientId) }
        var accessToken by remember(preferences.traktAccessToken) { mutableStateOf(preferences.traktAccessToken) }

        AlertDialog(
            onDismissRequest = { showTraktDialog = false },
            title = { Text(strings.traktIntegration) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = strings.traktDialogDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text(strings.traktUsernameLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = clientId,
                        onValueChange = { clientId = it },
                        label = { Text(strings.traktClientIdLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = accessToken,
                        onValueChange = { accessToken = it },
                        label = { Text(strings.traktTokenLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    traktMessage?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.saveTrakt(username, clientId, accessToken) }
                ) {
                    Text(strings.saveAndSync)
                }
            },
            dismissButton = {
                TextButton(onClick = { showTraktDialog = false }) { Text(strings.close) }
            }
        )
    }

    if (showSubsourceDialog) {
        val isAr = strings.isArabic
        var keyInput by remember(preferences.subsourceApiKey) { mutableStateOf(preferences.subsourceApiKey) }
        AlertDialog(
            onDismissRequest = { showSubsourceDialog = false },
            title = {
                Text(if (isAr) "إعداد مفتاح SubSource API" else "SubSource API Key")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (isAr) {
                            "أدخل مفتاح SubSource API الخاص بك (من حسابك في subsource.net) ليقوم التطبيق بجلب عشرات الترجمات العربية مع أسماء النسخ تلقائياً داخل المشغل."
                        } else {
                            "Enter your personal SubSource API key from subsource.net to fetch Arabic & English release-matched subtitles directly inside the player."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = {
                            com.streamer.android.ui.util.ExternalPlayerHelper.openWebUrl(
                                context,
                                "https://subsource.net/settings/api"
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Filled.OpenInBrowser,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isAr) "فتح صفحة مفتاح API في SubSource" else "Open SubSource API Settings")
                    }
                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        label = { Text("SubSource API Key") },
                        placeholder = { Text("sk_...") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("subsource_api_key_input")
                    )
                    if (isVerifyingSubsource) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(
                                text = if (isAr) "جاري التحقق من المفتاح..." else "Verifying API key...",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    subsourceMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.saveSubsourceApiKey(keyInput) },
                    enabled = !isVerifyingSubsource
                ) {
                    Text(if (isAr) "حفظ وتحقق" else "Save & Verify")
                }
            },
            dismissButton = {
                Row {
                    if (preferences.subsourceApiKey.isNotBlank()) {
                        TextButton(
                            onClick = {
                                keyInput = ""
                                viewModel.clearSubsourceApiKey()
                            }
                        ) {
                            Text(if (isAr) "مسح" else "Clear", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(onClick = { showSubsourceDialog = false }) {
                        Text(strings.close)
                    }
                }
            }
        )
    }
}

@Composable
private fun SettingsActionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick)
            .testTag(testTag),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.large
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(26.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
