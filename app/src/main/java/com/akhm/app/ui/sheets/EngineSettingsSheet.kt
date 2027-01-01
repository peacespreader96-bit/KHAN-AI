package com.akhm.app.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.AkhmNative
import com.akhm.app.data.models.InferenceSettings
import com.akhm.app.ui.theme.KhanColors
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EngineSettingsSheet(
    settings: InferenceSettings,
    needsReload: Boolean,
    lanConfigured: Boolean,
    totalCores: Int,
    bigCores: Int,
    onDismiss: () -> Unit,
    onUpdateSettings: (InferenceSettings) -> Unit,
    onReloadModel: () -> Unit,
    onOpenSystemPrompt: () -> Unit,
    onOpenLanBridge: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = KhanColors.ElevatedSheet,
        contentColor = KhanColors.TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "ENGINE & SPEED",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    letterSpacing = 1.4.sp,
                    color = KhanColors.TextPrimary
                )
                TextButton(onClick = onDismiss) {
                    Text("Done", color = KhanColors.AccentEmeraldBright, fontWeight = FontWeight.SemiBold)
                }
            }

            // Execution Backend Selector
            Text(
                text = "BACKEND",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = KhanColors.TextMuted
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BackendChip(
                    label = "Local CPU (KleidiAI)",
                    selected = !settings.useLanBridge,
                    modifier = Modifier.weight(1f),
                    onClick = { onUpdateSettings(settings.copy(useLanBridge = false)) }
                )
                BackendChip(
                    label = if (lanConfigured) "LAN Bridge ✓" else "LAN Bridge",
                    selected = settings.useLanBridge,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (lanConfigured) {
                            onUpdateSettings(settings.copy(useLanBridge = true))
                        } else {
                            onOpenLanBridge()
                        }
                    }
                )
            }

            // KV Cache Quantization (F16 / Q8_0 / Q4_0)
            Text(
                text = "KV CACHE QUANT (Q4_0 SAVES ~75% RAM ON OLD PHONES)",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = KhanColors.TextMuted
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    AkhmNative.KV_Q4_0 to "Q4_0 Fast",
                    AkhmNative.KV_Q8_0 to "Q8_0 Bal",
                    AkhmNative.KV_F16 to "F16 Max"
                ).forEach { (mode, label) ->
                    BackendChip(
                        label = label,
                        selected = settings.kvMode == mode,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            onUpdateSettings(settings.copy(kvMode = mode, kvQ8 = mode != AkhmNative.KV_F16))
                        }
                    )
                }
            }

            // Switches Card
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = KhanColors.CardSurface,
                border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    EngineSwitchRow(
                        title = "Flash Attention",
                        subtitle = "Required for Q8_0 / Q4_0 KV cache & lower RAM",
                        checked = settings.flashAttn,
                        onCheckedChange = { onUpdateSettings(settings.copy(flashAttn = it)) }
                    )
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    EngineSwitchRow(
                        title = "Big-Core Thread Pinning",
                        subtitle = "Pin decode to $bigCores fast cores (of $totalCores) via sched_setaffinity",
                        checked = settings.pinBigCores,
                        onCheckedChange = { onUpdateSettings(settings.copy(pinBigCores = it)) }
                    )
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    EngineSwitchRow(
                        title = "Memory-Mapped Weights (mmap)",
                        subtitle = "Instant load & lower RAM pressure on 4-6 GB phones",
                        checked = settings.useMmap,
                        onCheckedChange = { onUpdateSettings(settings.copy(useMmap = it)) }
                    )
                }
            }

            // Context Length Chips
            Text(
                text = "CONTEXT LENGTH: ${settings.nCtx} TOKENS",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = KhanColors.TextMuted
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(2048 to "2K", 4096 to "4K", 8192 to "8K", 16384 to "16K").forEach { (ctxVal, label) ->
                    BackendChip(
                        label = label,
                        selected = settings.nCtx == ctxVal,
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdateSettings(settings.copy(nCtx = ctxVal)) }
                    )
                }
            }

            // Temperature Slider
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("TEMPERATURE", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = KhanColors.TextMuted)
                    Text(
                        String.format(Locale.US, "%.2f", settings.temp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = KhanColors.AccentEmeraldBright
                    )
                }
                Slider(
                    value = settings.temp,
                    onValueChange = { onUpdateSettings(settings.copy(temp = it)) },
                    valueRange = 0f..1.5f,
                    colors = SliderDefaults.colors(
                        thumbColor = KhanColors.AccentEmeraldBright,
                        activeTrackColor = KhanColors.AccentEmerald
                    )
                )
            }

            // Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onOpenSystemPrompt,
                    border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("System Prompt", color = KhanColors.TextPrimary, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = onOpenLanBridge,
                    border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("LAN Bridge", color = KhanColors.TextPrimary, fontSize = 13.sp)
                }
            }

            if (needsReload) {
                Button(
                    onClick = {
                        onReloadModel()
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = KhanColors.AccentEmerald,
                        contentColor = KhanColors.OledBlack
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Apply & Reload Model", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun BackendChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) KhanColors.AccentEmerald.copy(alpha = 0.16f) else KhanColors.CardSurface,
        border = BorderStroke(
            1.dp,
            if (selected) KhanColors.AccentEmeraldBright else KhanColors.HairlineBorder
        ),
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) KhanColors.AccentEmeraldBright else KhanColors.TextPrimary,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            maxLines = 1
        )
    }
}

@Composable
private fun EngineSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = KhanColors.TextPrimary)
            Text(subtitle, fontSize = 11.sp, color = KhanColors.TextMuted)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = KhanColors.OledBlack,
                checkedTrackColor = KhanColors.AccentEmeraldBright
            )
        )
    }
}
