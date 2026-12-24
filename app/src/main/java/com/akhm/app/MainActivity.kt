package com.akhm.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

private object ThumbnailCache {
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

class MainActivity : ComponentActivity() {
    private lateinit var core: AkhmCore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        core = AkhmCore(applicationContext)
        setContent {
            AkhmTheme {
                AkhmApp(core = core)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            ThumbnailCache.clear()
        }
        if (::core.isInitialized) {
            core.trimMemory(level)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && ::core.isInitialized) {
            core.shutdownAsync()
        }
    }
}

@Composable
private fun AkhmTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark -> dynamicDarkColorScheme(ctx)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !dark -> dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = Color(0xFF2DD4BF), secondary = Color(0xFF60A5FA))
        else -> lightColorScheme(primary = Color(0xFF0F766E), secondary = Color(0xFF1D4ED8))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AkhmApp(core: AkhmCore) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    var tab by remember { mutableIntStateOf(0) }
    var settings by remember { mutableStateOf(InferenceSettings()) }
    var settingsLoaded by remember { mutableStateOf(false) }
    var deviceHealth by remember {
        mutableStateOf(
            DeviceHealth(
                socLabel = "...",
                bigCoreCount = 2,
                totalCores = 8,
                availRamMb = 0L,
                lowMemThresholdMb = 0L,
                totalRamMb = 0L,
                thermalStatus = 0,
                thermalHeadroom = Float.NaN,
                thermalLabel = "Checking...",
                thermalThrottled = false
            )
        )
    }
    var logPreview by remember { mutableStateOf("") }

    var conversations by remember { mutableStateOf<List<Conversation>>(emptyList()) }
    var activeConvId by remember { mutableLongStateOf(-1L) }
    var messages by remember { mutableStateOf<List<ChatMessage>>(emptyList()) }
    var models by remember { mutableStateOf<List<LocalModel>>(emptyList()) }

    var activeLlm by remember { mutableStateOf<LocalModel?>(null) }
    var hasVision by remember { mutableStateOf(false) }
    var supportsThinking by remember { mutableStateOf(false) }
    var thinkingStyle by remember { mutableStateOf("NONE") }
    var lastMetrics by remember { mutableStateOf<InferenceMetrics?>(null) }
    var llmLoading by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }
    var activeGenId by remember { mutableLongStateOf(0L) }
    val streamingFlow = remember { MutableStateFlow("") }

    var inputText by remember { mutableStateOf("") }
    var pendingAttachments by remember { mutableStateOf<List<ChatAttachment>>(emptyList()) }
    var showAttachSheet by remember { mutableStateOf(false) }
    var showModelPicker by remember { mutableStateOf(false) }

    var pendingImportType by remember { mutableStateOf("GGUF") }
    var pendingAttachKind by remember { mutableStateOf("TXT") }

    // Off-main-thread initial hydration (zero cold-start SQLite/disk stalls on UI thread)
    LaunchedEffect(Unit) {
        val loadedSettings = withContext(Dispatchers.IO) { core.loadSettings() }
        settings = loadedSettings
        settingsLoaded = true

        val (convs, convId, msgs, mdls, health) = withContext(Dispatchers.IO) {
            var cList = core.db.listConversations()
            val cid = cList.firstOrNull()?.id ?: core.db.createConversation("New Chat").also {
                cList = core.db.listConversations()
            }
            val mList = core.db.listMessages(cid)
            val mdlList = core.db.listModels()
            val h = core.inspectDeviceHealth()
            Tuple5(cList, cid, mList, mdlList, h)
        }
        conversations = convs
        activeConvId = convId
        messages = msgs
        models = mdls
        deviceHealth = health
        logPreview = AkhmLogger.readRecentLogs()
    }

    // Debounced off-main-thread settings persistence so slider drags never stutter
    LaunchedEffect(settings, settingsLoaded) {
        if (!settingsLoaded) return@LaunchedEffect
        delay(250L)
        withContext(Dispatchers.IO) { core.saveSettings(settings) }
    }

    fun refreshDbAsync(targetConvId: Long = activeConvId) {
        scope.launch {
            val (convs, cid, msgs, mdls) = withContext(Dispatchers.IO) {
                var cList = core.db.listConversations()
                val resolvedCid = if (cList.any { it.id == targetConvId }) {
                    targetConvId
                } else {
                    cList.firstOrNull()?.id ?: core.db.createConversation("New Chat").also {
                        cList = core.db.listConversations()
                    }
                }
                val mList = core.db.listMessages(resolvedCid)
                val mdlList = core.db.listModels()
                Tuple4(cList, resolvedCid, mList, mdlList)
            }
            conversations = convs
            activeConvId = cid
            messages = msgs
            models = mdls
        }
    }

    fun refreshTelemetryAsync() {
        scope.launch {
            val health = withContext(Dispatchers.IO) { core.inspectDeviceHealth() }
            deviceHealth = health
            logPreview = AkhmLogger.readRecentLogs()
        }
    }

    fun loadLlmModel(model: LocalModel) {
        if (llmLoading || generating) return
        scope.launch {
            llmLoading = true
            val resolvedMmproj = withContext(Dispatchers.IO) { core.resolveMmprojPath(model, models) }
            val ok = core.loadLlm(model, settings, resolvedMmproj)
            llmLoading = false
            if (ok) {
                activeLlm = model
                hasVision = core.activeHasVision
                supportsThinking = core.activeSupportsThinking
                thinkingStyle = core.activeThinkingStyle
                lastMetrics = null
            } else {
                activeLlm = null
                hasVision = false
                supportsThinking = false
                thinkingStyle = "NONE"
                lastMetrics = null
                val err = core.lastNativeError().ifBlank { "Check RAM or file integrity." }
                snackbar.showSnackbar("Failed to load ${model.name}: $err")
            }
            refreshTelemetryAsync()
        }
    }

    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                core.importModelAtomic(uri, pendingImportType).onSuccess {
                    refreshDbAsync()
                }.onFailure { err ->
                    snackbar.showSnackbar(err.message ?: "Import failed.")
                }
            }
        }
    }

    val attachPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                core.prepareAttachment(uri, pendingAttachKind, settings.visionMaxTokens).onSuccess { att ->
                    pendingAttachments = pendingAttachments + att
                }.onFailure { err ->
                    snackbar.showSnackbar(err.message ?: "Attachment failed.")
                }
            }
        }
    }

    fun launchGeneration(historyForGen: List<ChatMessage>, imagePaths: List<String>, convId: Long) {
        if (activeLlm == null) {
            scope.launch { snackbar.showSnackbar("Select or load a GGUF model first.") }
            return
        }
        val genId = core.nextGenId()
        activeGenId = genId
        generating = true
        streamingFlow.value = ""

        scope.launch {
            val utf8Accum = ByteArrayOutputStream(1024)
            var lastUiMs = 0L
            val tps = core.generateLlm(
                genId = genId,
                history = historyForGen,
                settings = settings,
                imagePaths = imagePaths
            ) { chunk ->
                utf8Accum.write(chunk)
                val now = System.currentTimeMillis()
                if (now - lastUiMs >= 50L) {
                    lastUiMs = now
                    if (activeGenId == genId) {
                        streamingFlow.value = utf8Accum.toString("UTF-8")
                    }
                }
            }

            lastMetrics = core.lastMetrics
            val finalRaw = utf8Accum.toString("UTF-8")
            val updatedMsgs = if (tps >= 0f && finalRaw.isNotBlank()) {
                val expectOpen = supportsThinking && settings.enableThinking && core.lastTemplateOpenedThink
                val split = AkhmValidators.splitThinkingBlocks(finalRaw, expectOpen)
                withContext(Dispatchers.IO) {
                    core.db.insertMessage(
                        ChatMessage(
                            conversationId = convId,
                            role = "assistant",
                            content = split.answer.ifBlank { split.thinking },
                            thinking = if (split.answer.isNotBlank()) split.thinking else "",
                            tps = tps
                        )
                    )
                    core.db.listMessages(convId)
                }
            } else {
                null
            }

            generating = false
            streamingFlow.value = ""
            if (tps < 0f) {
                val detail = core.lastNativeError().ifBlank { "Ensure a GGUF model is loaded." }
                snackbar.showSnackbar("Generation error: $detail")
            } else if (finalRaw.isBlank()) {
                snackbar.showSnackbar("Model returned empty output (stopped immediately). Try toggling Think OFF or reloading.")
            } else if (updatedMsgs != null) {
                messages = updatedMsgs
            }
        }
    }

    fun sendUserMessage() {
        val rawText = inputText.trim()
        if (rawText.isEmpty() && pendingAttachments.isEmpty()) return
        if (generating || activeConvId < 0L) return

        val atts = pendingAttachments
        val images = atts.filter { it.kind == "IMAGE" && it.localPath.isNotBlank() }.map { it.localPath }
        val docContext = atts.filter { it.extractedText.isNotBlank() }
            .joinToString("\n\n") { "[Attached ${it.kind}: ${it.name}]\n${it.extractedText}" }
        val summary = atts.joinToString(" • ") { "[${it.kind}] ${it.name}" }

        val displayPrompt = rawText.ifBlank {
            if (images.isNotEmpty()) "Describe this image." else "Summarize the attached file(s)."
        }
        val fullLlmPrompt = buildString {
            if (docContext.isNotBlank()) append(docContext).append("\n\n")
            append(displayPrompt)
        }

        val convId = activeConvId
        val wasEmpty = messages.isEmpty()
        inputText = ""
        pendingAttachments = emptyList()

        scope.launch {
            val (updatedMsgs, updatedConvs) = withContext(Dispatchers.IO) {
                if (wasEmpty) {
                    core.db.updateConversationTitle(convId, displayPrompt.take(40))
                }
                core.db.insertMessage(
                    ChatMessage(
                        conversationId = convId,
                        role = "user",
                        content = displayPrompt,
                        attachmentsSummary = summary,
                        llmPrompt = fullLlmPrompt,
                        imagePaths = images
                    )
                )
                core.db.listMessages(convId) to core.db.listConversations()
            }
            messages = updatedMsgs
            conversations = updatedConvs
            launchGeneration(updatedMsgs, images, convId)
        }
    }

    // Precompute mmproj resolution map once whenever model list changes
    val mmprojByModelId = remember(models) {
        models.filter { it.type == "GGUF" }.associate { m ->
            m.id to core.resolveMmprojPath(m, models)
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet {
                Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("AKHM Chats", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Button(onClick = {
                            scope.launch {
                                val newId = withContext(Dispatchers.IO) { core.db.createConversation("New Chat") }
                                refreshDbAsync(newId)
                                drawerState.close()
                            }
                        }) {
                            Icon(Icons.Default.Add, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("New")
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("System Instructions", style = MaterialTheme.typography.labelLarge)
                        if (settings.systemPrompt.isNotBlank()) {
                            TextButton(onClick = { settings = settings.copy(systemPrompt = "") }) {
                                Text("Clear")
                            }
                        }
                    }
                    OutlinedTextField(
                        value = settings.systemPrompt,
                        onValueChange = { settings = settings.copy(systemPrompt = it) },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 4,
                        placeholder = { Text("Optional: leave blank for raw model behavior") }
                    )
                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(conversations, key = { it.id }) { conv ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        refreshDbAsync(conv.id)
                                        scope.launch { drawerState.close() }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = conv.title,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (conv.id == activeConvId) FontWeight.Bold else FontWeight.Normal,
                                    color = if (conv.id == activeConvId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                IconButton(onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) { core.db.deleteConversation(conv.id) }
                                        refreshDbAsync()
                                    }
                                }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete chat", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                val ggufModels = remember(models) { models.filter { it.type == "GGUF" } }
                TopAppBar(
                    title = {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("AKHM", fontWeight = FontWeight.Bold)
                                if (hasVision) {
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        color = Color(0xFF15803D),
                                        shape = RoundedCornerShape(999.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                Icons.Default.Visibility,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                "Vision",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color.White,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }
                            Box {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { showModelPicker = true }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = when {
                                            llmLoading -> "Loading model..."
                                            activeLlm != null -> activeLlm!!.name
                                            ggufModels.isNotEmpty() -> "Tap to select model"
                                            else -> "Offline Local AI"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Icon(
                                        imageVector = Icons.Default.ArrowDropDown,
                                        contentDescription = "Switch Model",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                DropdownMenu(
                                    expanded = showModelPicker,
                                    onDismissRequest = { showModelPicker = false }
                                ) {
                                    if (ggufModels.isEmpty()) {
                                        DropdownMenuItem(
                                            text = { Text("Import a GGUF in Models tab") },
                                            onClick = {
                                                showModelPicker = false
                                                tab = 1
                                            }
                                        )
                                    } else {
                                        ggufModels.forEach { m ->
                                            val paired = !mmprojByModelId[m.id].isNullOrBlank()
                                            val prefix = if (m.id == activeLlm?.id) "✓ " else ""
                                            val suffix = if (paired) " [VL]" else ""
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = "$prefix${m.name}$suffix",
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        fontWeight = if (m.id == activeLlm?.id) FontWeight.Bold else FontWeight.Normal
                                                    )
                                                },
                                                onClick = {
                                                    showModelPicker = false
                                                    loadLlmModel(m)
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = "Chats & System Instructions")
                        }
                    },
                    actions = {
                        if (activeLlm != null && supportsThinking) {
                            FilterChip(
                                selected = settings.enableThinking,
                                onClick = { settings = settings.copy(enableThinking = !settings.enableThinking) },
                                label = { Text(if (settings.enableThinking) "Think ON" else "Think OFF") },
                                modifier = Modifier.padding(end = 8.dp)
                            )
                        }
                    }
                )
            },
            bottomBar = {
                NavigationBar(modifier = Modifier.navigationBarsPadding()) {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Icon(Icons.AutoMirrored.Filled.Chat, null) }, label = { Text("Chat") })
                    NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.Tune, null) }, label = { Text("Models") })
                    NavigationBarItem(
                        selected = tab == 2,
                        onClick = {
                            tab = 2
                            refreshTelemetryAsync()
                        },
                        icon = { Icon(Icons.Default.Memory, null) },
                        label = { Text("Device") }
                    )
                }
            }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding).imePadding()) {
                when (tab) {
                    0 -> ChatTab(
                        messages = messages,
                        generating = generating,
                        llmLoading = llmLoading,
                        streamingFlow = streamingFlow,
                        expectOpenThink = supportsThinking && settings.enableThinking && core.lastTemplateOpenedThink,
                        thinkingActive = supportsThinking && settings.enableThinking,
                        inputText = inputText,
                        onInputChange = { inputText = it },
                        attachments = pendingAttachments,
                        onRemoveAttachment = { att -> pendingAttachments = pendingAttachments - att },
                        onOpenAttach = { showAttachSheet = true },
                        onSend = { sendUserMessage() },
                        onStop = { core.stopLlm(activeGenId) },
                        onCopy = { copyToClipboard(ctx, it) },
                        onShare = { shareText(ctx, it) },
                        onEdit = { msg ->
                            inputText = msg.content
                            if (msg.imagePaths.isNotEmpty()) {
                                pendingAttachments = msg.imagePaths.map { p ->
                                    ChatAttachment(name = File(p).name, kind = "IMAGE", localPath = p)
                                }
                            }
                            scope.launch {
                                withContext(Dispatchers.IO) { core.db.deleteMessagesFrom(activeConvId, msg.id) }
                                refreshDbAsync()
                            }
                        },
                        onRegenerate = { msg ->
                            if (!generating) {
                                val convId = activeConvId
                                scope.launch {
                                    val updatedHistory = withContext(Dispatchers.IO) {
                                        core.db.deleteMessagesFrom(convId, msg.id)
                                        core.db.listMessages(convId)
                                    }
                                    messages = updatedHistory
                                    val lastImages = updatedHistory.lastOrNull { it.role == "user" }?.imagePaths ?: emptyList()
                                    launchGeneration(updatedHistory, lastImages, convId)
                                }
                            }
                        }
                    )
                    1 -> ModelsTab(
                        models = models,
                        mmprojByModelId = mmprojByModelId,
                        activeLlm = activeLlm,
                        hasVision = hasVision,
                        supportsThinking = supportsThinking,
                        llmLoading = llmLoading,
                        settings = settings,
                        deviceHealth = deviceHealth,
                        onSettingsChange = { settings = it },
                        onImport = { type ->
                            pendingImportType = type
                            modelPicker.launch(arrayOf("*/*"))
                        },
                        onLoadLlm = { model -> loadLlmModel(model) },
                        onPairMmproj = { model, mmprojPath ->
                            scope.launch {
                                val updated = withContext(Dispatchers.IO) {
                                    core.db.updateModelMmproj(model.id, mmprojPath)
                                    core.db.listModels().firstOrNull { it.id == model.id }
                                }
                                refreshDbAsync()
                                if (updated != null && activeLlm?.id == model.id) {
                                    loadLlmModel(updated)
                                }
                            }
                        },
                        onDeleteModel = { model ->
                            if (activeLlm?.id == model.id) {
                                activeLlm = null
                                hasVision = false
                                supportsThinking = false
                                thinkingStyle = "NONE"
                                lastMetrics = null
                                core.shutdownAsync()
                            }
                            scope.launch {
                                withContext(Dispatchers.IO) { core.db.deleteModel(model) }
                                refreshDbAsync()
                            }
                        }
                    )
                    2 -> DeviceGuardTab(
                        health = deviceHealth,
                        thinkingStyle = thinkingStyle,
                        lastMetrics = lastMetrics,
                        logPreview = logPreview,
                        onRefresh = { refreshTelemetryAsync() },
                        onCopyDiag = {
                            val benchStr = lastMetrics?.let { m ->
                                "\nLast Run: TTFT ${"%.0f".format(m.ttftMs)} ms | pp ${"%.1f".format(m.prefillTps)} tok/s | tg ${"%.1f".format(m.decodeTps)} tok/s | KV hit ${m.reusedTokens}/${m.promptTokens}t"
                            }.orEmpty()
                            val report = "SoC: ${deviceHealth.socLabel}\nBig Cores: ${deviceHealth.bigCoreCount}/${deviceHealth.totalCores}\n" +
                                "RAM: ${deviceHealth.availRamMb}/${deviceHealth.totalRamMb} MB (LMKD threshold: ${deviceHealth.lowMemThresholdMb} MB)\n" +
                                "Thermal: ${deviceHealth.thermalLabel}\nThinking: $thinkingStyle$benchStr"
                            copyToClipboard(ctx, report)
                        },
                        onCopyLogs = {
                            val txt = AkhmLogger.readRecentLogs(32_000)
                            copyToClipboard(ctx, txt)
                        },
                        onClearLogs = {
                            AkhmLogger.clearLogs(ctx)
                            logPreview = AkhmLogger.readRecentLogs()
                        }
                    )
                }
            }
        }
    }

    if (showAttachSheet) {
        ModalBottomSheet(onDismissRequest = { showAttachSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Attach to Context", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "IMAGE"
                            attachPicker.launch(arrayOf("image/*"))
                        }
                    ) { Icon(Icons.Default.Image, null); Spacer(Modifier.width(6.dp)); Text("Image") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "PDF"
                            attachPicker.launch(arrayOf("application/pdf"))
                        }
                    ) { Icon(Icons.Default.Description, null); Spacer(Modifier.width(6.dp)); Text("PDF") }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "DOCX"
                            attachPicker.launch(arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "*/*"))
                        }
                    ) { Icon(Icons.Default.Description, null); Spacer(Modifier.width(6.dp)); Text("DOCX") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "TXT"
                            attachPicker.launch(arrayOf("text/*", "*/*"))
                        }
                    ) { Icon(Icons.Default.Description, null); Spacer(Modifier.width(6.dp)); Text("TXT / Code") }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

private data class Tuple4<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
private data class Tuple5<A, B, C, D, E>(val first: A, val second: B, val third: C, val fourth: D, val fifth: E)

@Composable
private fun ChatTab(
    messages: List<ChatMessage>,
    generating: Boolean,
    llmLoading: Boolean,
    streamingFlow: StateFlow<String>,
    expectOpenThink: Boolean,
    thinkingActive: Boolean,
    inputText: String,
    onInputChange: (String) -> Unit,
    attachments: List<ChatAttachment>,
    onRemoveAttachment: (ChatAttachment) -> Unit,
    onOpenAttach: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onEdit: (ChatMessage) -> Unit,
    onRegenerate: (ChatMessage) -> Unit
) {
    val listState = rememberLazyListState()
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
        if (total > 0 && isNearBottom) {
            listState.scrollToItem(total - 1, scrollOffset = 100_000)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (llmLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (messages.isEmpty() && !generating) {
                item(key = "empty_card", contentType = "empty_card") {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth().padding(top = 24.dp)
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Text("Ready for Offline AI", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Tap the model selector at the top to switch GGUF models, use Think ON/OFF when a reasoning model is loaded, or attach images and PDF/DOCX/TXT files.",
                                style = MaterialTheme.typography.bodyMedium
                            )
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
                            if (isNearBottom) {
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
                            Surface(
                                color = Color.Black.copy(alpha = 0.65f),
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(3.dp)
                                    .size(20.dp)
                                    .clickable { onRemoveAttachment(att) }
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Remove", tint = Color.White, modifier = Modifier.padding(2.dp))
                            }
                        }
                    } else {
                        AssistChip(
                            onClick = { onRemoveAttachment(att) },
                            label = { Text("[${att.kind}] ${att.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(16.dp)) }
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onOpenAttach, enabled = !generating) {
                Icon(Icons.Default.AttachFile, contentDescription = "Attach file or image")
            }
            OutlinedTextField(
                value = inputText,
                onValueChange = onInputChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text("Message AKHM...") },
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (!generating) onSend() })
            )
            Spacer(Modifier.width(6.dp))
            if (generating) {
                IconButton(onClick = onStop) {
                    Icon(Icons.Default.Stop, contentDescription = "Stop generation", tint = MaterialTheme.colorScheme.error)
                }
            } else {
                IconButton(onClick = onSend) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = MaterialTheme.colorScheme.primary)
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
                        modifier = Modifier.fillMaxWidth().clickable { showThink = !showThink }
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (split.answer.isBlank()) "Thinking..." else "Thought process",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (showThink) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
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
                // Plain text during active streaming for zero-jank 60fps; full Markdown runs once finalized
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
    val ctx = LocalContext.current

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
                        modifier = Modifier.fillMaxWidth().clickable { showThink = !showThink }
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "Thought process",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (showThink) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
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
                            onCopyCode = { code -> copyToClipboard(ctx, code) }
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
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            IconButton(onClick = { onCopy(msg.content) }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy", modifier = Modifier.size(16.dp))
            }
            IconButton(onClick = { onShare(msg.content) }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Share, contentDescription = "Share", modifier = Modifier.size(16.dp))
            }
            if (isUser) {
                IconButton(onClick = { onEdit(msg) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit & continue", modifier = Modifier.size(16.dp))
                }
            } else {
                IconButton(onClick = { onRegenerate(msg) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Regenerate", modifier = Modifier.size(16.dp))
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
                                Text(
                                    text = "Copy",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clickable { onCopyCode(block.code) }
                                )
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

@Composable
private fun ModelsTab(
    models: List<LocalModel>,
    mmprojByModelId: Map<Long, String>,
    activeLlm: LocalModel?,
    hasVision: Boolean,
    supportsThinking: Boolean,
    llmLoading: Boolean,
    settings: InferenceSettings,
    deviceHealth: DeviceHealth,
    onSettingsChange: (InferenceSettings) -> Unit,
    onImport: (String) -> Unit,
    onLoadLlm: (LocalModel) -> Unit,
    onPairMmproj: (LocalModel, String) -> Unit,
    onDeleteModel: (LocalModel) -> Unit
) {
    val mmprojs = remember(models) { models.filter { it.type == "MMPROJ" } }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("RAM Budget (Adaptive LMKD Guard)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text("${deviceHealth.availRamMb} MB free of ${deviceHealth.totalRamMb} MB total", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                val usedFrac = if (deviceHealth.totalRamMb > 0) 1f - (deviceHealth.availRamMb.toFloat() / deviceHealth.totalRamMb.toFloat()) else 0f
                LinearProgressIndicator(progress = { usedFrac.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onImport("GGUF") }, modifier = Modifier.weight(1f)) { Text("Import GGUF") }
            OutlinedButton(onClick = { onImport("MMPROJ") }, modifier = Modifier.weight(1f)) { Text("Vision mmproj") }
        }

        if (llmLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        Text("Imported Models (${models.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        models.forEach { m ->
            var showPairMenu by remember(m.id) { mutableStateOf(false) }
            val resolvedPath = if (m.type == "GGUF") mmprojByModelId[m.id].orEmpty() else ""
            val pairedName = mmprojs.firstOrNull { it.path == resolvedPath }?.name

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${m.type} • ${m.sizeBytes / (1024 * 1024)} MB", style = MaterialTheme.typography.bodySmall)
                        }
                        if (m.type == "GGUF") {
                            val isActive = activeLlm?.id == m.id
                            TextButton(onClick = { onLoadLlm(m) }, enabled = !llmLoading) {
                                Text(
                                    when {
                                        isActive && hasVision && supportsThinking -> "Loaded + VL + Think"
                                        isActive && hasVision -> "Loaded + VL"
                                        isActive && supportsThinking -> "Loaded + Think"
                                        isActive -> "Reload"
                                        else -> "Load"
                                    }
                                )
                            }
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
                                modifier = Modifier.fillMaxWidth().clickable { showPairMenu = true }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Default.Visibility, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = when {
                                            m.mmprojPath == "NONE" -> "Vision: Disabled (tap to pair)"
                                            pairedName != null && m.mmprojPath.isBlank() -> "Vision (auto): $pairedName"
                                            pairedName != null -> "Vision: $pairedName"
                                            else -> "Vision: None"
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
                                    text = { Text("Disable Vision (Text-Only)") },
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
        Text("Inference Parameters (Auto-Saved)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        LabeledSlider("Temperature", settings.temp, 0.0f..1.5f) { onSettingsChange(settings.copy(temp = it)) }
        LabeledSlider("Top-P", settings.topP, 0.1f..1.0f) { onSettingsChange(settings.copy(topP = it)) }
        LabeledSlider("Top-K", settings.topK.toFloat(), 0f..100f, intFmt = true) { onSettingsChange(settings.copy(topK = it.roundToInt())) }
        LabeledSlider("Repeat Penalty", settings.repeatPenalty, 1.0f..1.5f) { onSettingsChange(settings.copy(repeatPenalty = it)) }
        LabeledSlider("Context Length", settings.nCtx.toFloat(), 1024f..8192f, intFmt = true) { onSettingsChange(settings.copy(nCtx = (it.roundToInt() / 512) * 512)) }
        LabeledSlider("Max Output Tokens", settings.maxTokens.toFloat(), 128f..2048f, intFmt = true) { onSettingsChange(settings.copy(maxTokens = (it.roundToInt() / 64) * 64)) }

        LabeledSwitch("Force KV Cache Q8_0 (Auto >4K / Low RAM)", settings.kvQ8) { onSettingsChange(settings.copy(kvQ8 = it)) }
        LabeledSwitch("Use mmap Fast Loading", settings.useMmap) { onSettingsChange(settings.copy(useMmap = it)) }
        LabeledSwitch(
            label = if (settings.visionMaxTokens <= 256) "Vision Speed Mode (Fast 256 tokens)" else "Vision Speed Mode (Detailed 512 tokens)",
            checked = settings.visionMaxTokens <= 256
        ) { fast ->
            onSettingsChange(settings.copy(visionMaxTokens = if (fast) 256 else 512))
        }
    }
}

@Composable
private fun DeviceGuardTab(
    health: DeviceHealth,
    thinkingStyle: String,
    lastMetrics: InferenceMetrics?,
    logPreview: String,
    onRefresh: () -> Unit,
    onCopyDiag: () -> Unit,
    onCopyLogs: () -> Unit,
    onClearLogs: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Device Guard & Hardware Diagnostics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DiagRow("Chipset / SoC", health.socLabel)
                DiagRow("CPU Cores (Big / Total)", "${health.bigCoreCount} Big / ${health.totalCores} Total")
                DiagRow("Free / Total RAM", "${health.availRamMb} MB / ${health.totalRamMb} MB")
                DiagRow("Thermal Governor", health.thermalLabel)
                if (!health.thermalHeadroom.isNaN() && health.thermalHeadroom > 0f) {
                    DiagRow("Thermal Headroom (10s)", "${"%.2f".format(health.thermalHeadroom)}")
                }
                DiagRow("Thinking Capability", if (thinkingStyle != "NONE") "Supported ($thinkingStyle)" else "None (Standard Model)")
                DiagRow("LLM Engine", if (AkhmNative.llmAvailable) "llama.cpp + KleidiAI + mtmd (ARMv8.2)" else "Unavailable")
                if (lastMetrics != null) {
                    HorizontalDivider()
                    DiagRow("Last TTFT", "${"%.0f".format(lastMetrics.ttftMs)} ms")
                    DiagRow("Prefill / Decode", "${"%.1f".format(lastMetrics.prefillTps)} / ${"%.1f".format(lastMetrics.decodeTps)} tok/s")
                    DiagRow("KV Prefix Reused", "${lastMetrics.reusedTokens} / ${lastMetrics.promptTokens} tokens")
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRefresh, modifier = Modifier.weight(1f)) { Text("Refresh Telemetry") }
            OutlinedButton(onClick = onCopyDiag, modifier = Modifier.weight(1f)) { Text("Copy Report") }
        }

        HorizontalDivider()
        Text("Runtime Logs", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onCopyLogs, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy Logs")
                    }
                    OutlinedButton(onClick = onClearLogs, modifier = Modifier.weight(1f)) {
                        Text("Clear Logs")
                    }
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = logPreview.takeLast(2500).ifBlank { "No logs recorded yet." },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp).horizontalScroll(rememberScrollState())
                    )
                }
            }
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, intFmt: Boolean = false, onChange: (Float) -> Unit) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(if (intFmt) value.roundToInt().toString() else "${"%.2f".format(value)}", fontWeight = FontWeight.SemiBold)
        }
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range)
    }
}

@Composable
private fun LabeledSwitch(label: String, checked: Boolean, enabled: Boolean = true, onToggle: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onToggle, enabled = enabled)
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

private fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("AKHM", text))
}

private fun shareText(ctx: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    ctx.startActivity(Intent.createChooser(intent, "Share from AKHM"))
}
