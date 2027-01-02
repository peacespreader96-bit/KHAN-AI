package com.akhm.app.ui.sheets

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.data.models.InferenceSettings
import com.akhm.app.ui.theme.KhanColors

/**
 * Settings sheet: System Prompt, and Thinking toggle (shown ONLY if the active model supports it; off by default).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: InferenceSettings,
    modelSupportsThinking: Boolean,
    onDismiss: () -> Unit,
    onSave: (InferenceSettings) -> Unit
) {
    var systemPrompt by remember(settings) { mutableStateOf(settings.systemPrompt) }
    var enableThinking by remember(settings) { mutableStateOf(settings.enableThinking) }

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
            Text("Settings", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = KhanColors.TextPrimary)
            Spacer(Modifier.height(14.dp))

            OutlinedTextField(
                value = systemPrompt,
                onValueChange = { systemPrompt = it },
                label = { Text("System Prompt") },
                placeholder = { Text("Optional instructions for the model") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth()
            )

            if (modelSupportsThinking) {
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Thinking", color = KhanColors.TextPrimary, fontSize = 15.sp)
                        Text("Show step-by-step reasoning before answering", color = KhanColors.TextSecondary, fontSize = 12.sp)
                    }
                    Switch(
                        checked = enableThinking,
                        onCheckedChange = { enableThinking = it },
                        modifier = Modifier.semantics { contentDescription = "Toggle thinking mode" }
                    )
                }
            }

            Spacer(Modifier.height(18.dp))
            Button(
                onClick = {
                    onSave(settings.copy(systemPrompt = systemPrompt.trim(), enableThinking = enableThinking))
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = KhanColors.Accent,
                    contentColor = KhanColors.BgOled
                ),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text("Save", fontWeight = FontWeight.Medium)
            }
        }
    }
}
