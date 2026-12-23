package com.akhm.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Chat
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
import androidx.compose.material3.SnackbarDuration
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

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

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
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

    var tab by remember { mutableIntStateOf(0) } // 0=Chat, 1=Models, 2=Studio, 3=Device
    var settings by remember { mutableStateOf(core.loadSettings()) }
    var deviceHealth by remember { mutableStateOf(core.inspectDeviceHealth()) }

    var conversations by remember { mutableStateOf(core.db.listConversations()) }
    var activeConvId by remember {
        mutableLongStateOf(conversations.firstOrNull()?.id ?: core.db.createConversation("AKHM Chat"))
    }
    var messages by remember { mutableStateOf(core.db.listMessages(activeConvId)) }
    var models by remember { mutableStateOf(core.db.listModels()) }
    var gallery by remember { mutableStateOf(core.db.listGallery()) }

    var activeLlm by remember { mutableStateOf<LocalModel?>(null) }
    var visionLoaded by remember { mutableStateOf(false) }
    var llmLoading by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }
    var activeGenId by remember { mutableLongStateOf(0L) }
    var streamingRaw by remember { mutableStateOf("") }
    var streamingStartsInThink by remember { mutableStateOf(false) }

    var inputText by remember { mutableStateOf("") }
    var pendingAttachments by remember { mutableStateOf<List<ChatAttachment>>(emptyList()) }
    var showAttachSheet by remember { mutableStateOf(false) }
    var pendingAttachKind by remember { mutableStateOf("TXT") }
    var pendingImportType by remember { mutableStateOf("GGUF") }

    // SD Studio state
    var sdPrompt by remember { mutableStateOf("") }
    var sdNegPrompt by remember { mutableStateOf("blurry, low quality, distorted, extra limbs, watermark") }
    var sdLcmMode by remember { mutableStateOf(true) }
    var sdSteps by remember { mutableIntStateOf(4) }
    var sdCfg by remember { mutableFloatStateOf(1.8f) }
    var sdResIndex by remember { mutableIntStateOf(0) } // 0=512x512, 1=512x768, 2=768x512
    var sdSeed by remember { mutableLongStateOf(42L) }
    var sdRunning by remember { mutableStateOf(false) }
    var sdProgressStep by remember { mutableIntStateOf(0) }
    var sdProgressTotal by remember { mutableIntStateOf(4) }

    fun updateSettings(updated: InferenceSettings) {
        settings = updated
        core.saveSettings(updated)
    }

    fun showToast(msg: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message = msg, duration = SnackbarDuration.Short)
        }
    }

    fun refreshDb() {
        conversations = core.db.listConversations()
        messages = core.db.listMessages(activeConvId)
        models = core.db.listModels()
        gallery = core.db.listGallery()
        deviceHealth = core.inspectDeviceHealth()
    }

    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            showToast("Validating & importing $pendingImportType...")
            val res = if (pendingImportType == "SD_ZIP") {
                core.importSdZipValidated(uri).map { "Imported ${it.size} SD component(s)." }
            } else {
                core.importModelAtomic(uri, pendingImportType).map { "Imported ${it.name}." }
            }
            refreshDb()
            showToast(res.getOrElse { it.message ?: "Import failed." })
        }
    }

    val attachPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = core.extractAttachment(uri, pendingAttachKind)
            res.onSuccess { att ->
                pendingAttachments = pendingAttachments + att
                if (att.kind == "IMAGE" && activeLlm != null && !visionLoaded) {
                    showToast("No Vision mmproj loaded — pair an mmproj in Models & reload GGUF.")
                }
            }.onFailure { err ->
                showToast(err.message ?: "Attachment failed.")
            }
        }
    }

    fun launchGeneration(historyForGen: List<ChatMessage>) {
        val genId = core.nextGenId()
        activeGenId = genId
        generating = true
        streamingRaw = ""
        streamingStartsInThink = false
        scope.launch {
            val buf = ByteArrayOutputStream()
            var lastUiPost = 0L
            var promptInThink = false
            val tps = core.generateLlm(
                genId = genId,
                history = historyForGen,
                settings = settings,
                onPromptPrepared = { startsInThink ->
                    promptInThink = startsInThink
                    scope.launch(Dispatchers.Main) { streamingStartsInThink = startsInThink }
                }
            ) { bytes ->
                synchronized(buf) { buf.write(bytes) }
                val now = System.currentTimeMillis()
                if (now - lastUiPost >= 40L) {
                    lastUiPost = now
                    val snap = synchronized(buf) { buf.toByteArray().toString(Charsets.UTF_8) }
                    scope.launch(Dispatchers.Main) { streamingRaw = snap }
                }
            }
            val finalRaw = synchronized(buf) { buf.toByteArray().toString(Charsets.UTF_8) }
            generating = false
            streamingRaw = ""
            streamingStartsInThink = false
            if (tps < 0f) {
                val err = core.lastLlmError().ifBlank { "ensure a GGUF model is loaded." }
                showToast("Generation error: $err")
            } else if (finalRaw.isNotBlank()) {
                val parsed = AkhmValidators.splitThinkingBlocks(finalRaw, assumeOpenThink = promptInThink)
                val finalAnswer = parsed.answer.ifBlank {
                    if (parsed.thinking.isNotBlank()) "" else finalRaw.trim()
                }
                core.db.insertMessage(
                    ChatMessage(
                        conversationId = activeConvId,
                        role = "assistant",
                        content = finalAnswer,
                        thinking = parsed.thinking,
                        tps = tps
                    )
                )
                refreshDb()
            }
        }
    }

    fun sendUserMessage() {
        val text = inputText.trim()
        if ((text.isEmpty() && pendingAttachments.isEmpty()) || generating) return
        if (activeLlm == null) {
            showToast("Load a GGUF model in the Models tab first.")
            return
        }
        val docAttachments = pendingAttachments.filter { it.extractedText.isNotBlank() }
        val docContext = docAttachments.joinToString("\n\n") { "[Attachment: ${it.name}]\n${it.extractedText}" }
        val images = pendingAttachments.filter { it.kind == "IMAGE" && it.localPath.isNotBlank() }.map { it.localPath }
        val fileSummary = docAttachments.joinToString("\n") { "[${it.kind}] ${it.name}" }
        val displayPrompt = text.ifBlank {
            if (images.isNotEmpty()) "Describe this image." else "Analyze the attached file."
        }

        if (images.isNotEmpty() && !visionLoaded) {
            showToast("Vision mmproj not loaded — answering text-only. Pair mmproj in Models & reload.")
        }

        core.db.insertMessage(
            ChatMessage(
                conversationId = activeConvId,
                role = "user",
                content = displayPrompt,
                attachmentsSummary = fileSummary,
                promptContext = docContext,
                imagePaths = images.joinToString("\n")
            )
        )
        inputText = ""
        pendingAttachments = emptyList()
        refreshDb()
        launchGeneration(core.db.listMessages(activeConvId))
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
                            activeConvId = core.db.createConversation("New Chat")
                            refreshDb()
                            scope.launch { drawerState.close() }
                        }) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("New")
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = settings.systemPrompt,
                        onValueChange = { updateSettings(settings.copy(systemPrompt = it)) },
                        label = { Text("Custom System Prompt") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(conversations, key = { it.id }) { conv ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        activeConvId = conv.id
                                        refreshDb()
                                        scope.launch { drawerState.close() }
                                    }
                                    .padding(vertical = 10.dp, horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    conv.title,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (conv.id == activeConvId) FontWeight.Bold else FontWeight.Normal
                                )
                                IconButton(onClick = {
                                    core.db.deleteConversation(conv.id)
                                    val left = core.db.listConversations()
                                    activeConvId = left.firstOrNull()?.id ?: core.db.createConversation("AKHM Chat")
                                    refreshDb()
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
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("AKHM", fontWeight = FontWeight.Bold)
                                if (visionLoaded) {
                                    Surface(
                                        color = Color(0xFF14532D),
                                        shape = RoundedCornerShape(999.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(Icons.Default.Visibility, contentDescription = null, tint = Color(0xFF86EFAC), modifier = Modifier.size(12.dp))
                                            Text("Vision", style = MaterialTheme.typography.labelSmall, color = Color(0xFF86EFAC), fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                            Text(
                                text = activeLlm?.name ?: "Offline Local AI",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = "Chats & System Prompt")
                        }
                    },
                    actions = {
                        FilterChip(
                            selected = settings.enableThinking,
                            onClick = { updateSettings(settings.copy(enableThinking = !settings.enableThinking)) },
                            label = { Text(if (settings.enableThinking) "Think ON" else "Think OFF") },
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                )
            },
            bottomBar = {
                NavigationBar(modifier = Modifier.navigationBarsPadding()) {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Icon(Icons.Default.Chat, null) }, label = { Text("Chat") })
                    NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.Tune, null) }, label = { Text("Models") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Icon(Icons.Default.AutoAwesome, null) }, label = { Text("Studio") })
                    NavigationBarItem(selected = tab == 3, onClick = { tab = 3; deviceHealth = core.inspectDeviceHealth() }, icon = { Icon(Icons.Default.Memory, null) }, label = { Text("Device") })
                }
            }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding).imePadding()) {
                when (tab) {
                    0 -> ChatTab(
                        messages = messages,
                        generating = generating,
                        streamingRaw = streamingRaw,
                        streamingStartsInThink = streamingStartsInThink,
                        inputText = inputText,
                        onInputChange = { inputText = it },
                        attachments = pendingAttachments,
                        onRemoveAttachment = { att -> pendingAttachments = pendingAttachments - att },
                        onOpenAttach = { showAttachSheet = true },
                        onSend = { sendUserMessage() },
                        onStop = { core.stopLlm(activeGenId) },
                        onCopy = { copyToClipboard(ctx, it); showToast("Copied") },
                        onShare = { shareText(ctx, it) },
                        onEdit = { msg ->
                            inputText = msg.content
                            val restoredImages = msg.imagePathList()
                                .filter { File(it).exists() }
                                .map { path -> ChatAttachment(name = File(path).name, kind = "IMAGE", localPath = path) }
                            if (restoredImages.isNotEmpty()) {
                                pendingAttachments = restoredImages
                            }
                            core.db.deleteMessagesFrom(activeConvId, msg.id)
                            refreshDb()
                        },
                        onRegenerate = { msg ->
                            if (!generating) {
                                core.db.deleteMessagesFrom(activeConvId, msg.id)
                                refreshDb()
                                launchGeneration(core.db.listMessages(activeConvId))
                            }
                        }
                    )
                    1 -> ModelsTab(
                        models = models,
                        activeLlm = activeLlm,
                        visionLoaded = visionLoaded,
                        llmLoading = llmLoading,
                        settings = settings,
                        deviceHealth = deviceHealth,
                        onSettingsChange = { updateSettings(it) },
                        onImport = { type ->
                            pendingImportType = type
                            modelPicker.launch(arrayOf("*/*"))
                        },
                        onPairMmproj = { gguf, mmprojPath ->
                            core.db.updateModelMmproj(gguf.id, mmprojPath)
                            refreshDb()
                            val label = if (mmprojPath.isBlank()) "Auto-detect" else File(mmprojPath).name
                            showToast("Vision mmproj set to $label. Tap Load to apply.")
                        },
                        onLoadLlm = { model ->
                            scope.launch {
                                llmLoading = true
                                val ok = core.loadLlmExclusive(model, settings)
                                llmLoading = false
                                activeLlm = if (ok) model else null
                                visionLoaded = ok && core.isVisionLoaded()
                                deviceHealth = core.inspectDeviceHealth()
                                val status = when {
                                    ok && visionLoaded -> "Loaded ${model.name} (Vision Ready)"
                                    ok -> "Loaded ${model.name} (Text Only)"
                                    else -> "Failed to load ${model.name}"
                                }
                                showToast(status)
                            }
                        },
                        onDeleteModel = { model ->
                            core.db.deleteModel(model.id, model.path)
                            if (activeLlm?.id == model.id) {
                                activeLlm = null
                                visionLoaded = false
                            }
                            refreshDb()
                        }
                    )
                    2 -> StudioTab(
                        models = models,
                        gallery = gallery,
                        prompt = sdPrompt,
                        onPromptChange = { sdPrompt = it },
                        negPrompt = sdNegPrompt,
                        onNegPromptChange = { sdNegPrompt = it },
                        lcmMode = sdLcmMode,
                        onLcmToggle = { enabled ->
                            sdLcmMode = enabled
                            sdSteps = if (enabled) 4 else 20
                            sdCfg = if (enabled) 1.8f else 7.0f
                        },
                        steps = sdSteps,
                        onStepsChange = { sdSteps = it },
                        cfg = sdCfg,
                        onCfgChange = { sdCfg = it },
                        resIndex = sdResIndex,
                        onResChange = { sdResIndex = it },
                        seed = sdSeed,
                        onSeedChange = { sdSeed = it },
                        running = sdRunning,
                        progressStep = sdProgressStep,
                        progressTotal = sdProgressTotal,
                        onGenerate = {
                            val ckpt = models.firstOrNull { it.type == "SD_CHECKPOINT" }
                            if (ckpt == null) {
                                showToast("Import an SD 1.5 .safetensors/.ckpt/.gguf or ZIP in Models first.")
                                return@StudioTab
                            }
                            val vae = models.firstOrNull { it.type == "SD_VAE" }?.path.orEmpty()
                            val taesd = if (sdLcmMode) models.firstOrNull { it.type == "SD_TAESD" }?.path.orEmpty() else ""
                            val lora = models.firstOrNull { it.type == "SD_LORA" }?.path.orEmpty()
                            val (w, h) = when (sdResIndex) {
                                1 -> 512 to 768
                                2 -> 768 to 512
                                else -> 512 to 512
                            }
                            sdRunning = true
                            sdProgressStep = 0
                            sdProgressTotal = sdSteps
                            scope.launch {
                                val res = core.generateSdImageExclusive(
                                    checkpointPath = ckpt.path,
                                    vaePath = vae,
                                    taesdPath = taesd,
                                    loraPath = lora,
                                    loraStrength = 0.8f,
                                    prompt = sdPrompt.trim(),
                                    negativePrompt = sdNegPrompt.trim(),
                                    width = w,
                                    height = h,
                                    steps = sdSteps,
                                    cfgScale = sdCfg,
                                    seed = sdSeed,
                                    samplerMethod = if (sdLcmMode) "lcm" else "euler_a"
                                ) { s, t ->
                                    scope.launch(Dispatchers.Main) {
                                        sdProgressStep = s
                                        sdProgressTotal = t.coerceAtLeast(1)
                                    }
                                }
                                sdRunning = false
                                activeLlm = null
                                visionLoaded = false
                                refreshDb()
                                showToast(res.fold({ "Image saved to offline gallery." }, { it.message ?: "Generation failed." }))
                            }
                        },
                        onCancel = { core.cancelSd() }
                    )
                    3 -> DeviceGuardTab(
                        health = deviceHealth,
                        visionLoaded = visionLoaded,
                        onRefresh = { deviceHealth = core.inspectDeviceHealth() },
                        onCopyDiag = {
                            val diag = "AKHM Device Guard\nSoC: ${deviceHealth.socLabel}\nBig Cores Pinned: ${deviceHealth.bigCoreCount}/${deviceHealth.totalCores}\nRAM Free: ${deviceHealth.availRamMb}/${deviceHealth.totalRamMb} MB\nVulkan: ${deviceHealth.vulkanVersionLabel}\nThermal: ${deviceHealth.thermalLabel}\nLLM Native: ${AkhmNative.llmAvailable} | Vision: $visionLoaded | SD Native: ${AkhmNative.sdAvailable}"
                            copyToClipboard(ctx, diag)
                            showToast("Diagnostics copied")
                        }
                    )
                }

                // Top-anchored non-blocking toast host (never covers the chat input bar)
                SnackbarHost(
                    hostState = snackbar,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }
    }

    if (showAttachSheet) {
        ModalBottomSheet(onDismissRequest = { showAttachSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Attach to Context", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                        showAttachSheet = false; pendingAttachKind = "IMAGE"; attachPicker.launch(arrayOf("image/*"))
                    }) { Icon(Icons.Default.Image, null); Spacer(Modifier.width(6.dp)); Text("Vision Image") }
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                        showAttachSheet = false; pendingAttachKind = "PDF"; attachPicker.launch(arrayOf("application/pdf"))
                    }) { Icon(Icons.Default.Description, null); Spacer(Modifier.width(6.dp)); Text("PDF Doc") }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                        showAttachSheet = false; pendingAttachKind = "DOCX"; attachPicker.launch(arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "*/*"))
                    }) { Icon(Icons.Default.Description, null); Spacer(Modifier.width(6.dp)); Text("DOCX File") }
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                        showAttachSheet = false; pendingAttachKind = "TXT"; attachPicker.launch(arrayOf("text/*", "*/*"))
                    }) { Icon(Icons.Default.Description, null); Spacer(Modifier.width(6.dp)); Text("TXT / Code") }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun ChatTab(
    messages: List<ChatMessage>,
    generating: Boolean,
    streamingRaw: String,
    streamingStartsInThink: Boolean,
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
    val isAtBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total == 0 || lastVisible >= total - 2
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty() || generating) {
            listState.animateScrollToItem((messages.size + if (generating) 1 else 0).coerceAtLeast(1) - 1)
        }
    }

    LaunchedEffect(streamingRaw.length) {
        if (generating && isAtBottom) {
            val target = (messages.size + 1).coerceAtLeast(1) - 1
            listState.scrollToItem(target)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(messages, key = { it.id }) { msg ->
                MessageBubble(
                    msg = msg,
                    isStreaming = false,
                    onCopy = onCopy,
                    onShare = onShare,
                    onEdit = onEdit,
                    onRegenerate = onRegenerate
                )
            }
            if (generating) {
                item(key = "streaming") {
                    val split = AkhmValidators.splitThinkingBlocks(streamingRaw, assumeOpenThink = streamingStartsInThink)
                    MessageBubble(
                        msg = ChatMessage(
                            conversationId = 0,
                            role = "assistant",
                            content = split.answer,
                            thinking = split.thinking
                        ),
                        isStreaming = true,
                        onCopy = onCopy,
                        onShare = onShare,
                        onEdit = {},
                        onRegenerate = {}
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
                items(attachments) { att ->
                    if (att.kind == "IMAGE" && att.localPath.isNotBlank()) {
                        val thumb = remember(att.localPath) { loadSampledBitmap(att.localPath, 160) }
                        Box(modifier = Modifier.size(64.dp)) {
                            if (thumb != null) {
                                Image(
                                    bitmap = thumb.asImageBitmap(),
                                    contentDescription = att.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(10.dp))
                                )
                            } else {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Default.Image, contentDescription = null)
                                    }
                                }
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f),
                                shape = CircleShape,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(2.dp)
                                    .size(20.dp)
                                    .clickable { onRemoveAttachment(att) }
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Remove",
                                    tint = Color.White,
                                    modifier = Modifier.padding(3.dp)
                                )
                            }
                        }
                    } else {
                        AssistChip(
                            onClick = { onRemoveAttachment(att) },
                            leadingIcon = { Icon(Icons.Default.Description, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("[${att.kind}] ${att.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { Icon(Icons.Default.Close, null, modifier = Modifier.size(16.dp)) }
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onOpenAttach) {
                Icon(Icons.Default.AttachFile, contentDescription = "Attach file")
            }
            OutlinedTextField(
                value = inputText,
                onValueChange = onInputChange,
                placeholder = { Text("Message AKHM...") },
                modifier = Modifier.weight(1f),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() })
            )
            Spacer(Modifier.width(6.dp))
            if (generating) {
                IconButton(onClick = onStop) { Icon(Icons.Default.Stop, contentDescription = "Stop", tint = MaterialTheme.colorScheme.error) }
            } else {
                IconButton(onClick = onSend) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = MaterialTheme.colorScheme.primary) }
            }
        }
    }
}

@Composable
private fun MessageBubble(
    msg: ChatMessage,
    isStreaming: Boolean,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onEdit: (ChatMessage) -> Unit,
    onRegenerate: (ChatMessage) -> Unit
) {
    val isUser = msg.role == "user"
    var showThink by remember(msg.id) { mutableStateOf(false) }
    val bg = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
    val images = remember(msg.imagePaths) { msg.imagePathList() }
    val fileLabels = remember(msg.attachmentsSummary) {
        msg.attachmentsSummary.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Surface(
            color = bg,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // Real image thumbnails inside user bubble
                if (images.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(images) { imgPath ->
                            val bmp = remember(imgPath) { loadSampledBitmap(imgPath, 480) }
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "Attached image",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(width = 160.dp, height = 140.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                )
                            } else {
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.35f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Text(File(imgPath).name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }

                // Clean file pills inside user bubble (never raw 16k text dump)
                if (fileLabels.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        fileLabels.forEach { label ->
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.35f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
                                    Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }

                // Collapsible Thought Process pill (collapsed by default)
                if (!isUser && (msg.thinking.isNotBlank() || (isStreaming && msg.content.isBlank()))) {
                    val activelyThinking = isStreaming && msg.content.isBlank()
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = msg.thinking.isNotBlank()) { showThink = !showThink }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (activelyThinking) "Thinking..." else "Thought process",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (msg.thinking.isNotBlank()) {
                                    Icon(
                                        imageVector = if (showThink) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = "Toggle reasoning",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            AnimatedVisibility(visible = showThink && msg.thinking.isNotBlank()) {
                                Text(
                                    text = msg.thinking,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                    }
                }

                // Clean message body (Markdown for assistant, plain text for user)
                if (msg.content.isNotBlank()) {
                    if (isUser) {
                        Text(msg.content, style = MaterialTheme.typography.bodyMedium)
                    } else {
                        MarkdownMessage(text = msg.content, onCopyCode = onCopy)
                    }
                }

                if (msg.tps > 0f) {
                    Text(
                        "${"%.1f".format(msg.tps)} tok/s",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
        if (msg.id > 0L) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                IconButton(onClick = { onCopy(msg.content) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.ContentCopy, "Copy", modifier = Modifier.size(16.dp)) }
                IconButton(onClick = { onShare(msg.content) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Share, "Share", modifier = Modifier.size(16.dp)) }
                if (isUser) {
                    IconButton(onClick = { onEdit(msg) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Edit, "Edit", modifier = Modifier.size(16.dp)) }
                } else {
                    IconButton(onClick = { onRegenerate(msg) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Refresh, "Regenerate", modifier = Modifier.size(16.dp)) }
                }
            }
        }
    }
}

// --- Zero-Dependency Lightweight Markdown & Code-Block Renderer ---

private data class MdSegment(val isCode: Boolean, val lang: String, val text: String)

private fun splitMarkdownSegments(raw: String): List<MdSegment> {
    val out = mutableListOf<MdSegment>()
    val regex = Regex("```([a-zA-Z0-9_+.-]*)\\n?([\\s\\S]*?)```")
    var cursor = 0
    for (m in regex.findAll(raw)) {
        if (m.range.first > cursor) {
            val before = raw.substring(cursor, m.range.first).trim()
            if (before.isNotEmpty()) out.add(MdSegment(false, "", before))
        }
        out.add(MdSegment(true, m.groupValues[1].trim(), m.groupValues[2].trimEnd()))
        cursor = m.range.last + 1
    }
    if (cursor < raw.length) {
        val tail = raw.substring(cursor).trim()
        if (tail.isNotEmpty()) out.add(MdSegment(false, "", tail))
    }
    return out
}

private fun formatInlineMarkdown(text: String, codeBg: Color): AnnotatedString = buildAnnotatedString {
    val lines = text.lines()
    lines.forEachIndexed { idx, rawLine ->
        var line = rawLine
        val headingLevel = when {
            line.startsWith("### ") -> { line = line.removePrefix("### "); 3 }
            line.startsWith("## ") -> { line = line.removePrefix("## "); 2 }
            line.startsWith("# ") -> { line = line.removePrefix("# "); 1 }
            else -> 0
        }
        if (headingLevel > 0) {
            val size = when (headingLevel) {
                1 -> 18.sp
                2 -> 16.sp
                else -> 15.sp
            }
            withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = size)) {
                appendStyledInline(line, codeBg)
            }
        } else {
            val bulletTrimmed = line.trimStart()
            if (bulletTrimmed.startsWith("- ") || bulletTrimmed.startsWith("* ")) {
                append("  • ")
                appendStyledInline(bulletTrimmed.drop(2), codeBg)
            } else {
                appendStyledInline(line, codeBg)
            }
        }
        if (idx < lines.lastIndex) append('\n')
    }
}

private fun AnnotatedString.Builder.appendStyledInline(line: String, codeBg: Color) {
    val tokenRegex = Regex("(`[^`]+`|\\*\\*[^*]+\\*\\*|\\*[^*]+\\*)")
    var cursor = 0
    for (m in tokenRegex.findAll(line)) {
        if (m.range.first > cursor) {
            append(line.substring(cursor, m.range.first))
        }
        val tok = m.value
        when {
            tok.startsWith("`") && tok.endsWith("`") && tok.length >= 2 -> {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg, fontSize = 13.sp)) {
                    append(" ${tok.substring(1, tok.length - 1)} ")
                }
            }
            tok.startsWith("**") && tok.endsWith("**") && tok.length >= 4 -> {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(tok.substring(2, tok.length - 2))
                }
            }
            tok.startsWith("*") && tok.endsWith("*") && tok.length >= 2 -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(tok.substring(1, tok.length - 1))
                }
            }
            else -> append(tok)
        }
        cursor = m.range.last + 1
    }
    if (cursor < line.length) {
        append(line.substring(cursor))
    }
}

@Composable
private fun MarkdownMessage(text: String, onCopyCode: (String) -> Unit) {
    val segments = remember(text) { splitMarkdownSegments(text) }
    val codeBg = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEach { seg ->
            if (seg.isCode) {
                Surface(
                    color = Color(0xFF0F172A),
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
                                text = seg.lang.ifBlank { "code" },
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF94A3B8),
                                fontFamily = FontFamily.Monospace
                            )
                            IconButton(
                                onClick = { onCopyCode(seg.text) },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(Icons.Default.ContentCopy, "Copy code", tint = Color(0xFFCBD5E1), modifier = Modifier.size(14.dp))
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = seg.text,
                            color = Color(0xFFE2E8F0),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        )
                    }
                }
            } else {
                val styled = remember(seg.text, codeBg) { formatInlineMarkdown(seg.text, codeBg) }
                Text(styled, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun ModelsTab(
    models: List<LocalModel>,
    activeLlm: LocalModel?,
    visionLoaded: Boolean,
    llmLoading: Boolean,
    settings: InferenceSettings,
    deviceHealth: DeviceHealth,
    onSettingsChange: (InferenceSettings) -> Unit,
    onImport: (String) -> Unit,
    onPairMmproj: (LocalModel, String) -> Unit,
    onLoadLlm: (LocalModel) -> Unit,
    onDeleteModel: (LocalModel) -> Unit
) {
    val mmprojModels = remember(models) { models.filter { it.type == "MMPROJ" } }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        val usedMb = (deviceHealth.totalRamMb - deviceHealth.availRamMb).coerceAtLeast(0)
        val frac = if (deviceHealth.totalRamMb > 0) (usedMb.toFloat() / deviceHealth.totalRamMb).coerceIn(0f, 1f) else 0f
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("RAM Budget (8 GB LMKD Guard)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                Text("${deviceHealth.availRamMb} MB free of ${deviceHealth.totalRamMb} MB total", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(modifier = Modifier.weight(1f), onClick = { onImport("GGUF") }) { Text("Import GGUF") }
            OutlinedButton(modifier = Modifier.weight(1f), onClick = { onImport("MMPROJ") }) { Text("Vision mmproj") }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(modifier = Modifier.weight(1f), onClick = { onImport("SD_CHECKPOINT") }) { Text("SD Checkpoint") }
            OutlinedButton(modifier = Modifier.weight(1f), onClick = { onImport("SD_ZIP") }) { Text("SD ZIP Package") }
        }

        if (llmLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Text("Imported Models (${models.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        models.forEach { m ->
            var showMmprojMenu by remember(m.id) { mutableStateOf(false) }
            val resolvedMmproj = remember(m, models) {
                if (m.type == "GGUF") AkhmValidators.resolveMmprojForModel(m, models) else ""
            }
            val mmprojLabel = when {
                m.mmprojPath.isNotBlank() -> "Vision: ${File(m.mmprojPath).name}"
                resolvedMmproj.isNotBlank() -> "Vision (auto): ${File(resolvedMmproj).name}"
                else -> "Vision: None"
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${m.type} · ${m.sizeBytes / (1024 * 1024)} MB", style = MaterialTheme.typography.bodySmall)
                        }
                        if (m.type == "GGUF") {
                            TextButton(onClick = { onLoadLlm(m) }, enabled = !llmLoading) {
                                val isLoaded = activeLlm?.id == m.id
                                Text(if (isLoaded && visionLoaded) "Loaded + VL" else if (isLoaded) "Reload" else "Load")
                            }
                        }
                        IconButton(onClick = { onDeleteModel(m) }) { Icon(Icons.Default.Delete, "Delete") }
                    }
                    if (m.type == "GGUF" && mmprojModels.isNotEmpty()) {
                        Box {
                            AssistChip(
                                onClick = { showMmprojMenu = true },
                                leadingIcon = { Icon(Icons.Default.Visibility, null, modifier = Modifier.size(16.dp)) },
                                label = { Text(mmprojLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                            DropdownMenu(expanded = showMmprojMenu, onDismissRequest = { showMmprojMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Auto-detect mmproj") },
                                    onClick = {
                                        showMmprojMenu = false
                                        onPairMmproj(m, "")
                                    }
                                )
                                mmprojModels.forEach { mp ->
                                    DropdownMenuItem(
                                        text = { Text(mp.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        onClick = {
                                            showMmprojMenu = false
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
        LabeledSlider("Temperature", settings.temp, 0f..1.5f) { onSettingsChange(settings.copy(temp = it)) }
        LabeledSlider("Top-P", settings.topP, 0.1f..1.0f) { onSettingsChange(settings.copy(topP = it)) }
        LabeledSlider("Top-K", settings.topK.toFloat(), 1f..100f, intFmt = true) { onSettingsChange(settings.copy(topK = it.roundToInt())) }
        LabeledSlider("Repeat Penalty", settings.repeatPenalty, 1.0f..1.5f) { onSettingsChange(settings.copy(repeatPenalty = it)) }
        LabeledSlider("Context Length", settings.nCtx.toFloat(), 1024f..8192f, intFmt = true) { onSettingsChange(settings.copy(nCtx = (it / 512f).roundToInt() * 512)) }

        LabeledSwitch("KV Cache Q8_0 + Flash Attention", settings.kvQ8) { onSettingsChange(settings.copy(kvQ8 = it)) }
        LabeledSwitch("Memory-Mapped Loading (mmap)", settings.useMmap) { onSettingsChange(settings.copy(useMmap = it)) }
        LabeledSwitch(
            if (deviceHealth.vulkanEligible) "Vulkan GPU Offload (Vulkan 1.3)" else "Vulkan Disabled (Requires Vulkan 1.3)",
            settings.useVulkan && deviceHealth.vulkanEligible,
            enabled = deviceHealth.vulkanEligible
        ) { onSettingsChange(settings.copy(useVulkan = it)) }
    }
}

@Composable
private fun StudioTab(
    models: List<LocalModel>,
    gallery: List<SdGalleryItem>,
    prompt: String,
    onPromptChange: (String) -> Unit,
    negPrompt: String,
    onNegPromptChange: (String) -> Unit,
    lcmMode: Boolean,
    onLcmToggle: (Boolean) -> Unit,
    steps: Int,
    onStepsChange: (Int) -> Unit,
    cfg: Float,
    onCfgChange: (Float) -> Unit,
    resIndex: Int,
    onResChange: (Int) -> Unit,
    seed: Long,
    onSeedChange: (Long) -> Unit,
    running: Boolean,
    progressStep: Int,
    progressTotal: Int,
    onGenerate: () -> Unit,
    onCancel: () -> Unit
) {
    val hasCkpt = models.any { it.type == "SD_CHECKPOINT" }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Local Image Studio (SD 1.5)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(
            if (hasCkpt) "RAM Guard active: LLM automatically unloads before SD allocation."
            else "Import an SD 1.5 .safetensors/.ckpt/.gguf or validated ZIP in the Models tab.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(value = prompt, onValueChange = onPromptChange, label = { Text("Prompt") }, minLines = 2, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = negPrompt, onValueChange = onNegPromptChange, label = { Text("Negative Prompt") }, minLines = 2, modifier = Modifier.fillMaxWidth())

        LabeledSwitch("4-Step LCM + TAESD Fast Preset", lcmMode, onToggle = onLcmToggle)
        LabeledSlider("Steps", steps.toFloat(), 1f..30f, intFmt = true) { onStepsChange(it.roundToInt()) }
        LabeledSlider("CFG Scale", cfg, 1.0f..12.0f) { onCfgChange(it) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("512×512", "512×768", "768×512").forEachIndexed { i, label ->
                FilterChip(selected = resIndex == i, onClick = { onResChange(i) }, label = { Text(label) })
            }
        }
        OutlinedTextField(
            value = seed.toString(),
            onValueChange = { it.toLongOrNull()?.let(onSeedChange) },
            label = { Text("Seed") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (running) {
            val p = if (progressTotal > 0) progressStep.toFloat() / progressTotal else 0f
            LinearProgressIndicator(progress = { p.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            Text("Sampling step $progressStep / $progressTotal...", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel Generation") }
        } else {
            Button(onClick = onGenerate, enabled = hasCkpt && prompt.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text("Generate Offline Image")
            }
        }

        if (gallery.isNotEmpty()) {
            HorizontalDivider()
            Text("Offline Gallery (${gallery.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            gallery.take(8).forEach { item ->
                val bmp = remember(item.path) { loadSampledBitmap(item.path, 640) }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = item.prompt,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(10.dp))
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(item.prompt, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        Text("${item.width}×${item.height} · ${item.steps} steps · seed ${item.seed}", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceGuardTab(health: DeviceHealth, visionLoaded: Boolean, onRefresh: () -> Unit, onCopyDiag: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Device Guard & Hardware Diagnostics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        DiagRow("SoC / Board", health.socLabel)
        DiagRow("Big-Core Pinning", "${health.bigCoreCount} performance cores of ${health.totalCores} total")
        DiagRow("RAM Available", "${health.availRamMb} MB free / ${health.totalRamMb} MB total")
        DiagRow("Vulkan Compute", health.vulkanVersionLabel)
        DiagRow("Thermal Status", health.thermalLabel)
        DiagRow("Native Libraries", "LLM=${AkhmNative.llmAvailable} · Vision=$visionLoaded · SD=${AkhmNative.sdAvailable}")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(modifier = Modifier.weight(1f), onClick = onRefresh) { Text("Refresh") }
            Button(modifier = Modifier.weight(1f), onClick = onCopyDiag) { Text("Copy Diagnostics") }
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, intFmt: Boolean = false, onChange: (Float) -> Unit) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(if (intFmt) value.roundToInt().toString() else "%.2f".format(value), fontWeight = FontWeight.SemiBold)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

@Composable
private fun LabeledSwitch(label: String, checked: Boolean, enabled: Boolean = true, onToggle: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onToggle, enabled = enabled)
    }
}

private fun loadSampledBitmap(path: String, maxDim: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
        sample *= 2
    }
    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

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
