package com.akhm.app

import android.content.ComponentCallbacks2
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.akhm.app.data.models.ThinkingCapability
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
import com.akhm.app.ui.theme.KhanColors
import com.akhm.app.ui.theme.KhanIcons
import com.akhm.app.ui.theme.KhanTheme
import com.akhm.app.util.AkhmLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: KhanViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showAttachSheet by rememberSaveable { mutableStateOf(false) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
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

    val (versionName, versionCode) = remember(ctx) {
        runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            (pi.versionName ?: "3.4.0") to vc
        }.getOrDefault("3.4.0" to 7L)
    }
    val llamaCommit = stringResource(R.string.about_llama_commit)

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
                        Text(
                            stringResource(R.string.drawer_chats_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Button(onClick = {
                            viewModel.createNewConversation()
                            scope.launch { drawerState.close() }
                        }) {
                            Icon(Icons.Default.Add, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("New")
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(state.conversations, key = { it.id }) { conv ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        viewModel.refreshDb(conv.id)
                                        scope.launch { drawerState.close() }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = conv.title,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (conv.id == state.activeConvId) FontWeight.Bold else FontWeight.Normal,
                                    color = if (conv.id == state.activeConvId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                IconButton(onClick = { viewModel.deleteConversation(conv.id) }) {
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
                val ggufModels = remember(state.models) { state.models.filter { it.type == "GGUF" } }
                TopAppBar(
                    title = {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(modifier = Modifier.weight(1f, fill = false)) {
                                    Row(
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 40.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable { showModelPicker = true }
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = when {
                                                state.llmLoading -> "Loading model..."
                                                state.activeLlm != null -> state.activeLlm!!.name
                                                ggufModels.isNotEmpty() -> "Select Active Model"
                                                else -> stringResource(R.string.app_subtitle_offline)
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        Icon(
                                            imageVector = Icons.Default.ArrowDropDown,
                                            contentDescription = "Select Active Model",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showModelPicker,
                                        onDismissRequest = { showModelPicker = false }
                                    ) {
                                        if (ggufModels.isEmpty()) {
                                            DropdownMenuItem(
                                                text = { Text("Import or download a model") },
                                                onClick = {
                                                    showModelPicker = false
                                                    tab = 1
                                                }
                                            )
                                        } else {
                                            ggufModels.forEach { m ->
                                                val paired = !state.mmprojByModelId[m.id].isNullOrBlank()
                                                val prefix = if (m.id == state.activeLlm?.id) "✓ " else ""
                                                val suffix = if (paired) " [VL]" else ""
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            text = "$prefix${m.name}$suffix",
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            fontWeight = if (m.id == state.activeLlm?.id) FontWeight.Bold else FontWeight.Normal
                                                        )
                                                    },
                                                    onClick = {
                                                        showModelPicker = false
                                                        viewModel.loadLlmModel(m)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                                if (state.hasVision) {
                                    Surface(
                                        color = KhanColors.VisionBadgeBg,
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                KhanIcons.Visibility,
                                                contentDescription = "Vision ready",
                                                tint = KhanColors.VisionBadgeFg,
                                                modifier = Modifier.size(11.dp)
                                            )
                                            Spacer(Modifier.width(3.dp))
                                            Text(
                                                text = "VL",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = KhanColors.VisionBadgeFg,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.cd_open_chats))
                        }
                    },
                    actions = {
                        if (state.activeLlm != null) {
                            when (state.thinkingCapability) {
                                ThinkingCapability.UNSUPPORTED -> Unit
                                ThinkingCapability.TOGGLEABLE -> {
                                    FilterChip(
                                        selected = state.settings.enableThinking,
                                        onClick = {
                                            viewModel.updateSettings(
                                                state.settings.copy(enableThinking = !state.settings.enableThinking)
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = if (state.settings.enableThinking) stringResource(R.string.thinking_on)
                                                else stringResource(R.string.thinking_off),
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        },
                                        modifier = Modifier.padding(end = 4.dp)
                                    )
                                }
                                ThinkingCapability.ALWAYS_ON -> {
                                    FilterChip(
                                        selected = true,
                                        enabled = false,
                                        onClick = {},
                                        label = {
                                            Text(
                                                text = stringResource(R.string.thinking_always_on),
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        },
                                        modifier = Modifier.padding(end = 4.dp)
                                    )
                                }
                            }
                        }
                        Box {
                            IconButton(onClick = { showOverflowMenu = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.menu_more_options))
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_model_hub)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        showModelHub = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_system_instructions)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        showSystemInstructions = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_about)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        showAbout = true
                                    }
                                )
                            }
                        }
                    }
                )
            },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(
                        selected = tab == 0,
                        onClick = { tab = 0 },
                        icon = { Icon(KhanIcons.Chat, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_chat)) }
                    )
                    NavigationBarItem(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        icon = { Icon(KhanIcons.Tune, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_models)) }
                    )
                    NavigationBarItem(
                        selected = tab == 2,
                        onClick = {
                            tab = 2
                            viewModel.refreshTelemetry()
                        },
                        icon = { Icon(KhanIcons.Memory, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_device)) }
                    )
                }
            }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding).imePadding()) {
                when (tab) {
                    0 -> ChatTab(
                        messages = state.messages,
                        generating = state.generating,
                        llmLoading = state.llmLoading,
                        hasActiveModel = state.activeLlm != null,
                        streamingFlow = viewModel.streamingFlow,
                        inputTextFlow = viewModel.inputText,
                        expectOpenThink = (state.thinkingCapability == ThinkingCapability.ALWAYS_ON ||
                            (state.thinkingCapability == ThinkingCapability.TOGGLEABLE && state.settings.enableThinking)) &&
                            viewModel.core.lastTemplateOpenedThink,
                        thinkingActive = state.thinkingCapability == ThinkingCapability.ALWAYS_ON ||
                            (state.thinkingCapability == ThinkingCapability.TOGGLEABLE && state.settings.enableThinking),
                        onInputChange = { viewModel.updateInputText(it) },
                        attachments = state.pendingAttachments,
                        onRemoveAttachment = { viewModel.removeAttachment(it) },
                        onOpenAttach = { showAttachSheet = true },
                        onOpenModels = { tab = 1 },
                        onOpenModelHub = { showModelHub = true },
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
                    1 -> ModelsTab(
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
                        onOpenModelHub = { showModelHub = true },
                        onLoadLlm = { viewModel.loadLlmModel(it) },
                        onReloadActive = { viewModel.reloadActiveModel() },
                        onPairMmproj = { model, path -> viewModel.pairMmproj(model, path) },
                        onRenameModel = { model, name -> viewModel.renameModel(model, name) },
                        onDeleteModel = { viewModel.deleteModel(it) }
                    )
                    2 -> DeviceInfoTab(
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
                    ) { Icon(KhanIcons.Image, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Image") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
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
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "DOCX"
                            attachPicker.launch(arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "*/*"))
                        }
                    ) { Icon(KhanIcons.Description, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("DOCX") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            showAttachSheet = false
                            pendingAttachKind = "TXT"
                            attachPicker.launch(arrayOf("text/*", "*/*"))
                        }
                    ) { Icon(KhanIcons.Description, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("TXT / Code") }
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
