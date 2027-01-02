package com.akhm.app.ui.sheets

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.ui.theme.KhanColors

/**
 * [+] Action sheet containing exactly the six approved entries:
 * Photo, File (PDF/TXT), Create image, Model, Chats, Settings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionSheet(
    imageModeActive: Boolean,
    onDismiss: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
    onToggleCreateImage: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenChats: () -> Unit,
    onOpenSettings: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = KhanColors.SurfaceSheet,
        contentColor = KhanColors.TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        ) {
            SheetActionRow(Icons.Outlined.Image, "Photo", "Attach a photo for vision") {
                onDismiss(); onPickPhoto()
            }
            SheetActionRow(Icons.Outlined.Description, "File (PDF/TXT)", "Attach a PDF or text file") {
                onDismiss(); onPickFile()
            }
            SheetActionRow(
                Icons.Outlined.AutoAwesome,
                if (imageModeActive) "Back to chat" else "Create image",
                if (imageModeActive) "Switch back to text chat" else "Switch to image generation mode"
            ) {
                onDismiss(); onToggleCreateImage()
            }
            SheetActionRow(Icons.Outlined.Memory, "Model", "Switch, import, or manage local models") {
                onDismiss(); onOpenModels()
            }
            SheetActionRow(Icons.Outlined.ChatBubbleOutline, "Chats", "View chat history or start a new chat") {
                onDismiss(); onOpenChats()
            }
            SheetActionRow(Icons.Outlined.Tune, "Settings", "System prompt and thinking settings") {
                onDismiss(); onOpenSettings()
            }
        }
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    label: String,
    accessibilityLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = accessibilityLabel }
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = KhanColors.TextPrimary)
        Spacer(Modifier.width(18.dp))
        Text(text = label, color = KhanColors.TextPrimary, fontSize = 16.sp)
    }
}
