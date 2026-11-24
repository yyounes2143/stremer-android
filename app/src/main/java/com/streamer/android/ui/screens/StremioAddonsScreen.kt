package com.streamer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamer.android.data.model.AddonPresets
import com.streamer.android.ui.components.BadgePill
import com.streamer.android.ui.i18n.LocalAppStrings
import com.streamer.android.ui.theme.EmeraldContainer
import com.streamer.android.ui.theme.EmeraldVerified
import com.streamer.android.ui.theme.GlassBorder
import com.streamer.android.ui.util.ExternalPlayerHelper
import com.streamer.android.ui.viewmodel.SettingsViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StremioAddonsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic
    val addons by viewModel.installedAddons.collectAsStateWithLifecycle()
    val addonMessage by viewModel.addonMessage.collectAsStateWithLifecycle()
    val isInstalling by viewModel.isInstallingAddon.collectAsStateWithLifecycle()

    var manifestUrlInput by rememberSaveable { mutableStateOf("") }
    // 0 = All, 1 = Torrents/Streams, 2 = Subtitles, 3 = Catalogs
    var selectedCategory by rememberSaveable { mutableIntStateOf(0) }

    val categories = if (isAr) {
        listOf("الكل", "التورنت والبث", "الترجمة", "الكتالوج")
    } else {
        listOf("All", "Torrents", "Subtitles", "Catalogs")
    }

    Scaffold(
        modifier = modifier.testTag("stremio_addons_screen"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = strings.stremioAddonsTitle,
                        fontWeight = FontWeight.Bold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("addons_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = strings.back
                        )
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Custom Stremio URL / stremio:// Installer Card
            item {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, GlassBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Link,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = strings.addAddonUrlTitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = if (isAr) {
                                "الصق أي رابط إضافة Stremio مخصص من المتصفح (يدعم https://.../manifest.json وروابط stremio:// مباشرة)."
                            } else {
                                "Paste any configured Stremio addon link from your browser (supports https://.../manifest.json and stremio:// links)."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = manifestUrlInput,
                            onValueChange = { manifestUrlInput = it },
                            placeholder = { Text("stremio://… أو https://…/manifest.json") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("addon_url_input")
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = {
                                    viewModel.installAddon(manifestUrlInput)
                                    manifestUrlInput = ""
                                },
                                enabled = !isInstalling && manifestUrlInput.isNotBlank(),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("install_addon_button")
                            ) {
                                if (isInstalling) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                } else {
                                    Icon(imageVector = Icons.Filled.Add, contentDescription = null)
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(strings.addBtn)
                            }

                            OutlinedButton(
                                onClick = {
                                    ExternalPlayerHelper.openWebUrl(
                                        context,
                                        "https://stremio-addons.net"
                                    )
                                },
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, GlassBorder),
                                modifier = Modifier.height(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.OpenInBrowser,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(strings.browseCatalogBtn)
                            }
                        }

                        addonMessage?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }

            // Category Filter Bar
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(categories.indices.toList()) { idx ->
                        FilterChip(
                            selected = selectedCategory == idx,
                            onClick = { selectedCategory = idx },
                            label = { Text(categories[idx]) },
                            modifier = Modifier.testTag("addon_category_chip_$idx")
                        )
                    }
                }
            }

            // Installed Addons Section
            val filteredInstalled = addons.filter { addon ->
                when (selectedCategory) {
                    1 -> addon.manifestJson.contains("stream", ignoreCase = true)
                    2 -> addon.manifestJson.contains("subtitles", ignoreCase = true)
                    3 -> addon.manifestJson.contains("catalog", ignoreCase = true)
                    else -> true
                }
            }

            item {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = strings.installedAddonsHeader(filteredInstalled.size),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            itemsIndexed(
                items = filteredInstalled,
                key = { idx, addon -> "installed_${idx}_${addon.manifestUrl}" }
            ) { _, addon ->
                val isSub = addon.manifestJson.contains("subtitles", ignoreCase = true)
                val isStream = addon.manifestJson.contains("stream", ignoreCase = true)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, GlassBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = addon.name,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                BadgePill(
                                    text = "v${addon.version}",
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (isSub) {
                                    BadgePill(
                                        text = if (isAr) "ترجمة" else "Subs",
                                        containerColor = EmeraldContainer,
                                        contentColor = EmeraldVerified
                                    )
                                } else if (isStream) {
                                    BadgePill(
                                        text = if (isAr) "بث" else "Stream",
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                            if (addon.description.isNotBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = addon.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = addon.isEnabled,
                            onCheckedChange = { enabled ->
                                viewModel.toggleAddon(addon.manifestUrl, enabled)
                            }
                        )
                        if (!addon.isBuiltIn) {
                            IconButton(
                                onClick = { viewModel.removeAddon(addon.manifestUrl) },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Delete,
                                    contentDescription = addon.name,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }

            // Streaming / Torrent Addon Presets
            if (selectedCategory == 0 || selectedCategory == 1) {
                item {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = strings.testedStreamingAddons,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }

                itemsIndexed(
                    items = AddonPresets.testedStreamingAddons,
                    key = { idx, preset -> "preset_stream_${idx}_${preset.manifestUrl}" }
                ) { _, preset ->
                    PresetAddonCard(
                        name = preset.name,
                        category = preset.category,
                        description = if (isAr && preset.descriptionAr.isNotBlank()) preset.descriptionAr else preset.description,
                        isInstalled = addons.any { it.manifestUrl == preset.manifestUrl || it.name.equals(preset.name, ignoreCase = true) },
                        onInstall = { viewModel.installAddon(preset.manifestUrl) },
                        onConfigure = { ExternalPlayerHelper.openWebUrl(context, preset.configureUrl) }
                    )
                }
            }

            // Subtitle Addon Presets (OpenSubtitles v3, SubDL, SubSource)
            if (selectedCategory == 0 || selectedCategory == 2) {
                item {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Subtitles,
                            contentDescription = null,
                            tint = EmeraldVerified
                        )
                        Text(
                            text = if (isAr) "إضافات الترجمة العربية والعالمية" else "Subtitle Addons",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onBackground
                        )
                    }
                }

                itemsIndexed(
                    items = AddonPresets.testedSubtitleAddons,
                    key = { idx, preset -> "preset_sub_${idx}_${preset.manifestUrl}" }
                ) { _, preset ->
                    PresetAddonCard(
                        name = preset.name,
                        category = if (isAr) "ترجمة" else preset.category,
                        description = if (isAr && preset.descriptionAr.isNotBlank()) preset.descriptionAr else preset.description,
                        isInstalled = addons.any { it.manifestUrl == preset.manifestUrl || it.name.contains(preset.name.substringBefore(" "), ignoreCase = true) },
                        onInstall = { viewModel.installAddon(preset.manifestUrl) },
                        onConfigure = { ExternalPlayerHelper.openWebUrl(context, preset.configureUrl) }
                    )
                }
            }

            // Catalog Addon Presets (Cinemeta, TMDB, Anime Kitsu)
            if (selectedCategory == 0 || selectedCategory == 3) {
                item {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = strings.testedCatalogAddons,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }

                itemsIndexed(
                    items = AddonPresets.testedCatalogAddons,
                    key = { idx, preset -> "preset_cat_${idx}_${preset.manifestUrl}" }
                ) { _, preset ->
                    PresetAddonCard(
                        name = preset.name,
                        category = if (isAr) "كتالوج" else preset.category,
                        description = if (isAr && preset.descriptionAr.isNotBlank()) preset.descriptionAr else preset.description,
                        isInstalled = addons.any { it.manifestUrl == preset.manifestUrl },
                        onInstall = { viewModel.installAddon(preset.manifestUrl) },
                        onConfigure = { ExternalPlayerHelper.openWebUrl(context, preset.configureUrl) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetAddonCard(
    name: String,
    category: String,
    description: String,
    isInstalled: Boolean,
    onInstall: () -> Unit,
    onConfigure: () -> Unit
) {
    val strings = LocalAppStrings.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, GlassBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                BadgePill(
                    text = category,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.secondary
                )
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onInstall,
                    enabled = !isInstalled,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(42.dp)
                ) {
                    if (isInstalled) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    Text(if (isInstalled) strings.installed else strings.quickInstall)
                }
                OutlinedButton(
                    onClick = onConfigure,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, GlassBorder),
                    modifier = Modifier.height(42.dp)
                ) {
                    Text(strings.configure)
                }
            }
        }
    }
}
