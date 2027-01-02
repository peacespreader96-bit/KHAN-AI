package com.akhm.app.ui

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.Debug
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.akhm.app.data.models.ChatAttachment
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.data.models.Conversation
import com.akhm.app.data.models.DeviceHealth
import com.akhm.app.data.models.InferenceMetrics
import com.akhm.app.data.models.InferenceSettings
import com.akhm.app.data.models.LocalModel
import com.akhm.app.data.models.ThinkingCapability
import com.akhm.app.inference.AkhmCore
import com.akhm.app.ui.device.BenchmarkUiState
import com.akhm.app.ui.models.ImportProgressState
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

data class AppUiState(
    val settings: InferenceSettings = InferenceSettings(),
    val settingsLoaded: Boolean = false,
    val showWelcomeDialog: Boolean = false,
    val deviceHealth: DeviceHealth = DeviceHealth(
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
    ),
    val logPreview: String = "",
    val conversations: List<Conversation> = emptyList(),
    val activeConvId: Long = -1L,
    val messages: List<ChatMessage> = emptyList(),
    val models: List<LocalModel> = emptyList(),
    val activeLlm: LocalModel? = null,
    val hasVision: Boolean = false,
    val thinkingCapability: ThinkingCapability = ThinkingCapability.UNSUPPORTED,
    val thinkingStyle: String = "NONE",
    val lastMetrics: InferenceMetrics? = null,
    val governorNotice: String = "",
    val visionWarning: String = "",
    val needsReload: Boolean = false,
    val llmLoading: Boolean = false,
    val generating: Boolean = false,
    val activeGenId: Long = 0L,
    val inputText: String = "",
    val pendingAttachments: List<ChatAttachment> = emptyList(),
    val importProgress: ImportProgressState = ImportProgressState(),
    val benchmarkState: BenchmarkUiState = BenchmarkUiState()
)

class KhanViewModel(application: Application) : AndroidViewModel(application) {
    val core = AkhmCore(application.applicationContext)

    private val _uiState = MutableStateFlow(AppUiState())
    val uiState: StateFlow<AppUiState> = _uiState.asStateFlow()

    private val _streamingFlow = MutableStateFlow("")
    val streamingFlow: StateFlow<String> = _streamingFlow.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private var saveSettingsJob: Job? = null
    private var importJob: Job? = null
    private var benchmarkJob: Job? = null

    init {
        hydrateInitial()
    }

    private fun hydrateInitial() {
        viewModelScope.launch {
            val loadedSettings = withContext(Dispatchers.IO) { core.loadSettings() }
            val crashedPath = withContext(Dispatchers.IO) { core.checkAndRecordPreviousLoadCrash() }
            val (convs, convId, msgs, mdls, health, shouldShowWelcome) = withContext(Dispatchers.IO) {
                var cList = core.db.listConversations()
                val hadMessages = core.db.hasAnyMessage()
                val hadModels = core.db.hasAnyModel()
                val showWelcome = if (!core.isOnboardingDone()) {
                    if (hadMessages || hadModels) {
                        core.markOnboardingDone()
                        false
                    } else {
                        true
                    }
                } else {
                    false
                }
                val cid = cList.firstOrNull()?.id ?: core.db.createConversation("New Chat").also {
                    cList = core.db.listConversations()
                }
                val mList = core.db.listMessages(cid)
                val mdlList = core.db.listModels()
                val h = core.inspectDeviceHealth()
                HydrationBundle(cList, cid, mList, mdlList, h, showWelcome)
            }
            _uiState.update {
                it.copy(
                    settings = loadedSettings,
                    settingsLoaded = true,
                    showWelcomeDialog = shouldShowWelcome,
                    conversations = convs,
                    activeConvId = convId,
                    messages = msgs,
                    models = mdls,
                    deviceHealth = health,
                    logPreview = AkhmLogger.readRecentLogs()
                )
            }
            if (!crashedPath.isNullOrBlank()) {
                _snackbarEvents.tryEmit("Previous load of ${File(crashedPath).name} crashed; auto-reload skipped.")
            }
        }
    }

    fun dismissWelcomeDialog() {
        core.markOnboardingDone()
        _uiState.update { it.copy(showWelcomeDialog = false) }
    }

    fun updateSettings(newSettings: InferenceSettings) {
        _uiState.update {
            it.copy(
                settings = newSettings,
                needsReload = core.needsReloadForSettings(newSettings)
            )
        }
        saveSettingsJob?.cancel()
        saveSettingsJob = viewModelScope.launch {
            delay(250L)
            withContext(Dispatchers.IO) { core.saveSettings(newSettings) }
        }
    }

    fun updateInputText(text: String) {
        _uiState.update { it.copy(inputText = text) }
    }

    fun removeAttachment(att: ChatAttachment) {
        _uiState.update { it.copy(pendingAttachments = it.pendingAttachments - att) }
    }

    fun prepareAttachment(uri: Uri, kind: String) {
        viewModelScope.launch {
            core.prepareAttachment(uri, kind, _uiState.value.settings.visionMaxTokens)
                .onSuccess { att ->
                    _uiState.update { it.copy(pendingAttachments = it.pendingAttachments + att) }
                }
                .onFailure { err ->
                    _snackbarEvents.tryEmit(err.message ?: "Attachment failed. Check file format and try again.")
                }
        }
    }

    fun importModel(uri: Uri, expectedType: String) {
        if (_uiState.value.importProgress.active) return
        importJob = viewModelScope.launch {
            val displayName = withContext(Dispatchers.IO) { core.queryDisplayName(uri) }
            _uiState.update {
                it.copy(importProgress = ImportProgressState(active = true, fileName = displayName))
            }
            try {
                val res = core.importModelAtomic(uri, expectedType) { copied, total ->
                    _uiState.update {
                        it.copy(
                            importProgress = ImportProgressState(
                                active = true,
                                fileName = displayName,
                                copiedBytes = copied,
                                totalBytes = total
                            )
                        )
                    }
                }
                res.onSuccess {
                    refreshDb()
                    _snackbarEvents.tryEmit("Imported ${it.name}.")
                }.onFailure { err ->
                    _snackbarEvents.tryEmit(err.message ?: "Model import failed.")
                }
            } catch (_: CancellationException) {
                _snackbarEvents.tryEmit("Import cancelled.")
            } finally {
                _uiState.update { it.copy(importProgress = ImportProgressState()) }
            }
        }
    }

    fun cancelImport() {
        importJob?.cancel()
        importJob = null
    }

    fun refreshDb(targetConvId: Long = _uiState.value.activeConvId) {
        viewModelScope.launch {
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
                DbBundle(cList, resolvedCid, mList, mdlList)
            }
            _uiState.update {
                it.copy(
                    conversations = convs,
                    activeConvId = cid,
                    messages = msgs,
                    models = mdls
                )
            }
        }
    }

    fun refreshTelemetry() {
        viewModelScope.launch {
            val health = withContext(Dispatchers.IO) { core.inspectDeviceHealth() }
            _uiState.update {
                it.copy(
                    deviceHealth = health,
                    logPreview = AkhmLogger.readRecentLogs()
                )
            }
        }
    }

    fun clearLogs() {
        AkhmLogger.clearLogs(getApplication())
        _uiState.update { it.copy(logPreview = AkhmLogger.readRecentLogs()) }
    }

    fun createNewConversation() {
        viewModelScope.launch {
            val newId = withContext(Dispatchers.IO) { core.db.createConversation("New Chat") }
            refreshDb(newId)
        }
    }

    fun deleteConversation(convId: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { core.db.deleteConversation(convId) }
            refreshDb()
        }
    }

    fun loadLlmModel(model: LocalModel) {
        val state = _uiState.value
        if (state.llmLoading || state.generating) return
        viewModelScope.launch {
            _uiState.update { it.copy(llmLoading = true) }
            val resolvedMmproj = withContext(Dispatchers.IO) { core.resolveMmprojPath(model, state.models) }
            val ok = core.loadLlm(model, state.settings, resolvedMmproj)
            if (ok) {
                _uiState.update {
                    it.copy(
                        llmLoading = false,
                        activeLlm = model,
                        hasVision = core.activeHasVision,
                        thinkingCapability = core.activeThinkingCapability,
                        thinkingStyle = core.activeThinkingStyle,
                        lastMetrics = null,
                        governorNotice = core.lastGovernorNotice,
                        visionWarning = core.lastVisionWarning,
                        needsReload = false
                    )
                }
                if (core.lastVisionWarning.isNotBlank()) {
                    _snackbarEvents.tryEmit(core.lastVisionWarning)
                }
            } else {
                val err = core.lastNativeError().ifBlank { "Check RAM headroom or file integrity." }
                _uiState.update {
                    it.copy(
                        llmLoading = false,
                        activeLlm = null,
                        hasVision = false,
                        thinkingCapability = ThinkingCapability.UNSUPPORTED,
                        thinkingStyle = "NONE",
                        lastMetrics = null,
                        governorNotice = "",
                        visionWarning = "",
                        needsReload = false
                    )
                }
                _snackbarEvents.tryEmit("Failed to load ${model.name}: $err")
            }
            refreshTelemetry()
        }
    }

    fun reloadActiveModel() {
        _uiState.value.activeLlm?.let { loadLlmModel(it) }
    }

    fun pairMmproj(model: LocalModel, mmprojPath: String) {
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                core.db.updateModelMmproj(model.id, mmprojPath)
                core.db.listModels().firstOrNull { it.id == model.id }
            }
            refreshDb()
            if (updated != null && _uiState.value.activeLlm?.id == model.id) {
                loadLlmModel(updated)
            }
        }
    }

    fun renameModel(model: LocalModel, newName: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { core.db.renameModel(model.id, newName) }
            if (_uiState.value.activeLlm?.id == model.id) {
                _uiState.update { it.copy(activeLlm = it.activeLlm?.copy(name = newName)) }
            }
            refreshDb()
        }
    }

    fun deleteModel(model: LocalModel) {
        viewModelScope.launch {
            val active = _uiState.value.activeLlm
            if (active?.id == model.id || (model.type == "MMPROJ" && core.loadedConfig?.mmprojPath == model.path)) {
                core.unloadLlmSync()
                _uiState.update {
                    it.copy(
                        activeLlm = null,
                        hasVision = false,
                        thinkingCapability = ThinkingCapability.UNSUPPORTED,
                        thinkingStyle = "NONE",
                        lastMetrics = null,
                        needsReload = false
                    )
                }
            }
            withContext(Dispatchers.IO) { core.db.deleteModel(model) }
            refreshDb()
        }
    }

    fun stopGeneration() {
        core.stopLlm(_uiState.value.activeGenId)
    }

    fun sendUserMessage() {
        val state = _uiState.value
        val rawText = state.inputText.trim()
        if (rawText.isEmpty() && state.pendingAttachments.isEmpty()) return
        if (state.generating || state.activeConvId < 0L) return

        val atts = state.pendingAttachments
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

        val convId = state.activeConvId
        val wasEmpty = state.messages.isEmpty()
        _uiState.update { it.copy(inputText = "", pendingAttachments = emptyList()) }

        viewModelScope.launch {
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
            _uiState.update { it.copy(messages = updatedMsgs, conversations = updatedConvs) }
            launchGeneration(updatedMsgs, convId)
        }
    }

    fun editMessage(msg: ChatMessage) {
        val state = _uiState.value
        val keepPaths = msg.imagePaths.toSet()
        val restoredAtts = msg.imagePaths.map { p ->
            ChatAttachment(name = File(p).name, kind = "IMAGE", localPath = p)
        }
        _uiState.update {
            it.copy(
                inputText = msg.content,
                pendingAttachments = if (restoredAtts.isNotEmpty()) restoredAtts else it.pendingAttachments
            )
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                core.db.deleteMessagesFrom(state.activeConvId, msg.id, keepPaths = keepPaths)
            }
            refreshDb()
        }
    }

    fun regenerateMessage(msg: ChatMessage) {
        val state = _uiState.value
        if (state.generating) return
        val convId = state.activeConvId
        viewModelScope.launch {
            val updatedHistory = withContext(Dispatchers.IO) {
                core.db.deleteMessagesFrom(convId, msg.id)
                core.db.listMessages(convId)
            }
            _uiState.update { it.copy(messages = updatedHistory) }
            launchGeneration(updatedHistory, convId)
        }
    }

    private fun launchGeneration(historyForGen: List<ChatMessage>, convId: Long) {
        val state = _uiState.value
        if (state.activeLlm == null) {
            _snackbarEvents.tryEmit("Load an Active Model first in the Models tab or top bar.")
            return
        }
        val genId = core.nextGenId()
        _uiState.update { it.copy(activeGenId = genId, generating = true) }
        _streamingFlow.value = ""

        viewModelScope.launch {
            val utf8Accum = ByteArrayOutputStream(1024)
            var lastUiMs = 0L
            val tps = core.generateLlm(
                genId = genId,
                history = historyForGen,
                settings = _uiState.value.settings
            ) { chunk ->
                utf8Accum.write(chunk)
                val now = System.currentTimeMillis()
                if (now - lastUiMs >= 50L) {
                    lastUiMs = now
                    if (_uiState.value.activeGenId == genId) {
                        _streamingFlow.value = utf8Accum.toString("UTF-8")
                    }
                }
            }

            val finalRaw = utf8Accum.toString("UTF-8")
            val cur = _uiState.value
            val expectOpen = (cur.thinkingCapability == ThinkingCapability.ALWAYS_ON ||
                (cur.thinkingCapability == ThinkingCapability.TOGGLEABLE && cur.settings.enableThinking)) &&
                core.lastTemplateOpenedThink
            val updatedMsgs = if (tps >= 0f && finalRaw.isNotBlank()) {
                val split = AkhmValidators.splitThinkingBlocks(finalRaw, expectOpen)
                // A5: Keep unclosed reasoning in Thinking panel even when max_tokens hit before closing tag
                withContext(Dispatchers.IO) {
                    core.db.insertMessage(
                        ChatMessage(
                            conversationId = convId,
                            role = "assistant",
                            content = split.answer,
                            thinking = split.thinking,
                            tps = tps
                        )
                    )
                    core.db.listMessages(convId)
                }
            } else {
                null
            }

            _uiState.update {
                it.copy(
                    generating = false,
                    lastMetrics = core.lastMetrics,
                    governorNotice = core.lastGovernorNotice,
                    messages = updatedMsgs ?: it.messages
                )
            }
            _streamingFlow.value = ""
            if (tps < 0f) {
                val detail = core.lastNativeError().ifBlank { "Ensure a GGUF model is loaded." }
                _snackbarEvents.tryEmit("Generation error: $detail")
            } else if (finalRaw.isBlank()) {
                _snackbarEvents.tryEmit("Model returned empty output. Try toggling Thinking Off or reloading.")
            }
        }
    }

    fun runInAppBenchmark(appVersion: String, llamaCommit: String) {
        val state = _uiState.value
        val active = state.activeLlm ?: return
        if (state.benchmarkState.running || state.generating || state.llmLoading) return

        benchmarkJob = viewModelScope.launch {
            _uiState.update { it.copy(benchmarkState = BenchmarkUiState(running = true, statusText = "Computing model SHA-256...")) }
            try {
                val sha256 = withContext(Dispatchers.IO) {
                    active.sha256.ifBlank { computeFileSha256(File(active.path)) }
                }
                val benchSettings = state.settings.copy(temp = 0.0f, maxTokens = 128, enableThinking = false)
                val fixedPrompt = "Explain in three clear sentences how local on-device AI inference protects user privacy."
                val followUpPrompt = "Now summarize that in one bullet point."

                val runsArray = JSONArray()
                var peakPssKb = 0

                // 1 warm-up + 3 measured runs
                for (runIdx in 0..3) {
                    val label = if (runIdx == 0) "Warm-up" else "Measured run $runIdx/3"
                    _uiState.update { it.copy(benchmarkState = it.benchmarkState.copy(statusText = "$label (cold prompt)...")) }
                    val genId1 = core.nextGenId()
                    val msg1 = listOf(ChatMessage(conversationId = -1L, role = "user", content = fixedPrompt))
                    core.generateLlm(genId1, msg1, benchSettings) { }
                    val m1 = core.lastMetrics

                    val mi = Debug.MemoryInfo()
                    Debug.getMemoryInfo(mi)
                    peakPssKb = maxOf(peakPssKb, mi.totalPss)

                    if (runIdx > 0 && m1 != null) {
                        _uiState.update { it.copy(benchmarkState = it.benchmarkState.copy(statusText = "$label (follow-up)...")) }
                        val genId2 = core.nextGenId()
                        val msg2 = msg1 + listOf(
                            ChatMessage(conversationId = -1L, role = "assistant", content = "Local inference keeps data on your device."),
                            ChatMessage(conversationId = -1L, role = "user", content = followUpPrompt)
                        )
                        core.generateLlm(genId2, msg2, benchSettings) { }
                        val m2 = core.lastMetrics

                        Debug.getMemoryInfo(mi)
                        peakPssKb = maxOf(peakPssKb, mi.totalPss)

                        runsArray.put(JSONObject().apply {
                            put("run", runIdx)
                            put("cold_ttft_ms", m1.ttftMs)
                            put("cold_prefill_tps", m1.prefillTps)
                            put("cold_decode_tps", m1.decodeTps)
                            put("followup_ttft_ms", m2?.ttftMs ?: -1f)
                            put("followup_reused_tokens", m2?.reusedTokens ?: 0)
                            put("peak_pss_mb", peakPssKb / 1024.0)
                        })
                    }
                }

                val health = withContext(Dispatchers.IO) { core.inspectDeviceHealth() }
                val report = JSONObject().apply {
                    put("app", "KHAN-AI")
                    put("app_version", appVersion)
                    put("llama_cpp_commit", llamaCommit)
                    put("device_model", Build.MODEL)
                    put("soc", health.socLabel)
                    put("android_sdk", Build.VERSION.SDK_INT)
                    put("model_name", active.name)
                    put("model_sha256", sha256)
                    put("n_ctx", state.settings.nCtx)
                    put("kv_q8", state.settings.kvQ8)
                    put("use_mmap", state.settings.useMmap)
                    put("peak_pss_mb", peakPssKb / 1024.0)
                    put("thermal_label", health.thermalLabel)
                    put("thermal_headroom", if (health.thermalHeadroom.isNaN()) JSONObject.NULL else health.thermalHeadroom)
                    put("runs", runsArray)
                }.toString(2)

                _uiState.update {
                    it.copy(
                        benchmarkState = BenchmarkUiState(
                            running = false,
                            statusText = "Benchmark complete (3 measured runs, peak PSS ${peakPssKb / 1024} MB). Tap Copy JSON to export.",
                            lastJsonReport = report
                        )
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(benchmarkState = it.benchmarkState.copy(running = false, statusText = "Benchmark stopped.")) }
            } catch (t: Throwable) {
                _uiState.update { it.copy(benchmarkState = it.benchmarkState.copy(running = false, statusText = "Benchmark failed: ${t.message}")) }
            }
        }
    }

    fun stopBenchmark() {
        benchmarkJob?.cancel()
        core.stopLlm(Long.MAX_VALUE)
        _uiState.update { it.copy(benchmarkState = it.benchmarkState.copy(running = false, statusText = "Benchmark stopped.")) }
    }

    private fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(1024 * 1024)
            var n: Int
            while (inp.read(buf).also { n = it } != -1) {
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    override fun onCleared() {
        super.onCleared()
        core.shutdownAsync()
    }
}

private data class HydrationBundle(
    val conversations: List<Conversation>,
    val activeConvId: Long,
    val messages: List<ChatMessage>,
    val models: List<LocalModel>,
    val health: DeviceHealth,
    val showWelcome: Boolean
)

private data class DbBundle(
    val conversations: List<Conversation>,
    val activeConvId: Long,
    val messages: List<ChatMessage>,
    val models: List<LocalModel>
)
