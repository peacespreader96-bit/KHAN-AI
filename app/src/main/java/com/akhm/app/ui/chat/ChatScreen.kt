package com.akhm.app.ui.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.ui.KhanUiState
import com.akhm.app.ui.theme.KhanColors
import java.io.File

/**
 * Single-screen OLED #060908 chat surface.
 * - Zero top bar, zero drawer button, zero bottom nav.
 * - Borderless AI replies, #161A18 user bubbles, inline images (long-press: Save or Share).
 * - Swipe right anywhere on chat (excluding left 36dp Android Back edge) opens Chats.
 * - Bottom bar: [+] [input] [send/stop].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    state: KhanUiState,
    onOpenActionSheet: () -> Unit,
    onOpenChats: () -> Unit,
    onImportModel: () -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onCopySpeedReport: () -> Unit,
    onSaveImage: (String) -> Unit,
    onShareImage: (String) -> Unit,
    onDismissNotice: () -> Unit
) {
    var inputText by remember { mutableStateOf("") }
    var imageActionTarget by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val edgeGuardPx = with(LocalDensity.current) { 36.dp.toPx() }
    val swipeTriggerPx = with(LocalDensity.current) { 72.dp.toPx() }

    LaunchedEffect(state.messages.size, state.streamingPlainText.length) {
        val totalItems = state.messages.size + if (state.isGenerating) 1 else 0
        if (totalItems > 0) {
            listState.scrollToItem(totalItems - 1)
        }
    }

    val hasAnyModel = state.models.any { it.type == "GGUF" || it.type == "DIFFUSION" }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(KhanColors.BgOled)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("Open chat history") {
                        onOpenChats()
                        true
                    }
                )
            }
            .pointerInput(Unit) {
                var startedInEdge = false
                var dragSum = 0f
                var triggered = false
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        startedInEdge = offset.x < edgeGuardPx
                        dragSum = 0f
                        triggered = false
                    },
                    onHorizontalDrag = { _, dragAmount ->
                        if (!startedInEdge && !triggered) {
                            dragSum += dragAmount
                            if (dragSum > swipeTriggerPx) {
                                triggered = true
                                onOpenChats()
                            }
                        }
                    }
                )
            }
    ) {
        // Optional transient notice banner (errors, ChatML fallback, RAM reduction, speed report copied)
        if (state.statusNotice.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(KhanColors.SurfaceElevated)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.statusNotice,
                    color = KhanColors.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onDismissNotice,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Dismiss notice" }
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = null, tint = KhanColors.TextSecondary, modifier = Modifier.size(18.dp))
                }
            }
        }

        // Main chat area
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (!hasAnyModel && state.messages.isEmpty()) {
                // No model: one line and Import
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "No local model imported.",
                        color = KhanColors.TextSecondary,
                        fontSize = 15.sp
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = onImportModel,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = KhanColors.Accent,
                            contentColor = KhanColors.BgOled
                        ),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Import", fontWeight = FontWeight.Medium)
                    }
                }
            } else {
                val lastAssistantIndex = state.messages.indexOfLast { it.role == "assistant" }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(state.messages, key = { _, m -> m.id }) { idx, msg ->
                        if (msg.role == "user") {
                            UserBubble(
                                message = msg,
                                onLongPressImage = { imageActionTarget = it }
                            )
                        } else {
                            AssistantReply(
                                message = msg,
                                isLatest = idx == lastAssistantIndex && !state.isGenerating,
                                onLongPressSpeed = onCopySpeedReport,
                                onLongPressImage = { imageActionTarget = it }
                            )
                        }
                    }

                    if (state.isGenerating) {
                        item(key = "streaming") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                if (state.sdProgressLabel.isNotBlank()) {
                                    Text(
                                        text = state.sdProgressLabel,
                                        color = KhanColors.TextSecondary,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.5.sp
                                    )
                                } else {
                                    // Plain text while streaming; formatted once at the end
                                    Text(
                                        text = state.streamingPlainText.ifBlank { "…" },
                                        color = KhanColors.TextPrimary,
                                        fontSize = 15.5.sp,
                                        lineHeight = 23.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Pending attachment chips
        if (state.pendingAttachments.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(state.pendingAttachments) { idx, att ->
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(KhanColors.SurfaceElevated)
                            .padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(att.name, color = KhanColors.TextPrimary, fontSize = 12.sp)
                        IconButton(
                            onClick = { onRemoveAttachment(idx) },
                            modifier = Modifier.size(40.dp).semantics { contentDescription = "Remove ${att.name}" }
                        ) {
                            Icon(Icons.Outlined.Close, contentDescription = null, tint = KhanColors.TextSecondary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        // Single bottom bar: [+] [input] [send/stop]
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onOpenActionSheet,
                modifier = Modifier
                    .size(48.dp)
                    .semantics { contentDescription = "Open actions menu" }
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = KhanColors.TextPrimary)
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(KhanColors.UserBubble)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (inputText.isEmpty()) {
                    Text(
                        text = if (state.imageMode) "Describe an image…" else "Message",
                        color = KhanColors.TextFaint,
                        fontSize = 15.5.sp
                    )
                }
                BasicTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    textStyle = TextStyle(
                        color = KhanColors.TextPrimary,
                        fontSize = 15.5.sp,
                        lineHeight = 22.sp
                    ),
                    cursorBrush = SolidColor(KhanColors.Accent),
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.width(6.dp))

            val isBusy = state.isGenerating || state.isLoadingModel
            IconButton(
                onClick = {
                    if (isBusy) {
                        onStop()
                    } else if (inputText.isNotBlank() || state.pendingAttachments.isNotEmpty()) {
                        val toSend = inputText
                        inputText = ""
                        onSend(toSend)
                    }
                },
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(if (isBusy) KhanColors.Error else KhanColors.Accent)
                    .semantics { contentDescription = if (isBusy) "Stop" else "Send" }
            ) {
                Icon(
                    imageVector = if (isBusy) Icons.Outlined.Stop else Icons.Outlined.ArrowUpward,
                    contentDescription = null,
                    tint = KhanColors.BgOled
                )
            }
        }
    }

    imageActionTarget?.let { path ->
        AlertDialog(
            onDismissRequest = { imageActionTarget = null },
            containerColor = KhanColors.SurfaceSheet,
            title = { Text("Image", color = KhanColors.TextPrimary) },
            text = { Text("Save to gallery or share this image.", color = KhanColors.TextSecondary) },
            confirmButton = {
                TextButton(onClick = { onSaveImage(path); imageActionTarget = null }) {
                    Text("Save", color = KhanColors.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { onShareImage(path); imageActionTarget = null }) {
                    Text("Share", color = KhanColors.TextPrimary)
                }
            }
        )
    }
}

@Composable
private fun UserBubble(
    message: ChatMessage,
    onLongPressImage: (String) -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Column(
            modifier = Modifier
                .widthIn(max = 310.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(KhanColors.UserBubble)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            message.imagePaths.forEach { path ->
                InlineChatImage(path = path, onLongPress = { onLongPressImage(path) })
                Spacer(Modifier.height(6.dp))
            }
            if (message.content.isNotBlank()) {
                Text(
                    text = message.content,
                    color = KhanColors.TextPrimary,
                    fontSize = 15.5.sp,
                    lineHeight = 22.sp
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AssistantReply(
    message: ChatMessage,
    isLatest: Boolean,
    onLongPressSpeed: () -> Unit,
    onLongPressImage: (String) -> Unit
) {
    var showThinking by remember(message.id) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (message.thinking.isNotBlank()) {
            Text(
                text = if (showThinking) "Hide thinking" else "Show thinking",
                color = KhanColors.TextFaint,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                modifier = Modifier
                    .combinedClickable(onClick = { showThinking = !showThinking })
                    .padding(vertical = 4.dp)
            )
            if (showThinking) {
                Text(
                    text = message.thinking,
                    color = KhanColors.TextSecondary,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
        }

        message.imagePaths.forEach { path ->
            InlineChatImage(path = path, onLongPress = { onLongPressImage(path) })
            Spacer(Modifier.height(8.dp))
        }

        if (message.content.isNotBlank()) {
            val formatted = remember(message.content) { formatSimpleMarkdown(message.content) }
            Text(
                text = formatted,
                color = KhanColors.TextPrimary,
                fontSize = 15.5.sp,
                lineHeight = 23.sp
            )
        }

        // Faint monospace "model · tok/s" under latest reply; long-press copies speed report
        if (isLatest && (message.modelLabel.isNotBlank() || message.tps > 0f)) {
            val footer = if (message.modelLabel.contains("s/step")) {
                message.modelLabel
            } else if (message.tps > 0f) {
                "${message.modelLabel.ifBlank { "local" }} · ${"%.1f".format(message.tps)} tok/s"
            } else {
                message.modelLabel
            }
            Text(
                text = footer,
                color = KhanColors.TextFaint,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .heightIn(min = 28.dp)
                    .semantics {
                        contentDescription = "$footer. Long press to copy speed report."
                        customActions = listOf(
                            CustomAccessibilityAction("Copy speed report") {
                                onLongPressSpeed()
                                true
                            }
                        )
                    }
                    .combinedClickable(
                        onClick = {},
                        onLongClick = onLongPressSpeed
                    )
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InlineChatImage(
    path: String,
    onLongPress: () -> Unit
) {
    val bmp = remember(path) {
        val f = File(path)
        if (!f.exists()) null else runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
    }
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = "Inline image. Long press to save or share.",
            contentScale = ContentScale.FillWidth,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .clip(RoundedCornerShape(12.dp))
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction("Save or share image") {
                            onLongPress()
                            true
                        }
                    )
                }
                .combinedClickable(onClick = {}, onLongClick = onLongPress)
        )
    }
}

/**
 * Lightweight, zero-dependency Markdown formatter applied ONCE after streaming completes.
 * Handles fenced code blocks, inline `code`, **bold**, and *italic*.
 */
private fun formatSimpleMarkdown(raw: String): AnnotatedString = buildAnnotatedString {
    val lines = raw.split('\n')
    var inCode = false
    lines.forEachIndexed { idx, line ->
        if (line.trimStart().startsWith("```")) {
            inCode = !inCode
            if (idx < lines.lastIndex) append('\n')
            return@forEachIndexed
        }
        if (inCode) {
            withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = KhanColors.Accent)) {
                append(line)
            }
        } else {
            appendInlineMarkdown(line)
        }
        if (idx < lines.lastIndex) append('\n')
    }
}

private fun AnnotatedString.Builder.appendInlineMarkdown(line: String) {
    var i = 0
    while (i < line.length) {
        if (line.startsWith("**", i)) {
            val end = line.indexOf("**", i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    append(line.substring(i + 2, end))
                }
                i = end + 2
                continue
            }
        }
        if (line[i] == '`') {
            val end = line.indexOf('`', i + 1)
            if (end > i + 1) {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = KhanColors.Accent)) {
                    append(line.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        if (line[i] == '*' && (i + 1 < line.length && line[i + 1] != '*')) {
            val end = line.indexOf('*', i + 1)
            if (end > i + 1) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(line.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        append(line[i])
        i++
    }
}
