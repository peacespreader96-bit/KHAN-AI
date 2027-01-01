package com.akhm.app.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.data.models.LocalModel
import com.akhm.app.hub.ComputeBackendTag
import com.akhm.app.hub.CuratedHubEntry
import com.akhm.app.hub.HubCatalog
import com.akhm.app.hub.HubModality
import com.akhm.app.ui.theme.KhanColors
import com.akhm.app.ui.theme.KhanIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KhanHubSheet(
    localModels: List<LocalModel>,
    activeModelId: Long?,
    deviceRamGb: Int,
    onDismiss: () -> Unit,
    onSelectLocalModel: (LocalModel) -> Unit,
    onImportLocalFile: () -> Unit,
    onOpenFullHfBrowser: () -> Unit,
    onOpenLanSetup: () -> Unit,
    onQuickDownloadEntry: (CuratedHubEntry) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedModality by remember { mutableStateOf(HubModality.TEXT) }
    var selectedBackend by remember { mutableStateOf(ComputeBackendTag.ALL) }
    var searchQuery by remember { mutableStateOf("") }

    val ggufModels = remember(localModels) { localModels.filter { it.type == "GGUF" } }
    val heroPicks = remember(selectedModality, deviceRamGb) {
        HubCatalog.heroPicksForDevice(selectedModality, deviceRamGb)
    }
    val filteredEntries = remember(selectedModality, selectedBackend, searchQuery) {
        HubCatalog.filterEntries(selectedModality, selectedBackend, searchQuery)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = KhanColors.ElevatedSheet,
        contentColor = KhanColors.TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "KHAN-AI HUB",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    letterSpacing = 1.6.sp,
                    color = KhanColors.TextPrimary
                )
                TextButton(onClick = onDismiss) {
                    Text("Done", color = KhanColors.AccentEmeraldBright, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(8.dp))

            // 5 Modality Pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HubModality.entries.forEach { mod ->
                    val selected = mod == selectedModality
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (selected) KhanColors.AccentEmerald.copy(alpha = 0.14f) else KhanColors.CardSurface,
                        border = BorderStroke(
                            1.dp,
                            if (selected) KhanColors.AccentEmeraldBright else KhanColors.HairlineBorder
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { selectedModality = mod }
                    ) {
                        Text(
                            text = mod.label,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) KhanColors.AccentEmeraldBright else KhanColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Local Installed Models Section (on Text/Vision tabs)
                if (ggufModels.isNotEmpty() && (selectedModality == HubModality.TEXT || selectedModality == HubModality.VISION)) {
                    item {
                        Text(
                            text = "LOCAL MODELS (${ggufModels.size})",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            letterSpacing = 1.sp,
                            color = KhanColors.TextMuted
                        )
                    }
                    items(ggufModels, key = { "local_${it.id}" }) { model ->
                        val isActive = model.id == activeModelId
                        val sizeGb = String.format(java.util.Locale.US, "%.2f GB", model.sizeBytes / (1024.0 * 1024.0 * 1024.0))
                        val estRam = String.format(java.util.Locale.US, "~%.1f GB RAM", (model.sizeBytes / (1024.0 * 1024.0 * 1024.0)) * 1.25 + 0.3)
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isActive) KhanColors.CardSurfaceHigh else KhanColors.CardSurface,
                            border = BorderStroke(
                                1.dp,
                                if (isActive) KhanColors.AccentEmeraldBright else KhanColors.HairlineBorder
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    onSelectLocalModel(model)
                                    onDismiss()
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = model.name.removeSuffix(".gguf"),
                                        color = KhanColors.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = "$sizeGb · $estRam${if (model.mmprojPath.isNotBlank()) " · Vision" else ""}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = KhanColors.TextMuted
                                    )
                                }
                                if (isActive) {
                                    Box(
                                        modifier = Modifier
                                            .size(26.dp)
                                            .background(KhanColors.AccentEmerald.copy(alpha = 0.2f), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Default.Check,
                                            contentDescription = "Active model",
                                            tint = KhanColors.AccentEmeraldBright,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 3-Column FAST / BALANCED / BEST Hero Cards
                if (heroPicks.isNotEmpty()) {
                    item {
                        Text(
                            text = "PICKED FOR YOUR ${deviceRamGb.coerceAtLeast(4)} GB PHONE",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            letterSpacing = 1.sp,
                            color = KhanColors.TextMuted
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            heroPicks.forEach { entry ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = KhanColors.CardSurface,
                                    border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            if (entry.backendTag == ComputeBackendTag.LAN) {
                                                onOpenLanSetup()
                                            } else {
                                                onQuickDownloadEntry(entry)
                                            }
                                        }
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(
                                            text = entry.tier.label,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = KhanColors.TextMuted
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = entry.title,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = KhanColors.TextPrimary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            lineHeight = 16.sp
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "${entry.sizeLabel} · ${entry.backendTag.label}",
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.sp,
                                                color = if (entry.backendTag == ComputeBackendTag.GPU || entry.backendTag == ComputeBackendTag.NPU) {
                                                    KhanColors.AccentEmeraldBright
                                                } else KhanColors.TextMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Icon(
                                                KhanIcons.CloudDownload,
                                                contentDescription = "Download ${entry.title}",
                                                tint = KhanColors.TextPrimary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Backend Filter Chips
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            ComputeBackendTag.ALL,
                            ComputeBackendTag.CPU,
                            ComputeBackendTag.GPU,
                            ComputeBackendTag.NPU,
                            ComputeBackendTag.ONE_STEP,
                            ComputeBackendTag.LAN
                        ).forEach { tag ->
                            val active = tag == selectedBackend
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (active) KhanColors.AccentEmerald.copy(alpha = 0.14f) else KhanColors.CardSurface,
                                border = BorderStroke(
                                    1.dp,
                                    if (active) KhanColors.AccentEmeraldBright else KhanColors.HairlineBorder
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { selectedBackend = tag }
                            ) {
                                Text(
                                    text = tag.label,
                                    fontSize = 12.sp,
                                    color = if (active) KhanColors.AccentEmeraldBright else KhanColors.TextMuted,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }

                // Grouped Curated Catalog Card
                if (filteredEntries.isNotEmpty()) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = KhanColors.CardSurface,
                            border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column {
                                filteredEntries.forEachIndexed { idx, entry ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                if (entry.backendTag == ComputeBackendTag.LAN) {
                                                    onOpenLanSetup()
                                                } else {
                                                    onQuickDownloadEntry(entry)
                                                }
                                            }
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "${entry.title} (${entry.backendTag.label})",
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = KhanColors.TextPrimary
                                            )
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                text = "${entry.sizeLabel} · ${entry.quantLabel} · ${entry.subtitle}",
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                                color = KhanColors.TextMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Icon(
                                            KhanIcons.CloudDownload,
                                            contentDescription = "Download ${entry.title}",
                                            tint = KhanColors.AccentEmeraldBright,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    if (idx < filteredEntries.lastIndex) {
                                        HorizontalDivider(color = KhanColors.HairlineBorder, thickness = 1.dp)
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom Search + Import / Full HF Browser Actions
                item {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Filter catalog...", color = KhanColors.TextMuted, fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = KhanColors.TextMuted) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = KhanColors.AccentEmeraldBright,
                            unfocusedBorderColor = KhanColors.HairlineBorder,
                            focusedContainerColor = KhanColors.CardSurface,
                            unfocusedContainerColor = KhanColors.CardSurface,
                            focusedTextColor = KhanColors.TextPrimary,
                            unfocusedTextColor = KhanColors.TextPrimary
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                onDismiss()
                                onImportLocalFile()
                            },
                            border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp), tint = KhanColors.TextPrimary)
                            Spacer(Modifier.width(6.dp))
                            Text("Import GGUF", color = KhanColors.TextPrimary, fontSize = 13.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                onDismiss()
                                onOpenFullHfBrowser()
                            },
                            border = BorderStroke(1.dp, KhanColors.AccentEmeraldBright),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Browse HF Hub →", color = KhanColors.AccentEmeraldBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}
