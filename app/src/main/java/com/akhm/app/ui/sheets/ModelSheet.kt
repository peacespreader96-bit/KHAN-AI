package com.akhm.app.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.data.models.DiffusionMode
import com.akhm.app.data.models.DiffusionProfile
import com.akhm.app.data.models.LocalModel
import com.akhm.app.ui.theme.KhanColors

/**
 * Model sheet: switch, import (single Import button), delete, pair mmproj, and edit diffusion profile.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSheet(
    models: List<LocalModel>,
    activeLlmPath: String,
    activeSdPath: String,
    onDismiss: () -> Unit,
    onImportModel: () -> Unit,
    onSelectLlm: (LocalModel) -> Unit,
    onSelectSd: (LocalModel) -> Unit,
    onDeleteModel: (LocalModel) -> Unit,
    onPairMmproj: (llmModel: LocalModel, mmprojPath: String) -> Unit,
    onUpdateDiffusionProfile: (sdModel: LocalModel, profile: DiffusionProfile) -> Unit
) {
    var editingSdModel by remember { mutableStateOf<LocalModel?>(null) }
    var pairingLlmModel by remember { mutableStateOf<LocalModel?>(null) }
    val mmprojModels = remember(models) { models.filter { it.type == "MMPROJ" } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = KhanColors.SurfaceSheet,
        contentColor = KhanColors.TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Models", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = KhanColors.TextPrimary)
                Button(
                    onClick = { onDismiss(); onImportModel() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = KhanColors.Accent,
                        contentColor = KhanColors.BgOled
                    ),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import")
                }
            }

            Spacer(Modifier.height(14.dp))

            if (models.isEmpty()) {
                Text(
                    "No models imported yet. Tap Import to add a local GGUF, mmproj, safetensors, or diffusion .zip file.",
                    color = KhanColors.TextSecondary,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(vertical = 16.dp)
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
                ) {
                    items(models, key = { it.id }) { m ->
                        val isActive = (m.type == "GGUF" && m.path == activeLlmPath) ||
                            (m.type == "DIFFUSION" && m.path == activeSdPath)
                        val sizeMb = (m.sizeBytes / (1024L * 1024L)).coerceAtLeast(1L)
                        val typeBadge = when (m.type) {
                            "GGUF" -> if (m.mmprojPath.isNotBlank()) "LLM + Vision" else "LLM"
                            "MMPROJ" -> "Vision mmproj"
                            "DIFFUSION" -> "Image · ${m.diffusionProfile().mode.label}"
                            else -> m.type
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isActive) KhanColors.AccentMuted else KhanColors.SurfaceElevated)
                                .border(
                                    1.dp,
                                    if (isActive) KhanColors.Accent else KhanColors.BorderSubtle,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable(enabled = m.type != "MMPROJ") {
                                    if (m.type == "GGUF") onSelectLlm(m)
                                    else if (m.type == "DIFFUSION") onSelectSd(m)
                                    onDismiss()
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(m.name, color = KhanColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    "$typeBadge · ${sizeMb} MB" + if (m.architecture.isNotBlank()) " · ${m.architecture}" else "",
                                    color = KhanColors.TextSecondary,
                                    fontSize = 12.sp
                                )
                            }

                            if (m.type == "GGUF" && mmprojModels.isNotEmpty()) {
                                IconButton(
                                    onClick = { pairingLlmModel = m },
                                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Pair vision projector for ${m.name}" }
                                ) {
                                    Icon(Icons.Outlined.Visibility, contentDescription = null, tint = KhanColors.TextSecondary)
                                }
                            }
                            if (m.type == "DIFFUSION") {
                                IconButton(
                                    onClick = { editingSdModel = m },
                                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Edit image profile for ${m.name}" }
                                ) {
                                    Icon(Icons.Outlined.Edit, contentDescription = null, tint = KhanColors.TextSecondary)
                                }
                            }
                            IconButton(
                                onClick = { onDeleteModel(m) },
                                modifier = Modifier.size(48.dp).semantics { contentDescription = "Delete ${m.name}" }
                            ) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = null, tint = KhanColors.Error)
                            }
                        }
                    }
                }
            }
        }
    }

    pairingLlmModel?.let { llm ->
        AlertDialog(
            onDismissRequest = { pairingLlmModel = null },
            containerColor = KhanColors.SurfaceSheet,
            title = { Text("Pair Vision Projector", color = KhanColors.TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onPairMmproj(llm, ""); pairingLlmModel = null }) {
                        Text("None (unpair)", color = KhanColors.TextSecondary)
                    }
                    mmprojModels.forEach { proj ->
                        TextButton(onClick = { onPairMmproj(llm, proj.path); pairingLlmModel = null }) {
                            Text(
                                proj.name + if (llm.mmprojPath == proj.path) " (paired)" else "",
                                color = KhanColors.TextPrimary
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pairingLlmModel = null }) { Text("Close") }
            }
        )
    }

    editingSdModel?.let { sd ->
        DiffusionProfileDialog(
            modelName = sd.name,
            initial = sd.diffusionProfile(),
            onDismiss = { editingSdModel = null },
            onSave = { updated ->
                onUpdateDiffusionProfile(sd, updated)
                editingSdModel = null
            }
        )
    }
}

@Composable
fun DiffusionModePickerDialog(
    modelName: String,
    onSelect: (DiffusionMode) -> Unit
) {
    AlertDialog(
        onDismissRequest = { onSelect(DiffusionMode.NORMAL) },
        containerColor = KhanColors.SurfaceSheet,
        title = { Text("Image Model Type", color = KhanColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Distilled image models can look identical to standard ones. Choose the profile for \"$modelName\" (editable anytime in Models):",
                    color = KhanColors.TextSecondary,
                    fontSize = 14.sp
                )
                DiffusionMode.entries.forEach { mode ->
                    Button(
                        onClick = { onSelect(mode) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = KhanColors.SurfaceElevated,
                            contentColor = KhanColors.TextPrimary
                        ),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Text("${mode.label} (${mode.defaultSteps} steps, CFG ${mode.defaultCfg}, ${mode.defaultSampler})")
                    }
                }
            }
        },
        confirmButton = {}
    )
}

@Composable
private fun DiffusionProfileDialog(
    modelName: String,
    initial: DiffusionProfile,
    onDismiss: () -> Unit,
    onSave: (DiffusionProfile) -> Unit
) {
    var mode by remember { mutableStateOf(initial.mode) }
    var sizeText by remember { mutableStateOf(initial.width.toString()) }
    var stepsText by remember { mutableStateOf(initial.steps.toString()) }
    var cfgText by remember { mutableStateOf(initial.cfgScale.toString()) }
    var samplerText by remember { mutableStateOf(initial.sampler) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = KhanColors.SurfaceSheet,
        title = { Text("Profile: $modelName", color = KhanColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiffusionMode.entries.forEach { m ->
                        FilterChip(
                            selected = mode == m,
                            onClick = {
                                mode = m
                                stepsText = m.defaultSteps.toString()
                                cfgText = m.defaultCfg.toString()
                                samplerText = m.defaultSampler
                            },
                            label = { Text(m.label) }
                        )
                    }
                }
                OutlinedTextField(value = sizeText, onValueChange = { sizeText = it }, label = { Text("Size (px, e.g. 512)") }, singleLine = true)
                OutlinedTextField(value = stepsText, onValueChange = { stepsText = it }, label = { Text("Steps") }, singleLine = true)
                OutlinedTextField(value = cfgText, onValueChange = { cfgText = it }, label = { Text("CFG Scale") }, singleLine = true)
                OutlinedTextField(value = samplerText, onValueChange = { samplerText = it }, label = { Text("Sampler") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val sz = (sizeText.toIntOrNull() ?: 512).coerceIn(256, 1024)
                val st = (stepsText.toIntOrNull() ?: mode.defaultSteps).coerceIn(1, 50)
                val cfg = (cfgText.toFloatOrNull() ?: mode.defaultCfg).coerceIn(0.5f, 20f)
                onSave(
                    initial.copy(
                        width = sz,
                        height = sz,
                        steps = st,
                        cfgScale = cfg,
                        sampler = samplerText.trim().ifBlank { mode.defaultSampler },
                        mode = mode
                    )
                )
            }) { Text("Save", color = KhanColors.Accent) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = KhanColors.TextSecondary) }
        }
    )
}
