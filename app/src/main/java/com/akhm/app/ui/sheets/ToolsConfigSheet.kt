package com.akhm.app.ui.sheets

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.net.LanBridgeConfig
import com.akhm.app.tools.KhanToolConfig
import com.akhm.app.ui.theme.KhanColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolsConfigSheet(
    toolConfig: KhanToolConfig,
    onDismiss: () -> Unit,
    onUpdateToolConfig: (KhanToolConfig) -> Unit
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "TOOLS",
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

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = KhanColors.CardSurface,
                border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    ToolToggleRow(
                        title = "Web search  [Wi-Fi]",
                        subtitle = "Looks things up online when today's facts are needed.",
                        checked = toolConfig.webSearch,
                        onCheckedChange = { onUpdateToolConfig(toolConfig.copy(webSearch = it)) }
                    )
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    ToolToggleRow(
                        title = "Calculator",
                        subtitle = "Works out exact math locally instead of guessing.",
                        checked = toolConfig.calculator,
                        onCheckedChange = { onUpdateToolConfig(toolConfig.copy(calculator = it)) }
                    )
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    ToolToggleRow(
                        title = "Date and time",
                        subtitle = "Knows today's date and local timezone offline.",
                        checked = toolConfig.dateTime,
                        onCheckedChange = { onUpdateToolConfig(toolConfig.copy(dateTime = it)) }
                    )
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    ToolToggleRow(
                        title = "Device info",
                        subtitle = "Reports phone RAM, CPU cores, and free storage.",
                        checked = toolConfig.deviceInfo,
                        onCheckedChange = { onUpdateToolConfig(toolConfig.copy(deviceInfo = it)) }
                    )
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    ToolToggleRow(
                        title = "Knowledge base",
                        subtitle = "BM25 search over attached PDF, DOCX, and TXT files.",
                        checked = toolConfig.knowledgeBase,
                        onCheckedChange = { onUpdateToolConfig(toolConfig.copy(knowledgeBase = it)) }
                    )
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    ToolToggleRow(
                        title = "Read a web page  [Wi-Fi]",
                        subtitle = "Reads an HTTPS page you share (SSRF-protected).",
                        checked = toolConfig.readWebPage,
                        onCheckedChange = { onUpdateToolConfig(toolConfig.copy(readWebPage = it)) }
                    )
                }
            }

            Text(
                text = "Fewer tools, faster answers. Two or three is plenty for most chats.",
                fontSize = 12.sp,
                color = KhanColors.TextMuted,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun ToolToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = KhanColors.TextPrimary)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, fontSize = 12.sp, color = KhanColors.TextMuted)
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

@Composable
fun LanBridgeDialog(
    initial: LanBridgeConfig,
    onDismiss: () -> Unit,
    onSave: (LanBridgeConfig, Boolean) -> Unit
) {
    var baseUrl by remember(initial) { mutableStateOf(initial.baseUrl) }
    var modelId by remember(initial) { mutableStateOf(initial.modelId) }
    var apiKey by remember(initial) { mutableStateOf(initial.apiKey) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = KhanColors.ElevatedSheet,
        titleContentColor = KhanColors.TextPrimary,
        textContentColor = KhanColors.TextMuted,
        title = {
            Text("LAN Server Bridge (Free)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Connect to Ollama, LM Studio, or llama-server on your PC/Mac. Use https:// for LAN hosts or http://127.0.0.1:<port> via adb reverse.",
                    fontSize = 12.sp,
                    color = KhanColors.TextMuted
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Server URL", fontSize = 12.sp) },
                    placeholder = { Text("http://127.0.0.1:11434", fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = KhanColors.AccentEmeraldBright,
                        unfocusedBorderColor = KhanColors.HairlineBorder,
                        focusedTextColor = KhanColors.TextPrimary,
                        unfocusedTextColor = KhanColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    label = { Text("Model ID (e.g. qwen3:8b)", fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = KhanColors.AccentEmeraldBright,
                        unfocusedBorderColor = KhanColors.HairlineBorder,
                        focusedTextColor = KhanColors.TextPrimary,
                        unfocusedTextColor = KhanColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key (optional)", fontSize = 12.sp) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = KhanColors.AccentEmeraldBright,
                        unfocusedBorderColor = KhanColors.HairlineBorder,
                        focusedTextColor = KhanColors.TextPrimary,
                        unfocusedTextColor = KhanColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(LanBridgeConfig(baseUrl.trim(), apiKey.trim(), modelId.trim()), true)
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = KhanColors.AccentEmerald,
                    contentColor = KhanColors.OledBlack
                )
            ) {
                Text("Save & Enable", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = KhanColors.TextMuted)
            }
        }
    )
}
