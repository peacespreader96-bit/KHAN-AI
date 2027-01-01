package com.akhm.app.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.akhm.app.R
import com.akhm.app.data.models.ChatAttachment
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.data.models.ThinkingCapability
import com.akhm.app.ui.theme.KhanColors
import com.akhm.app.ui.theme.KhanIcons
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import com.akhm.app.voice.VoiceUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

object ThumbnailCache {
    private val cache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)

    suspend fun load(path: String, maxDim: Int): Bitmap? {
        val key = "$path#$maxDim"
        cache.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            decodeThumbSafe(path, maxDim)?.also { bmp ->
                cache.put(key, bmp)
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }
}

private sealed interface MdBlock {
    data class Code(val lang: String, val code: String) : MdBlock
    data class RichText(val text: AnnotatedString) : MdBlock
}

@Composable
fun ChatTab(
    messages: List<ChatMessage>,
    generating: Boolean,
    llmLoading: Boolean,
    hasActiveModel: Boolean,
    useLanBridge: Boolean,
    streamingFlow: StateFlow<String>,
    inputTextFlow: StateFlow<String>,
    voiceStateFlow: StateFlow<VoiceUiState>,
    expectOpenThink: Boolean,
    thinkingActive: Boolean,
    thinkingCapability: ThinkingCapability,
    imageAutoEnabled: Boolean,
    videoAutoEnabled: Boolean,
    voiceModeEnabled: Boolean,
    activeToolCount: Int,
    lastLatencySec: Float,
    onInputChange: (String) -> Unit,
    attachments: List<ChatAttachment>,
    onRemoveAttachment: (ChatAttachment) -> Unit,
    onOpenAttach: () -> Unit,
    onOpenHub: () -> Unit,
    onOpenTools: () -> Unit,
    onToggleThinking: () -> Unit,
    onToggleImageAuto: () -> Unit,
    onToggleVideoAuto: () -> Unit,
    onToggleVoiceMode: () -> Unit,
    onVoiceMicClick: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onEdit: (ChatMessage) -> Unit,
    onRegenerate: (ChatMessage) -> Unit
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val voiceState by voiceStateFlow.collectAsState()
    var showQuickPopover by remember { mutableStateOf(false) }

    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total <= 2) true
            else {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                (total - 1 - lastVisible) <= 2
            }
        }
    }

    LaunchedEffect(messages.size, generating) {
        val total = listState.layoutInfo.totalItemsCount
        if (total > 0 && isNearBottom && !listState.isScrollInProgress) {
            listState.scrollToItem(total - 1, scrollOffset = 100_000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
    ) {
        if (llmLoading) {
            LinearProgressIndicator(
                color = KhanColors.AccentEmeraldBright,
                trackColor = KhanColors.CardSurface,
                modifier = Modifier.fillMaxWidth().height(2.dp)
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (messages.isEmpty() && !generating) {
                    item(key = "empty_card", contentType = "empty_card") {
                        OledEmptyState(
                            hasActiveModel = hasActiveModel || useLanBridge,
                            useLanBridge = useLanBridge,
                            onChooseModel = onOpenHub
                        )
                    }
                }
                items(
                    items = messages,
                    key = { it.id },
                    contentType = { it.role }
                ) { msg ->
                    val isLastAssistant = msg.role == "assistant" && msg.id == messages.lastOrNull { it.role == "assistant" }?.id
                    MessageBubble(
                        msg = msg,
                        latencySec = if (isLastAssistant) lastLatencySec else 0f,
                        backendLabel = if (useLanBridge) "LAN" else "LOCAL",
                        onCopy = onCopy,
                        onShare = onShare,
                        onEdit = onEdit,
                        onRegenerate = onRegenerate
                    )
                }
                if (generating) {
                    item(key = "streaming_bubble", contentType = "streaming") {
                        StreamingAssistantBubble(
                            streamingFlow = streamingFlow,
                            expectOpenThink = expectOpenThink,
                            thinkingActive = thinkingActive,
                            onTextGrew = {
                                if (isNearBottom && !listState.isScrollInProgress) {
                                    val total = listState.layoutInfo.totalItemsCount
                                    if (total > 0) {
                                        listState.scrollToItem(total - 1, scrollOffset = 100_000)
                                    }
                                }
                            }
                        )
                    }
                }
            }

            if (!isNearBottom && (messages.isNotEmpty() || generating)) {
                SmallFloatingActionButton(
                    onClick = {
                        scope.launch {
                            val total = listState.layoutInfo.totalItemsCount
                            if (total > 0) {
                                listState.animateScrollToItem(total - 1)
                            }
                        }
                    },
                    containerColor = KhanColors.CardSurfaceHigh,
                    contentColor = KhanColors.AccentEmeraldBright,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                ) {
                    Icon(KhanIcons.ArrowDownward, contentDescription = "Jump to latest message")
                }
            }

            // Floating Quick-Actions Popover above Composer (Off Grid tactical style)
            androidx.compose.animation.AnimatedVisibility(
                visible = showQuickPopover,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 12.dp, bottom = 8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = KhanColors.CardSurface,
                    border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                    shadowElevation = 10.dp,
                    modifier = Modifier.width(248.dp)
                ) {
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                        QuickPopoverRow(
                            label = "Image",
                            value = if (imageAutoEnabled) "Auto" else "Off",
                            active = imageAutoEnabled,
                            onClick = onToggleImageAuto
                        )
                        HorizontalDivider(color = KhanColors.HairlineBorder)
                        QuickPopoverRow(
                            label = "Video",
                            value = if (videoAutoEnabled) "Auto" else "Off",
                            active = videoAutoEnabled,
                            onClick = onToggleVideoAuto
                        )
                        HorizontalDivider(color = KhanColors.HairlineBorder)
                        val thinkValue = when (thinkingCapability) {
                            ThinkingCapability.ALWAYS_ON -> "Always"
                            ThinkingCapability.TOGGLEABLE -> if (thinkingActive) "On" else "Off"
                            ThinkingCapability.UNSUPPORTED -> if (thinkingActive) "On" else "Off"
                        }
                        QuickPopoverRow(
                            label = "Thinking",
                            value = thinkValue,
                            active = thinkingActive,
                            onClick = onToggleThinking
                        )
                        HorizontalDivider(color = KhanColors.HairlineBorder)
                        QuickPopoverRow(
                            label = "Tools",
                            value = "$activeToolCount >",
                            active = activeToolCount > 0,
                            onClick = {
                                showQuickPopover = false
                                onOpenTools()
                            }
                        )
                        HorizontalDivider(color = KhanColors.HairlineBorder)
                        QuickPopoverRow(
                            label = "Voice Mode",
                            value = if (voiceModeEnabled) "On" else "Off",
                            active = voiceModeEnabled,
                            onClick = onToggleVoiceMode
                        )
                    }
                }
            }
        }

        // Live Voice Listening Banner
        AnimatedVisibility(visible = voiceState.isListening) {
            Surface(
                color = KhanColors.AccentEmerald.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, KhanColors.AccentEmerald.copy(alpha = 0.45f)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = voiceState.partialTranscript.ifBlank { "Listening (offline preferred)..." },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = KhanColors.AccentEmeraldBright,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "STOP",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = KhanColors.StatusError,
                        modifier = Modifier.clickable { onVoiceMicClick() }.padding(4.dp)
                    )
                }
            }
        }

        if (attachments.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(attachments, key = { "${it.kind}:${it.localPath}:${it.name}" }) { att ->
                    if (att.kind == "IMAGE" && att.localPath.isNotBlank()) {
                        val thumb by produceState<Bitmap?>(initialValue = ThumbnailCache.get("${att.localPath}#160"), att.localPath) {
                            if (value == null) value = ThumbnailCache.load(att.localPath, 160)
                        }
                        Box(modifier = Modifier.size(64.dp)) {
                            if (thumb != null) {
                                Image(
                                    bitmap = thumb!!.asImageBitmap(),
                                    contentDescription = att.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp))
                                )
                            }
                            IconButton(
                                onClick = { onRemoveAttachment(att) },
                                modifier = Modifier.align(Alignment.TopEnd).size(36.dp)
                            ) {
                                Surface(
                                    color = Color.Black.copy(alpha = 0.75f),
                                    shape = CircleShape,
                                    modifier = Modifier.size(22.dp)
                                ) {
                                    Icon(Icons.Default.Close, contentDescription = "Remove attachment", tint = Color.White, modifier = Modifier.padding(3.dp))
                                }
                            }
                        }
                    } else {
                        AssistChip(
                            onClick = { onRemoveAttachment(att) },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = KhanColors.CardSurface,
                                labelColor = KhanColors.TextPrimary
                            ),
                            label = { Text("[${att.kind}] ${att.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove attachment", modifier = Modifier.size(16.dp)) }
                        )
                    }
                }
            }
        }

        ChatComposer(
            inputTextFlow = inputTextFlow,
            hasAttachments = attachments.isNotEmpty(),
            generating = generating,
            isListening = voiceState.isListening,
            popoverOpen = showQuickPopover,
            onInputChange = onInputChange,
            onOpenAttach = {
                showQuickPopover = false
                onOpenAttach()
            },
            onTogglePopover = { showQuickPopover = !showQuickPopover },
            onVoiceMicClick = {
                showQuickPopover = false
                onVoiceMicClick()
            },
            onSend = {
                showQuickPopover = false
                onSend()
            },
            onStop = onStop
        )
    }
}

@Composable
private fun OledEmptyState(
    hasActiveModel: Boolean,
    useLanBridge: Boolean,
    onChooseModel: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 72.dp, bottom = 32.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = KhanColors.CardSurface,
            border = BorderStroke(1.dp, KhanColors.HairlineBorder),
            modifier = Modifier.size(64.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = KhanIcons.Chat,
                    contentDescription = null,
                    tint = KhanColors.AccentEmeraldBright,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
        Text(
            text = if (hasActiveModel) "KHAN-AI Ready" else "No active model",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            color = KhanColors.TextPrimary
        )
        Text(
            text = when {
                useLanBridge -> "Connected via LAN Server Bridge. Ask anything below."
                hasActiveModel -> "Running 100% privately on your device. Text, vision, tools, voice & offline video."
                else -> "Pick a local model or connect a free LAN server to start."
            },
            fontSize = 13.sp,
            color = KhanColors.TextMuted,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(4.dp))
        Button(
            onClick = onChooseModel,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = KhanColors.AccentEmerald.copy(alpha = 0.16f),
                contentColor = KhanColors.AccentEmeraldBright
            ),
            border = BorderStroke(1.dp, KhanColors.AccentEmerald.copy(alpha = 0.55f))
        ) {
            Text(
                text = if (hasActiveModel) "Open Model Hub" else "Choose Model",
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun QuickPopoverRow(
    label: String,
    value: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 44.dp)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = KhanColors.TextPrimary
        )
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            color = if (active) KhanColors.AccentEmeraldBright else KhanColors.TextMuted
        )
    }
}

@Composable
private fun ChatComposer(
    inputTextFlow: StateFlow<String>,
    hasAttachments: Boolean,
    generating: Boolean,
    isListening: Boolean,
    popoverOpen: Boolean,
    onInputChange: (String) -> Unit,
    onOpenAttach: () -> Unit,
    onTogglePopover: () -> Unit,
    onVoiceMicClick: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    val inputText by inputTextFlow.collectAsState()
    val haptics = LocalHapticFeedback.current
    val canSend = inputText.isNotBlank() || hasAttachments

    Surface(
        color = KhanColors.ElevatedSheet,
        border = BorderStroke(1.dp, KhanColors.HairlineBorder),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onOpenAttach,
                enabled = !generating,
                modifier = Modifier.size(42.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = stringResource(R.string.cd_attach_file),
                    tint = KhanColors.TextMuted
                )
            }
            OutlinedTextField(
                value = inputText,
                onValueChange = onInputChange,
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text(
                        text = stringResource(R.string.chat_input_placeholder),
                        color = KhanColors.TextDim,
                        fontSize = 14.sp
                    )
                },
                maxLines = 4,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = KhanColors.AccentEmerald.copy(alpha = 0.6f),
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = KhanColors.CardSurface,
                    unfocusedContainerColor = KhanColors.CardSurface,
                    focusedTextColor = KhanColors.TextPrimary,
                    unfocusedTextColor = KhanColors.TextPrimary,
                    cursorColor = KhanColors.AccentEmeraldBright
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (!generating && canSend) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSend()
                    }
                })
            )
            IconButton(
                onClick = onTogglePopover,
                modifier = Modifier.size(42.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Quick actions",
                    tint = if (popoverOpen) KhanColors.AccentEmeraldBright else KhanColors.TextMuted
                )
            }
            Spacer(Modifier.width(2.dp))
            when {
                generating -> {
                    Surface(
                        color = KhanColors.StatusError.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, KhanColors.StatusError),
                        shape = CircleShape,
                        modifier = Modifier
                            .size(42.dp)
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onStop()
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = KhanIcons.Stop,
                                contentDescription = stringResource(R.string.cd_stop_generation),
                                tint = KhanColors.StatusError,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                canSend -> {
                    Surface(
                        color = KhanColors.AccentEmerald,
                        shape = CircleShape,
                        modifier = Modifier
                            .size(42.dp)
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSend()
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = stringResource(R.string.cd_send_message),
                                tint = KhanColors.OledBlack,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                else -> {
                    Surface(
                        color = if (isListening) KhanColors.AccentEmerald else KhanColors.CardSurfaceHigh,
                        border = BorderStroke(
                            1.dp,
                            if (isListening) KhanColors.AccentEmeraldBright else KhanColors.HairlineBorder
                        ),
                        shape = CircleShape,
                        modifier = Modifier
                            .size(42.dp)
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onVoiceMicClick()
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = KhanIcons.Mic,
                                contentDescription = if (isListening) "Stop voice input" else "Voice input",
                                tint = if (isListening) KhanColors.OledBlack else KhanColors.TextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamingAssistantBubble(
    streamingFlow: StateFlow<String>,
    expectOpenThink: Boolean,
    thinkingActive: Boolean,
    onTextGrew: suspend () -> Unit
) {
    val raw by streamingFlow.collectAsState()
    var showThink by remember { mutableStateOf(false) }
    val split = remember(raw, expectOpenThink) {
        AkhmValidators.splitThinkingBlocks(raw, expectOpenThink)
    }

    LaunchedEffect(raw.length / 64) {
        onTextGrew()
    }

    // Borderless AI prose floating directly on the OLED dot-matrix grid
    Column(
        modifier = Modifier.fillMaxWidth().padding(end = 16.dp),
        horizontalAlignment = Alignment.Start
    ) {
        if (split.thinking.isNotBlank()) {
            Surface(
                color = KhanColors.CardSurface,
                border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 44.dp)
                    .clickable { showThink = !showThink }
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (split.answer.isBlank()) "Thinking..." else "Thought process",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = KhanColors.AccentEmeraldBright,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = if (showThink) KhanIcons.ExpandLess else KhanIcons.ExpandMore,
                            contentDescription = if (showThink) "Collapse thought process" else "Expand thought process",
                            tint = KhanColors.TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    AnimatedVisibility(visible = showThink) {
                        Text(
                            text = split.thinking,
                            style = MaterialTheme.typography.bodySmall,
                            color = KhanColors.TextMuted,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
            if (split.answer.isNotBlank()) Spacer(Modifier.height(8.dp))
        }
        val waitLabel = if (thinkingActive) "Thinking..." else "Generating..."
        val display = split.answer.ifBlank { if (split.thinking.isBlank()) waitLabel else "" }
        if (display.isNotBlank()) {
            Text(
                text = display,
                color = KhanColors.TextPrimary,
                fontSize = 15.sp,
                lineHeight = 22.sp
            )
        }
    }
}

@Composable
private fun MessageBubble(
    msg: ChatMessage,
    latencySec: Float,
    backendLabel: String,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onEdit: (ChatMessage) -> Unit,
    onRegenerate: (ChatMessage) -> Unit
) {
    val isUser = msg.role == "user"
    var showThink by remember(msg.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        if (isUser) {
            Surface(
                color = KhanColors.CardSurface,
                border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(0.84f)
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    MessageAttachmentsView(msg)
                    if (msg.content.isNotBlank()) {
                        Text(
                            text = msg.content,
                            color = KhanColors.TextPrimary,
                            fontSize = 15.sp,
                            lineHeight = 21.sp
                        )
                    }
                }
            }
        } else {
            // Borderless OLED tactical AI prose
            Column(
                modifier = Modifier.fillMaxWidth().padding(end = 10.dp)
            ) {
                MessageAttachmentsView(msg)
                if (msg.thinking.isNotBlank()) {
                    Surface(
                        color = KhanColors.CardSurface,
                        border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 44.dp)
                            .clickable { showThink = !showThink }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (msg.content.isBlank()) "Thought process (max tokens reached)" else "Thought process",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = KhanColors.AccentEmeraldBright,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (showThink) KhanIcons.ExpandLess else KhanIcons.ExpandMore,
                                    contentDescription = if (showThink) "Collapse thought process" else "Expand thought process",
                                    tint = KhanColors.TextMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            AnimatedVisibility(visible = showThink) {
                                Text(
                                    text = msg.thinking,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = KhanColors.TextMuted,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                    }
                    if (msg.content.isNotBlank()) Spacer(Modifier.height(8.dp))
                }
                if (msg.content.isNotBlank()) {
                    MarkdownMessageText(
                        text = msg.content,
                        onCopyCode = onCopy
                    )
                }
            }
        }

        // Monospace Telemetry + Accessible Actions Row
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (!isUser && msg.tps > 0f) {
                val latStr = if (latencySec > 0.05f) " · ${String.format(Locale.US, "%.1fs", latencySec)}" else ""
                Text(
                    text = "${String.format(Locale.US, "%.1f", msg.tps)} tok/s$latStr · $backendLabel",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = KhanColors.TextMuted,
                    modifier = Modifier.padding(end = 6.dp)
                )
            }
            val copyText = msg.content.ifBlank { msg.thinking }
            IconButton(onClick = { onCopy(copyText) }, modifier = Modifier.size(40.dp)) {
                Icon(
                    KhanIcons.ContentCopy,
                    contentDescription = "Copy message",
                    tint = KhanColors.TextDim,
                    modifier = Modifier.size(16.dp)
                )
            }
            IconButton(onClick = { onShare(copyText) }, modifier = Modifier.size(40.dp)) {
                Icon(
                    Icons.Default.Share,
                    contentDescription = "Share message",
                    tint = KhanColors.TextDim,
                    modifier = Modifier.size(16.dp)
                )
            }
            if (isUser) {
                IconButton(onClick = { onEdit(msg) }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = "Edit and resend",
                        tint = KhanColors.TextDim,
                        modifier = Modifier.size(16.dp)
                    )
                }
            } else {
                IconButton(onClick = { onRegenerate(msg) }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Regenerate reply",
                        tint = KhanColors.TextDim,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageAttachmentsView(msg: ChatMessage) {
    if (msg.imagePaths.isNotEmpty()) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(msg.imagePaths, key = { it }) { path ->
                val exists by produceState<Boolean?>(initialValue = null, path) {
                    value = withContext(Dispatchers.IO) { File(path).exists() }
                }
                if (exists == false) {
                    Surface(
                        color = KhanColors.StatusError.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.padding(vertical = 4.dp)
                    ) {
                        Text(
                            text = "Image file deleted",
                            style = MaterialTheme.typography.labelSmall,
                            color = KhanColors.StatusError,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                } else if (exists == true) {
                    val bmp by produceState<Bitmap?>(initialValue = ThumbnailCache.get("$path#480"), path) {
                        if (value == null) value = ThumbnailCache.load(path, 480)
                    }
                    if (bmp != null) {
                        Image(
                            bitmap = bmp!!.asImageBitmap(),
                            contentDescription = "Attached image",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(160.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    if (msg.attachmentsSummary.isNotBlank() && msg.imagePaths.isEmpty()) {
        Surface(
            color = KhanColors.CardSurfaceHigh,
            shape = RoundedCornerShape(8.dp)
        ) {
            Text(
                text = msg.attachmentsSummary,
                style = MaterialTheme.typography.labelSmall,
                color = KhanColors.AccentEmeraldBright,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun MarkdownMessageText(text: String, onCopyCode: (String) -> Unit) {
    val codeBg = KhanColors.CardSurfaceHigh
    val blocks = remember(text, codeBg) {
        val parts = text.split("```")
        buildList<MdBlock>(parts.size) {
            parts.forEachIndexed { idx, segment ->
                if (idx % 2 == 1) {
                    val firstNewline = segment.indexOf('\n')
                    val lang = if (firstNewline in 1..16) segment.substring(0, firstNewline).trim() else ""
                    val code = if (firstNewline != -1) segment.substring(firstNewline + 1).trimEnd() else segment.trim()
                    add(MdBlock.Code(lang.ifBlank { "code" }, code))
                } else if (segment.isNotBlank()) {
                    val annotated = buildAnnotatedString {
                        val trimmed = segment.trim()
                        var i = 0
                        while (i < trimmed.length) {
                            if (trimmed.startsWith("**", i)) {
                                val end = trimmed.indexOf("**", i + 2)
                                if (end != -1) {
                                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = KhanColors.TextPrimary)) {
                                        append(trimmed.substring(i + 2, end))
                                    }
                                    i = end + 2
                                    continue
                                }
                            }
                            if (trimmed[i] == '`') {
                                val end = trimmed.indexOf('`', i + 1)
                                if (end != -1) {
                                    withStyle(
                                        SpanStyle(
                                            fontFamily = FontFamily.Monospace,
                                            background = codeBg,
                                            color = KhanColors.AccentEmeraldBright
                                        )
                                    ) {
                                        append(trimmed.substring(i + 1, end))
                                    }
                                    i = end + 1
                                    continue
                                }
                            }
                            append(trimmed[i])
                            i++
                        }
                    }
                    add(MdBlock.RichText(annotated))
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Code -> {
                    Surface(
                        color = KhanColors.CardSurface,
                        border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = block.lang,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = KhanColors.AccentEmeraldBright
                                )
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                                        .semantics { contentDescription = "Copy code block" }
                                        .clickable { onCopyCode(block.code) }
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "Copy",
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = KhanColors.AccentEmeraldBright,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = block.code,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                color = KhanColors.TextPrimary,
                                modifier = Modifier.horizontalScroll(rememberScrollState())
                            )
                        }
                    }
                }
                is MdBlock.RichText -> {
                    Text(
                        text = block.text,
                        color = KhanColors.TextPrimary,
                        fontSize = 15.sp,
                        lineHeight = 22.sp
                    )
                }
            }
        }
    }
}

private fun decodeThumbSafe(path: String, maxDim: Int): Bitmap? {
    return try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        val sample = AkhmValidators.computeInSampleSize(opts.outWidth, opts.outHeight, maxDim)
        BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
        )
    } catch (oom: OutOfMemoryError) {
        AkhmLogger.logError("THUMB", "OOM decoding thumbnail $path", oom)
        null
    } catch (t: Throwable) {
        AkhmLogger.logError("THUMB", "Failed decoding thumbnail $path", t)
        null
    }
}

fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("KHAN-AI", text))
}

fun shareText(ctx: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    ctx.startActivity(Intent.createChooser(intent, "Share from KHAN-AI"))
}
