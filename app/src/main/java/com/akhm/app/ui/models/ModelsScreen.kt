package com.akhm.app.ui.models

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.akhm.app.R
import com.akhm.app.data.models.DeviceHealth
import com.akhm.app.data.models.InferenceSettings
import com.akhm.app.data.models.LocalModel
import com.akhm.app.data.models.RamFitLabel
import com.akhm.app.data.models.ThinkingCapability
import com.akhm.app.ui.theme.KhanIcons
import com.akhm.app.util.AkhmValidators
import kotlin.math.roundToInt

data class ImportProgressState(
    val active: Boolean = false,
    val fileName: String = "",
    val copiedBytes: Long = 0L,
    val totalBytes: Long = -1L
)

@Composable
fun ModelsTab(
    models: List<LocalModel>,
    mmprojByModelId: Map<Long, String>,
    activeLlm: LocalModel?,
    hasVision: Boolean,
    thinkingCapability: ThinkingCapability,
    llmLoading: Boolean,
    needsReload: Boolean,
    governorNotice: String,
    visionWarning: String,
    importProgress: ImportProgressState,
    settings: InferenceSettings,
    deviceHealth: DeviceHealth,
    onSettingsChange: (InferenceSettings) -> Unit,
    onImport: (String) -> Unit,
    onCancelImport: () -> Unit,
    onOpenModelHub: () -> Unit,
    onLoadLlm: (LocalModel) -> Unit,
    onReloadActive: () -> Unit,
    onPairMmproj: (LocalModel, String) -> Unit,
    onRenameModel: (LocalModel, String) -> Unit,
    onDeleteModel: (LocalModel) -> Unit
) {
    val mmprojs = remember(models) { models.filter { it.type == "MMPROJ" } }
    val totalDiskMb = remember(models) { models.sumOf { it.sizeBytes } / (1024L * 1024L) }
    var renamingModel by remember { mutableStateOf<LocalModel?>(null) }
    var renameDraft by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    stringResource(R.string.label_memory_usage),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() }
                )
                Spacer(Modifier.height(4.dp))
                Text("${deviceHealth.availRamMb} MB free of ${deviceHealth.totalRamMb} MB total • Library disk: $totalDiskMb MB", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                val usedFrac = if (deviceHealth.totalRamMb > 0) 1f - (deviceHealth.availRamMb.toFloat() / deviceHealth.totalRamMb.toFloat()) else 0f
                LinearProgressIndicator(progress = { usedFrac.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
        }

        if (governorNotice.isNotBlank()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Text(
                    text = governorNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        if (visionWarning.isNotBlank()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text(
                    text = visionWarning,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        if (needsReload && activeLlm != null) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.reload_to_apply_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onReloadActive, enabled = !llmLoading, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(stringResource(R.string.action_reload), maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        if (importProgress.active) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Importing ${importProgress.fileName}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onCancelImport) { Text("Cancel") }
                    }
                    if (importProgress.totalBytes > 0L) {
                        val frac = (importProgress.copiedBytes.toFloat() / importProgress.totalBytes.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                        Text(
                            "${importProgress.copiedBytes / (1024 * 1024)} / ${importProgress.totalBytes / (1024 * 1024)} MB",
                            style = MaterialTheme.typography.labelSmall
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onImport("GGUF") }, modifier = Modifier.weight(1f), enabled = !importProgress.active, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)) {
                Text(stringResource(R.string.action_import_gguf), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = { onImport("MMPROJ") }, modifier = Modifier.weight(1f), enabled = !importProgress.active, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)) {
                Text(stringResource(R.string.action_import_vision_projector), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }

        OutlinedButton(onClick = onOpenModelHub, modifier = Modifier.fillMaxWidth()) {
            Icon(KhanIcons.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.menu_model_hub))
        }

        if (llmLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        Text(
            "${stringResource(R.string.label_model_library)} (${models.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        if (models.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Text(
                    text = "No models installed yet. Import a local GGUF file or browse the Model Hub.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }

        models.forEach { m ->
            var showPairMenu by remember(m.id) { mutableStateOf(false) }
            val resolvedPath = if (m.type == "GGUF") mmprojByModelId[m.id].orEmpty() else ""
            val pairedModel = mmprojs.firstOrNull { it.path == resolvedPath }
            val ramFit = remember(m.sizeBytes, pairedModel?.sizeBytes, settings.nCtx, settings.kvQ8, deviceHealth.availRamMb) {
                if (m.type == "GGUF") {
                    AkhmValidators.estimateRamFit(
                        modelSizeBytes = m.sizeBytes,
                        mmprojSizeBytes = pairedModel?.sizeBytes ?: 0L,
                        nCtx = settings.nCtx,
                        kvQ8 = settings.kvQ8,
                        availRamMb = deviceHealth.availRamMb,
                        lowMemThresholdMb = deviceHealth.lowMemThresholdMb
                    )
                } else null
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val fitText = ramFit?.let { " • ${it.label.display}" }.orEmpty()
                            Text("${m.type} • ${m.sizeBytes / (1024 * 1024)} MB$fitText", style = MaterialTheme.typography.bodySmall)
                            if (ramFit != null && ramFit.label == RamFitLabel.TOO_LARGE) {
                                Text(
                                    "Est. ${ramFit.totalEstimatedMb} MB vs ${ramFit.availableHeadroomMb} MB headroom",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        if (m.type == "GGUF") {
                            val isActive = activeLlm?.id == m.id
                            val hasThink = thinkingCapability != ThinkingCapability.UNSUPPORTED
                            TextButton(onClick = { onLoadLlm(m) }, enabled = !llmLoading) {
                                Text(
                                    when {
                                        isActive && hasVision && hasThink -> "Active + VL + Think"
                                        isActive && hasVision -> "Active + VL"
                                        isActive && hasThink -> "Active + Think"
                                        isActive -> "Reload"
                                        else -> "Load"
                                    }
                                )
                            }
                        }
                        IconButton(onClick = {
                            renamingModel = m
                            renameDraft = m.name
                        }) {
                            Icon(Icons.Default.Edit, contentDescription = "Rename model")
                        }
                        IconButton(onClick = { onDeleteModel(m) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete model")
                        }
                    }
                    if (m.type == "GGUF" && mmprojs.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Box {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .clickable { showPairMenu = true }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(KhanIcons.Visibility, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = when {
                                            m.mmprojPath == "NONE" -> "Vision Projector: Unpaired (tap to pair)"
                                            pairedModel != null && m.mmprojPath.isBlank() -> "Vision Projector (same repo): ${pairedModel.name}"
                                            pairedModel != null -> "Vision Projector: ${pairedModel.name}"
                                            else -> "Vision Projector: None (tap to pair)"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            DropdownMenu(expanded = showPairMenu, onDismissRequest = { showPairMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Unpair Vision Projector (Text-Only)") },
                                    onClick = {
                                        showPairMenu = false
                                        onPairMmproj(m, "NONE")
                                    }
                                )
                                mmprojs.forEach { mp ->
                                    DropdownMenuItem(
                                        text = { Text(mp.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        onClick = {
                                            showPairMenu = false
                                            onPairMmproj(m, mp.path)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider()
        Text(
            stringResource(R.string.label_inference_settings),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        LabeledSlider("Temperature", settings.temp, 0.0f..1.5f) { onSettingsChange(settings.copy(temp = it)) }
        LabeledSlider("Top-P", settings.topP, 0.1f..1.0f) { onSettingsChange(settings.copy(topP = it)) }
        LabeledSlider("Top-K", settings.topK.toFloat(), 0f..100f, intFmt = true) { onSettingsChange(settings.copy(topK = it.roundToInt())) }
        LabeledSlider("Repeat Penalty", settings.repeatPenalty, 1.0f..1.5f) { onSettingsChange(settings.copy(repeatPenalty = it)) }
        LabeledSlider("Max Output Tokens", settings.maxTokens.toFloat(), 128f..2048f, intFmt = true) { onSettingsChange(settings.copy(maxTokens = (it.roundToInt() / 64) * 64)) }
        LabeledSlider(
            label = if (settings.reasoningBudget <= 0) "Reasoning Budget (Off)" else "Reasoning Budget (${settings.reasoningBudget} tokens)",
            value = settings.reasoningBudget.toFloat(),
            range = 0f..1024f,
            intFmt = true
        ) { onSettingsChange(settings.copy(reasoningBudget = (it.roundToInt() / 64) * 64)) }

        HorizontalDivider()
        Text(
            stringResource(R.string.label_model_configuration),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        Text("Changes below require reloading the Active Model.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LabeledSlider(stringResource(R.string.label_context_length), settings.nCtx.toFloat(), 1024f..8192f, intFmt = true) {
            onSettingsChange(settings.copy(nCtx = (it.roundToInt() / 512) * 512))
        }
        LabeledSwitch("${stringResource(R.string.label_kv_cache)} Q8_0 (Auto >4K / Low RAM)", settings.kvQ8) {
            onSettingsChange(settings.copy(kvQ8 = it))
        }
        LabeledSwitch(stringResource(R.string.label_mmap), settings.useMmap) {
            onSettingsChange(settings.copy(useMmap = it))
        }
        LabeledSwitch(
            label = if (settings.visionMaxTokens <= 256) stringResource(R.string.label_image_detail_standard) else stringResource(R.string.label_image_detail_high),
            checked = settings.visionMaxTokens > 256
        ) { high ->
            onSettingsChange(settings.copy(visionMaxTokens = if (high) 512 else 256))
        }

        HorizontalDivider()
        Text(
            stringResource(R.string.label_performance_settings),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        LabeledSlider(
            label = if (settings.expGenThreads == 0) "${stringResource(R.string.label_cpu_threads)} Decode (Auto)" else "${stringResource(R.string.label_cpu_threads)} Decode (${settings.expGenThreads})",
            value = settings.expGenThreads.toFloat(),
            range = 0f..4f,
            intFmt = true
        ) { onSettingsChange(settings.copy(expGenThreads = it.roundToInt())) }
        LabeledSlider(
            label = if (settings.expBatchThreads == 0) "${stringResource(R.string.label_cpu_threads)} Prefill (Auto)" else "${stringResource(R.string.label_cpu_threads)} Prefill (${settings.expBatchThreads})",
            value = settings.expBatchThreads.toFloat(),
            range = 0f..8f,
            intFmt = true
        ) { onSettingsChange(settings.copy(expBatchThreads = it.roundToInt())) }
        LabeledSlider(
            label = "Thread Poll (${settings.expPoll})",
            value = settings.expPoll.toFloat(),
            range = 0f..50f,
            intFmt = true
        ) { onSettingsChange(settings.copy(expPoll = (it.roundToInt() / 25) * 25)) }
    }

    if (renamingModel != null) {
        AlertDialog(
            onDismissRequest = { renamingModel = null },
            title = { Text("Rename Model") },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it },
                    singleLine = true,
                    label = { Text("Model name") }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val m = renamingModel
                    if (m != null && renameDraft.isNotBlank()) {
                        onRenameModel(m, renameDraft.trim())
                    }
                    renamingModel = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renamingModel = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, intFmt: Boolean = false, onChange: (Float) -> Unit) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(if (intFmt) value.roundToInt().toString() else "${"%.2f".format(value)}", fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
        }
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range)
    }
}

@Composable
private fun LabeledSwitch(label: String, checked: Boolean, enabled: Boolean = true, onToggle: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = onToggle, enabled = enabled)
    }
}
