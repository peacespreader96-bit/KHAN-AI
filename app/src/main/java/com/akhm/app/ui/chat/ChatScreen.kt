package com.akhm.app.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.akhm.app.R
import com.akhm.app.data.models.ChatAttachment
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.ui.theme.KhanIcons
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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
    streamingFlow: StateFlow<String>,
    inputTextFlow: StateFlow<String>,
    expectOpenThink: Boolean,
    thinkingActive: Boolean,
    onInputChange: (String) -> Unit,
    attachments: List<ChatAttachment>,
    onRemoveAttachment: (ChatAttachment) -> Unit,
    onOpenAttach: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenModelHub: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onEdit: (ChatMessage) -> Unit,
    onRegenerate: (ChatMessage) -> Unit
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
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

    Column(modifier = Modifier.fillMaxSize()) {
        if (llmLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (messages.isEmpty() && !generating) {
                    item(key = "empty_card", contentType = "empty_card") {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            modifier = Modifier.fillMaxWidth().padding(top = 24.dp)
                        ) {
                            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    stringResource(R.string.chat_empty_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    stringResource(R.string.chat_empty_body),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                if (!hasActiveModel) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = onOpenModelHub) {
                                            Text(stringResource(R.string.menu_model_hub), maxLines = 1, softWrap = false)
                                        }
                                        OutlinedButton(onClick = onOpenModels) {
                                            Text(stringResource(R.string.tab_models), maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                items(
                    items = messages,
                    key = { it.id },
                    contentType = { it.role }
                ) { msg ->
                    MessageBubble(
                        msg = msg,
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
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                ) {
                    Icon(KhanIcons.ArrowDownward, contentDescription = "Jump to latest message")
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
                                    color = Color.Black.copy(alpha = 0.7f),
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.size(22.dp)
                                ) {
                                    Icon(Icons.Default.Close, contentDescription = "Remove attachment", tint = Color.White, modifier = Modifier.padding(3.dp))
                                }
                            }
                        }
                    } else {
                        AssistChip(
                            onClick = { onRemoveAttachment(att) },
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
            onInputChange = onInputChange,
            onOpenAttach = onOpenAttach,
            onSend = onSend,
            onStop = onStop
        )
    }
}

@Composable
private fun ChatComposer(
    inputTextFlow: StateFlow<String>,
    hasAttachments: Boolean,
    generating: Boolean,
    onInputChange: (String) -> Unit,
    onOpenAttach: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    val inputText by inputTextFlow.collectAsState()
    val haptics = LocalHapticFeedback.current
    val canSend = inputText.isNotBlank() || hasAttachments

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onOpenAttach, enabled = !generating) {
            Icon(KhanIcons.AttachFile, contentDescription = stringResource(R.string.cd_attach_file))
        }
        OutlinedTextField(
            value = inputText,
            onValueChange = onInputChange,
            modifier = Modifier.weight(1f),
            placeholder = { Text(stringResource(R.string.chat_input_placeholder)) },
            maxLines = 4,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = {
                if (!generating && canSend) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSend()
                }
            })
        )
        Spacer(Modifier.width(6.dp))
        if (generating) {
            IconButton(onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onStop()
            }) {
                Icon(KhanIcons.Stop, contentDescription = stringResource(R.string.cd_stop_generation), tint = MaterialTheme.colorScheme.error)
            }
        } else {
            IconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSend()
                },
                enabled = canSend
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = stringResource(R.string.cd_send_message),
                    tint = if (canSend) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                )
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

    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                if (split.thinking.isNotBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clickable { showThink = !showThink }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (split.answer.isBlank()) "Thinking..." else "Thought process",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (showThink) KhanIcons.ExpandLess else KhanIcons.ExpandMore,
                                    contentDescription = if (showThink) "Collapse thought process" else "Expand thought process",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            AnimatedVisibility(visible = showThink) {
                                Text(
                                    text = split.thinking,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    Text(text = display, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(
    msg: ChatMessage,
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
        Surface(
            color = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                if (msg.imagePaths.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(msg.imagePaths, key = { it }) { path ->
                            val exists by produceState<Boolean?>(initialValue = null, path) {
                                value = withContext(Dispatchers.IO) { File(path).exists() }
                            }
                            if (exists == false) {
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.padding(vertical = 4.dp)
                                ) {
                                    Text(
                                        text = "Image file deleted",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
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
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = msg.attachmentsSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
                if (msg.thinking.isNotBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clickable { showThink = !showThink }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (msg.content.isBlank()) "Thought process (max tokens reached)" else "Thought process",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (showThink) KhanIcons.ExpandLess else KhanIcons.ExpandMore,
                                    contentDescription = if (showThink) "Collapse thought process" else "Expand thought process",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            AnimatedVisibility(visible = showThink) {
                                Text(
                                    text = msg.thinking,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                    }
                    if (msg.content.isNotBlank()) Spacer(Modifier.height(8.dp))
                }
                if (msg.content.isNotBlank()) {
                    if (isUser) {
                        Text(text = msg.content, style = MaterialTheme.typography.bodyMedium)
                    } else {
                        MarkdownMessageText(
                            text = msg.content,
                            onCopyCode = onCopy
                        )
                    }
                }
                if (msg.tps > 0f) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "${"%.1f".format(msg.tps)} tok/s",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
        // 48dp accessible touch targets
        Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
            val copyText = msg.content.ifBlank { msg.thinking }
            IconButton(onClick = { onCopy(copyText) }, modifier = Modifier.size(48.dp)) {
                Icon(KhanIcons.ContentCopy, contentDescription = "Copy message", modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { onShare(copyText) }, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Default.Share, contentDescription = "Share message", modifier = Modifier.size(18.dp))
            }
            if (isUser) {
                IconButton(onClick = { onEdit(msg) }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit and resend", modifier = Modifier.size(18.dp))
                }
            } else {
                IconButton(onClick = { onRegenerate(msg) }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Regenerate reply", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun MarkdownMessageText(text: String, onCopyCode: (String) -> Unit) {
    val codeBg = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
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
                                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                        append(trimmed.substring(i + 2, end))
                                    }
                                    i = end + 2
                                    continue
                                }
                            }
                            if (trimmed[i] == '`') {
                                val end = trimmed.indexOf('`', i + 1)
                                if (end != -1) {
                                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) {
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

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Code -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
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
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 40.dp)
                                        .semantics { contentDescription = "Copy code block" }
                                        .clickable { onCopyCode(block.code) }
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "Copy",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = block.code,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.horizontalScroll(rememberScrollState())
                            )
                        }
                    }
                }
                is MdBlock.RichText -> {
                    Text(text = block.text, style = MaterialTheme.typography.bodyMedium)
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
