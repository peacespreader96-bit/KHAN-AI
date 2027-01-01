package com.akhm.app

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import com.akhm.app.data.models.ThinkingCapability
import com.akhm.app.hub.HubModality
import com.akhm.app.ui.KhanViewModel
import com.akhm.app.ui.about.AboutDialog
import com.akhm.app.ui.chat.ChatTab
import com.akhm.app.ui.chat.ThumbnailCache
import com.akhm.app.ui.chat.copyToClipboard
import com.akhm.app.ui.chat.shareText
import com.akhm.app.ui.device.DeviceInfoTab
import com.akhm.app.ui.hub.ModelHubDialog
import com.akhm.app.ui.hub.SystemInstructionsDialog
import com.akhm.app.ui.models.ModelsTab
import com.akhm.app.ui.onboarding.WelcomeDialog
import com.akhm.app.ui.sheets.EngineSettingsSheet
import com.akhm.app.ui.sheets.KhanHubSheet
import com.akhm.app.ui.sheets.LanBridgeDialog
import com.akhm.app.ui.sheets.ToolsConfigSheet
import com.akhm.app.ui.theme.KhanColors
import com.akhm.app.ui.theme.KhanIcons
import com.akhm.app.ui.theme.KhanTheme
import com.akhm.app.ui.theme.oledDotGridBackground
import com.akhm.app.util.AkhmLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: KhanViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        viewModel = ViewModelProvider(
            this,
            ViewModelProvider.AndroidViewModelFactory.getInstance(application)
        )[KhanViewModel::class.java]
        setContent {
            KhanTheme {
                KhanApp(viewModel = viewModel)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            ThumbnailCache.clear()
        }
        if (::viewModel.isInitialized) {
            viewModel.core.trimMemory(level)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KhanApp(viewModel: KhanViewModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val state by viewModel.uiState.collectAsState()
    val voiceState by viewModel.voiceState.collectAsState()

    var drawerSearch by remember { mutableStateOf("") }
    var showAttachSheet by rememberSaveable { mutableStateOf(false) }
    var showKhanHubSheet by rememberSaveable { mutableStateOf(false) }
    var showEngineSheet by rememberSaveable { mutableStateOf(false) }
    var showToolsSheet by rememberSaveable { mutableStateOf(false) }
    var showLanDialog by rememberSaveable { mutableStateOf(false) }
    var showModelsSheet by rememberSaveable { mutableStateOf(false) }
    var showDeviceSheet by rememberSaveable { mutableStateOf(false) }
    var showSystemInstructions by rememberSaveable { mutableStateOf(false) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    var showModelHub by rememberSaveable { mutableStateOf(false) }

    var pendingImportType by rememberSaveable { mutableStateOf("GGUF") }
    var pendingAttachKind by rememberSaveable { mutableStateOf("TXT") }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { msg ->
            snackbar.showSnackbar(msg)
        }
    }

    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            viewModel.importModel(uri, pendingImportType)
        }
    }

    val attachPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            viewModel.prepareAttachment(uri, pendingAttachKind)
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            viewModel.startVoiceInput()
        } else {
            scope.launch { snackbar.showSnackbar("Microphone permission is needed for voice input.") }
        }
    }

    val (versionName, versionCode) = remember(ctx) {
        runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            (pi.versionName ?: "3.4.0") to vc
        }.getOrDefault("3.4.0" to 7L)
    }
    val llamaCommit = stringResource(R.string.about_llama_commit)

    val filteredConversations = remember(state.conversations, drawerSearch) {
        if (drawerSearch.isBlank()) state.conversations
        else state.conversations.filter { it.title.contains(drawerSearch.trim(), ignoreCase = true) }
    }
    val deviceRamGb = remember(state.deviceHealth.totalRamMb) {
        ((state.deviceHealth.totalRamMb + 512L) / 1024L).toInt().coerceAtLeast(4)
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = KhanColors.ElevatedSheet,
                drawerContentColor = KhanColors.TextPrimary
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "KHAN-AI",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp,
                                letterSpacing = 1.4.sp,
                                color = KhanColors.TextPrimary
                            )
                            Text(
                                text = "OFFLINE GOD MODE",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = KhanColors.AccentEmeraldBright
                            )
                        }
                        Button(
                            onClick = {
                                viewModel.createNewConversation()
                                scope.launch { drawerState.close() }
                            },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = KhanColors.AccentEmerald.copy(alpha = 0.16f),
                                contentColor = KhanColors.AccentEmeraldBright
                            ),
                            border = BorderStroke(1.dp, KhanColors.AccentEmerald.copy(alpha = 0.55f))
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("New", fontWeight = FontWeight.SemiBold)
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = drawerSearch,
                        onValueChange = { drawerSearch = it },
                        placeholder = { Text("Search chats...", fontSize = 13.sp, color = KhanColors.TextDim) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = KhanColors.TextMuted, modifier = Modifier.size(18.dp)) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = KhanColors.AccentEmerald,
                            unfocusedBorderColor = KhanColors.HairlineBorder,
                            focusedContainerColor = KhanColors.CardSurface,
                            unfocusedContainerColor = KhanColors.CardSurface,
                            focusedTextColor = KhanColors.TextPrimary,
                            unfocusedTextColor = KhanColors.TextPrimary
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    Spacer(Modifier.height(6.dp))

                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(filteredConversations, key = { it.id }) { conv ->
                            val isActive = conv.id == state.activeConvId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 46.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isActive) KhanColors.CardSurface else Color.Transparent)
                                    .clickable {
                                        viewModel.refreshDb(conv.id)
                                        scope.launch { drawerState.close() }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = conv.title,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 14.sp,
                                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isActive) KhanColors.AccentEmeraldBright else KhanColors.TextPrimary
                                )
                                IconButton(onClick = { viewModel.deleteConversation(conv.id) }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Delete chat",
                                        tint = KhanColors.TextDim,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = KhanColors.HairlineBorder)
                    Spacer(Modifier.height(8.dp))
                    DrawerUtilityRow("Model Hub & Downloads") {
                        scope.launch { drawerState.close() }
                        showKhanHubSheet = true
                    }
                    DrawerUtilityRow("Local Models & Storage") {
                        scope.launch { drawerState.close() }
                        showModelsSheet = true
                    }
                    DrawerUtilityRow("Hardware & Benchmark") {
                        scope.launch { drawerState.close() }
                        viewModel.refreshTelemetry()
                        showDeviceSheet = true
                    }
                    DrawerUtilityRow("LAN Server Bridge (Free)") {
                        scope.launch { drawerState.close() }
                        showLanDialog = true
                    }
                    DrawerUtilityRow("Tools & Web") {
                        scope.launch { drawerState.close() }
                        showToolsSheet = true
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "System Prompt",
                            fontSize = 12.sp,
                            color = KhanColors.TextMuted,
                            modifier = Modifier.clickable {
                                scope.launch { drawerState.close() }
                                showSystemInstructions = true
                            }.padding(vertical = 6.dp)
                        )
                        Text(
                            text = "About · v$versionName",
                            fontSize = 12.sp,
                            color = KhanColors.TextMuted,
                            modifier = Modifier.clickable {
                                scope.launch { drawerState.close() }
                                showAbout = true
                            }.padding(vertical = 6.dp)
                        )
                    }
                }
            }
        }
    ) {
        // SINGLE-SCREEN OLED ROOT (ZERO BOTTOM NAVIGATION BAR)
        Box(modifier = Modifier.fillMaxSize().oledDotGridBackground()) {
            Scaffold(
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                snackbarHost = { SnackbarHost(snackbar) },
                topBar = {
                    Surface(
                        color = KhanColors.OledBlack.copy(alpha = 0.88f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                // Left: Drawer Menu
                                IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                    Icon(
                                        imageVector = Icons.Default.Menu,
                                        contentDescription = stringResource(R.string.cd_open_chats),
                                        tint = KhanColors.TextPrimary
                                    )
                                }

                                // Center: Tappable Model Pill -> Opens KHAN-AI HUB
                                val pillLabel = when {
                                    state.llmLoading -> "Loading model..."
                                    state.settings.useLanBridge && state.lanConfig.isConfigured ->
                                        "LAN · ${state.lanConfig.modelId.ifBlank { "Server" }}"
                                    state.activeLlm != null -> state.activeLlm!!.name
                                    else -> "Choose Model"
                                }
                                val dotColor = when {
                                    state.llmLoading -> KhanColors.StatusAmber
                                    state.settings.useLanBridge && state.lanConfig.isConfigured -> KhanColors.StatusAmber
                                    state.activeLlm != null -> KhanColors.AccentEmeraldBright
                                    else -> KhanColors.TextDim
                                }

                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = KhanColors.CardSurface,
                                    border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .padding(horizontal = 6.dp)
                                        .clickable { showKhanHubSheet = true }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(dotColor)
                                        )
                                        Text(
                                            text = pillLabel,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = KhanColors.TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (state.hasVision) {
                                            Text(
                                                text = "VL",
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = KhanColors.AccentEmeraldBright
                                            )
                                        }
                                        Icon(
                                            imageVector = Icons.Default.ArrowDropDown,
                                            contentDescription = "Open KHAN-AI Hub",
                                            tint = KhanColors.TextMuted,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }

                                // Right: Engine & Speed Sliders
                                IconButton(onClick = { showEngineSheet = true }) {
                                    Icon(
                                        imageVector = KhanIcons.Tune,
                                        contentDescription = "Engine settings",
                                        tint = KhanColors.TextPrimary
                                    )
                                }
                            }
                            HorizontalDivider(color = KhanColors.HairlineBorder.copy(alpha = 0.7f))
                        }
                    }
                }
            ) { innerPadding ->
                Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                    val thinkingActive = state.thinkingCapability == ThinkingCapability.ALWAYS_ON ||
                        (state.thinkingCapability == ThinkingCapability.TOGGLEABLE && state.settings.enableThinking) ||
                        state.settings.enableThinking
                    ChatTab(
                        messages = state.messages,
                        generating = state.generating,
                        llmLoading = state.llmLoading,
                        hasActiveModel = state.activeLlm != null,
                        useLanBridge = state.settings.useLanBridge && state.lanConfig.isConfigured,
                        streamingFlow = viewModel.streamingFlow,
                        inputTextFlow = viewModel.inputText,
                        voiceStateFlow = viewModel.voiceState,
                        expectOpenThink = thinkingActive && viewModel.core.lastTemplateOpenedThink,
                        thinkingActive = thinkingActive,
                        thinkingCapability = state.thinkingCapability,
                        imageAutoEnabled = state.imageAutoEnabled,
                        videoAutoEnabled = state.videoAutoEnabled,
                        voiceModeEnabled = state.voiceModeEnabled,
                        activeToolCount = state.toolConfig.enabledCount(),
                        lastLatencySec = state.lastLatencySec,
                        onInputChange = { viewModel.updateInputText(it) },
                        attachments = state.pendingAttachments,
                        onRemoveAttachment = { viewModel.removeAttachment(it) },
                        onOpenAttach = { showAttachSheet = true },
                        onOpenHub = { showKhanHubSheet = true },
                        onOpenTools = { showToolsSheet = true },
                        onToggleThinking = {
                            if (state.thinkingCapability != ThinkingCapability.ALWAYS_ON) {
                                viewModel.updateSettings(state.settings.copy(enableThinking = !state.settings.enableThinking))
                            }
                        },
                        onToggleImageAuto = { viewModel.toggleImageAuto(!state.imageAutoEnabled) },
                        onToggleVideoAuto = { viewModel.toggleVideoAuto(!state.videoAutoEnabled) },
                        onToggleVoiceMode = { viewModel.toggleVoiceMode(!state.voiceModeEnabled) },
                        onVoiceMicClick = {
                            if (voiceState.isListening) {
                                viewModel.stopVoiceInput()
                            } else {
                                val granted = ContextCompat.checkSelfPermission(
                                    ctx,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    viewModel.startVoiceInput()
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        },
                        onSend = { viewModel.sendUserMessage() },
                        onStop = { viewModel.stopGeneration() },
                        onCopy = {
                            copyToClipboard(ctx, it)
                            scope.launch { snackbar.showSnackbar("Copied to clipboard.") }
                        },
                        onShare = { shareText(ctx, it) },
                        onEdit = { viewModel.editMessage(it) },
                        onRegenerate = { viewModel.regenerateMessage(it) }
                    )
                }
            }
        }
    }

    // KHAN-AI HUB (5 Modalities + RAM Tiering + Local Models + LAN)
    if (showKhanHubSheet) {
        KhanHubSheet(
            localModels = state.models,
            activeModelId = state.activeLlm?.id,
            deviceRamGb = deviceRamGb,
            onDismiss = { showKhanHubSheet = false },
            onSelectLocalModel = { model ->
                showKhanHubSheet = false
                if (state.settings.useLanBridge) {
                    viewModel.updateSettings(state.settings.copy(useLanBridge = false))
                }
                viewModel.loadLlmModel(model)
            },
            onImportLocalFile = {
                showKhanHubSheet = false
                pendingImportType = "GGUF"
                modelPicker.launch(arrayOf("*/*"))
            },
            onOpenFullHfBrowser = {
                showKhanHubSheet = false
                showModelHub = true
            },
            onOpenLanSetup = {
                showKhanHubSheet = false
                showLanDialog = true
            },
            onQuickDownloadEntry = { entry ->
                showKhanHubSheet = false
                when {
                    entry.modality == HubModality.VIDEO && entry.repoId.isBlank() -> {
                        if (entry.id.contains("lan", ignoreCase = true)) {
                            showLanDialog = true
                        } else {
                            viewModel.createStoryboardFromLatestImage()
                        }
                    }
                    else -> {
                        showModelHub = true
                        scope.launch {
                            snackbar.showSnackbar("Search '${entry.repoId}' in Hugging Face Hub to download ${entry.title}.")
                        }
                    }
                }
            }
        )
    }

    // ENGINE & SPEED SHEET (KV Cache Q4_0/Q8_0/F16, Flash Attention, Big-Core Pinning, Threads, Context, LAN)
    if (showEngineSheet) {
        EngineSettingsSheet(
            settings = state.settings,
            needsReload = state.needsReload,
            lanConfigured = state.lanConfig.isConfigured,
            totalCores = state.deviceHealth.totalCores,
            bigCores = state.deviceHealth.bigCoreCount,
            onDismiss = { showEngineSheet = false },
            onUpdateSettings = { viewModel.updateSettings(it) },
            onReloadModel = {
                showEngineSheet = false
                viewModel.reloadActiveModel()
            },
            onOpenSystemPrompt = {
                showEngineSheet = false
                showSystemInstructions = true
            },
            onOpenLanBridge = {
                showEngineSheet = false
                showLanDialog = true
            }
        )
    }

    // TOOLS CONFIG SHEET
    if (showToolsSheet) {
        ToolsConfigSheet(
            toolConfig = state.toolConfig,
            onDismiss = { showToolsSheet = false },
            onUpdateToolConfig = { viewModel.updateToolConfig(it) }
        )
    }

    // LAN SERVER BRIDGE DIALOG (Free)
    if (showLanDialog) {
        LanBridgeDialog(
            initial = state.lanConfig,
            onDismiss = { showLanDialog = false },
            onSave = { cfg, enable -> viewModel.updateLanConfig(cfg, enable) }
        )
    }

    // LOCAL MODELS & STORAGE SHEET (Replaces former Models Tab)
    if (showModelsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showModelsSheet = false },
            sheetState = sheetState,
            containerColor = KhanColors.ElevatedSheet,
            contentColor = KhanColors.TextPrimary
        ) {
            Box(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.88f)) {
                ModelsTab(
                    models = state.models,
                    mmprojByModelId = state.mmprojByModelId,
                    activeLlm = state.activeLlm,
                    hasVision = state.hasVision,
                    thinkingCapability = state.thinkingCapability,
                    llmLoading = state.llmLoading,
                    needsReload = state.needsReload,
                    governorNotice = state.governorNotice,
                    visionWarning = state.visionWarning,
                    importProgress = state.importProgress,
                    settings = state.settings,
                    deviceHealth = state.deviceHealth,
                    onSettingsChange = { viewModel.updateSettings(it) },
                    onImport = { type ->
                        pendingImportType = type
                        modelPicker.launch(arrayOf("*/*"))
                    },
                    onCancelImport = { viewModel.cancelImport() },
                    onOpenModelHub = {
                        showModelsSheet = false
                        showModelHub = true
                    },
                    onLoadLlm = { viewModel.loadLlmModel(it) },
                    onReloadActive = { viewModel.reloadActiveModel() },
                    onPairMmproj = { model, path -> viewModel.pairMmproj(model, path) },
                    onRenameModel = { model, name -> viewModel.renameModel(model, name) },
                    onDeleteModel = { viewModel.deleteModel(it) }
                )
            }
        }
    }

    // HARDWARE & BENCHMARK SHEET (Replaces former Device Tab)
    if (showDeviceSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showDeviceSheet = false },
            sheetState = sheetState,
            containerColor = KhanColors.ElevatedSheet,
            contentColor = KhanColors.TextPrimary
        ) {
            Box(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.88f)) {
                DeviceInfoTab(
                    health = state.deviceHealth,
                    thinkingCapability = state.thinkingCapability,
                    thinkingStyle = state.thinkingStyle,
                    lastMetrics = state.lastMetrics,
                    benchmarkState = state.benchmarkState,
                    hasActiveModel = state.activeLlm != null,
                    logPreview = state.logPreview,
                    onRefresh = { viewModel.refreshTelemetry() },
                    onCopyDiag = {
                        val benchStr = state.lastMetrics?.let { m ->
                            "\nLast Run: TTFT ${"%.0f".format(m.ttftMs)} ms | pp ${"%.1f".format(m.prefillTps)} tok/s | tg ${"%.1f".format(m.decodeTps)} tok/s | KV hit ${m.reusedTokens}/${m.promptTokens}t"
                        }.orEmpty()
                        val report = "KHAN-AI $versionName (build $versionCode)\nSoC: ${state.deviceHealth.socLabel}\nBig Cores: ${state.deviceHealth.bigCoreCount}/${state.deviceHealth.totalCores}\n" +
                            "RAM: ${state.deviceHealth.availRamMb}/${state.deviceHealth.totalRamMb} MB (LMKD threshold: ${state.deviceHealth.lowMemThresholdMb} MB)\n" +
                            "Thermal: ${state.deviceHealth.thermalLabel}\nThinking: ${state.thinkingCapability} (${state.thinkingStyle})$benchStr"
                        copyToClipboard(ctx, report)
                        scope.launch { snackbar.showSnackbar("Diagnostics copied to clipboard.") }
                    },
                    onRunBenchmark = { viewModel.runInAppBenchmark(versionName, llamaCommit) },
                    onStopBenchmark = { viewModel.stopBenchmark() },
                    onCopyBenchmarkJson = {
                        if (state.benchmarkState.lastJsonReport.isNotBlank()) {
                            copyToClipboard(ctx, state.benchmarkState.lastJsonReport)
                            scope.launch { snackbar.showSnackbar("Benchmark JSON copied to clipboard.") }
                        }
                    },
                    onCopyLogs = {
                        scope.launch {
                            val txt = withContext(Dispatchers.IO) { AkhmLogger.readRecentLogs(32_000) }
                            copyToClipboard(ctx, txt)
                            snackbar.showSnackbar("Logs copied to clipboard.")
                        }
                    },
                    onClearLogs = { viewModel.clearLogs() }
                )
            }
        }
    }

    // ATTACH SHEET (Image, PDF, DOCX, TXT/Code + Offline Storyboard MP4)
    if (showAttachSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAttachSheet = false },
            containerColor = KhanColors.ElevatedSheet,
            contentColor = KhanColors.TextPrimary
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Attach to Context", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = KhanColors.TextPrimary)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "IMAGE"
                            attachPicker.launch(arrayOf("image/*"))
                        }
                    ) { Icon(KhanIcons.Image, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Image") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "PDF"
                            attachPicker.launch(arrayOf("application/pdf"))
                        }
                    ) { Icon(KhanIcons.Description, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("PDF") }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "DOCX"
                            attachPicker.launch(arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "*/*"))
                        }
                    ) { Icon(KhanIcons.Description, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("DOCX") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, KhanColors.HairlineBorder),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "TXT"
                            attachPicker.launch(arrayOf("text/*", "*/*"))
                        }
                    ) { Icon(KhanIcons.Description, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("TXT / Code") }
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    border = BorderStroke(1.dp, KhanColors.AccentEmerald.copy(alpha = 0.5f)),
                    onClick = {
                        showAttachSheet = false
                        viewModel.createStoryboardFromLatestImage()
                    }
                ) {
                    Icon(KhanIcons.Videocam, contentDescription = null, tint = KhanColors.AccentEmeraldBright)
                    Spacer(Modifier.width(8.dp))
                    Text("Create Offline Storyboard MP4 from Attached Image", color = KhanColors.AccentEmeraldBright)
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (showSystemInstructions) {
        SystemInstructionsDialog(
            currentPrompt = state.settings.systemPrompt,
            onSave = { viewModel.updateSettings(state.settings.copy(systemPrompt = it)) },
            onDismiss = { showSystemInstructions = false }
        )
    }

    if (showAbout) {
        AboutDialog(
            versionName = versionName,
            versionCode = versionCode,
            onDismiss = { showAbout = false },
            onOpenUrlError = { err -> scope.launch { snackbar.showSnackbar(err) } }
        )
    }

    if (state.showWelcomeDialog) {
        WelcomeDialog(
            onGetStarted = { viewModel.dismissWelcomeDialog() },
            onOpenUrlError = { err -> scope.launch { snackbar.showSnackbar(err) } }
        )
    }

    if (showModelHub) {
        ModelHubDialog(
            availRamMb = state.deviceHealth.availRamMb,
            lowMemThresholdMb = state.deviceHealth.lowMemThresholdMb,
            onModelsChanged = { viewModel.refreshDb() },
            onMessage = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
            onDismiss = { showModelHub = false }
        )
    }
}

@Composable
private fun DrawerUtilityRow(
    title: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 42.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = KhanColors.TextPrimary
        )
    }
}
