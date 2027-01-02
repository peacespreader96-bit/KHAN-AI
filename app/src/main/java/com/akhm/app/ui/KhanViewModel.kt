package com.akhm.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.akhm.app.data.models.ChatAttachment
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.data.models.Conversation
import com.akhm.app.data.models.DiffusionMode
import com.akhm.app.data.models.DiffusionProfile
import com.akhm.app.data.models.InferenceSettings
import com.akhm.app.data.models.LocalModel
import com.akhm.app.data.models.ModelRuntimeInfo
import com.akhm.app.data.models.SpeedReport
import com.akhm.app.inference.AkhmCore
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class KhanUiState(
    val conversations: List<Conversation> = emptyList(),
    val activeConversationId: Long = -1L,
    val messages: List<ChatMessage> = emptyList(),
    val models: List<LocalModel> = emptyList(),
    val activeLlm: LocalModel? = null,
    val activeLlmInfo: ModelRuntimeInfo = ModelRuntimeInfo(),
    val activeSd: LocalModel? = null,
    val settings: InferenceSettings = InferenceSettings(),
    val pendingAttachments: List<ChatAttachment> = emptyList(),
    val isLoadingModel: Boolean = false,
    val isGenerating: Boolean = false,
    val imageMode: Boolean = false,
    val streamingPlainText: String = "",
    val sdProgressLabel: String = "",
    val statusNotice: String = "",
    val pendingDiffusionModeModel: LocalModel? = null,
    val lastSpeedReport: SpeedReport? = null
)

class KhanViewModel(application: Application) : AndroidViewModel(application) {
    private val core = AkhmCore(application)
    private val _ui = MutableStateFlow(KhanUiState())
    val ui: StateFlow<KhanUiState> = _ui.asStateFlow()

    private var activeJob: Job? = null

    init {
        AkhmLogger.init(application)
        core.onEngineNotice = { msg -> setNotice(msg) }
        core.onEngineCrash = { msg ->
            _ui.update {
                it.copy(
                    activeLlm = null,
                    activeLlmInfo = ModelRuntimeInfo(),
                    activeSd = null,
                    isGenerating = false,
                    isLoadingModel = false,
                    streamingPlainText = "",
                    sdProgressLabel = "",
                    statusNotice = msg
                )
            }
        }
        bootstrap()
    }

    private fun bootstrap() {
        viewModelScope.launch(Dispatchers.IO) {
            val settings = core.loadSettings()
            val models = core.db.listModels()
            var convs = core.db.listConversations()
            if (convs.isEmpty()) {
                core.db.createConversation("New Chat")
                convs = core.db.listConversations()
            }
            val activeId = convs.first().id
            core.activeConversationId = activeId
            val msgs = core.db.listMessages(activeId)

            val lastSdPath = core.getLastPickedSdPath()
            val lastSd = models.firstOrNull { it.type == "DIFFUSION" && it.path == lastSdPath }
                ?: models.firstOrNull { it.type == "DIFFUSION" }

            _ui.update {
                it.copy(
                    conversations = convs,
                    activeConversationId = activeId,
                    messages = msgs,
                    models = models,
                    activeSd = lastSd,
                    settings = settings
                )
            }

            // Remember the model last picked by the user (only if not crash-loop guarded)
            val lastLlmPath = core.getLastPickedLlmPath()
            val lastLlm = models.firstOrNull { it.type == "GGUF" && it.path == lastLlmPath }
            if (lastLlm != null && !core.engineClient.isCrashLoopBlocked(lastLlm.fingerprint)) {
                selectLlmModel(lastLlm, userInitiated = false)
            }
        }
    }

    fun setNotice(message: String) {
        _ui.update { it.copy(statusNotice = message) }
    }

    fun clearNotice() {
        _ui.update { it.copy(statusNotice = "") }
    }

    fun toggleImageMode() {
        _ui.update { state ->
            val next = !state.imageMode
            if (next && state.models.none { it.type == "DIFFUSION" }) {
                state.copy(
                    imageMode = false,
                    statusNotice = "No image model imported. Open Model in [+] to import a diffusion model."
                )
            } else {
                state.copy(imageMode = next, statusNotice = "")
            }
        }
    }

    fun importModel(uri: Uri) {
        viewModelScope.launch {
            _ui.update { it.copy(isLoadingModel = true, statusNotice = "Inspecting and importing file…") }
            when (val res = core.importModelFromUri(uri)) {
                is AkhmCore.ImportOutcome.Imported -> {
                    val models = withContext(Dispatchers.IO) { core.db.listModels() }
                    _ui.update {
                        it.copy(
                            models = models,
                            isLoadingModel = false,
                            pendingDiffusionModeModel = if (res.needsDiffusionModeChoice) res.model else null,
                            statusNotice = "Imported ${res.model.name}."
                        )
                    }
                    if (res.model.type == "GGUF") {
                        selectLlmModel(res.model, userInitiated = true)
                    } else if (res.model.type == "DIFFUSION") {
                        core.setLastPickedSdPath(res.model.path)
                        _ui.update { it.copy(activeSd = res.model) }
                    }
                }
                is AkhmCore.ImportOutcome.Error -> {
                    _ui.update { it.copy(isLoadingModel = false, statusNotice = res.message) }
                }
            }
        }
    }

    fun confirmDiffusionMode(model: LocalModel, mode: DiffusionMode) {
        val current = model.diffusionProfile()
        val updated = current.copy(
            mode = mode,
            steps = mode.defaultSteps,
            cfgScale = mode.defaultCfg,
            sampler = mode.defaultSampler
        )
        updateDiffusionProfile(model, updated)
        _ui.update { it.copy(pendingDiffusionModeModel = null) }
    }

    fun updateDiffusionProfile(model: LocalModel, profile: DiffusionProfile) {
        viewModelScope.launch(Dispatchers.IO) {
            core.db.updateDiffusionProfile(model.id, profile.toJson())
            val models = core.db.listModels()
            val updated = models.firstOrNull { it.id == model.id }
            _ui.update {
                it.copy(
                    models = models,
                    activeSd = if (it.activeSd?.id == model.id) updated else it.activeSd
                )
            }
        }
    }

    fun pairMmproj(llmModel: LocalModel, mmprojPath: String) {
        viewModelScope.launch(Dispatchers.IO) {
            core.db.updateModelMmproj(llmModel.id, mmprojPath)
            val models = core.db.listModels()
            val refreshed = models.firstOrNull { it.id == llmModel.id }
            _ui.update { it.copy(models = models) }
            if (refreshed != null && core.loadedLlm?.id == llmModel.id) {
                selectLlmModel(refreshed, userInitiated = true)
            }
        }
    }

    fun selectLlmModel(model: LocalModel, userInitiated: Boolean = true) {
        viewModelScope.launch {
            _ui.update { it.copy(isLoadingModel = true, imageMode = false, statusNotice = "Loading ${model.name}…") }
            when (val res = core.loadLlmModel(model, overrideUserRetry = userInitiated)) {
                is AkhmCore.LoadResult.Ready -> {
                    _ui.update {
                        it.copy(
                            activeLlm = model,
                            activeLlmInfo = res.info,
                            isLoadingModel = false,
                            statusNotice = res.notice
                        )
                    }
                }
                is AkhmCore.LoadResult.Error -> {
                    _ui.update {
                        it.copy(
                            isLoadingModel = false,
                            statusNotice = res.message
                        )
                    }
                }
            }
        }
    }

    fun selectSdModel(model: LocalModel) {
        core.setLastPickedSdPath(model.path)
        _ui.update { it.copy(activeSd = model, imageMode = true, statusNotice = "Selected ${model.name} for image generation.") }
    }

    fun deleteModel(model: LocalModel) {
        viewModelScope.launch(Dispatchers.IO) {
            core.onModelDeleted(model)
            val models = core.db.listModels()
            _ui.update { state ->
                state.copy(
                    models = models,
                    activeLlm = if (state.activeLlm?.id == model.id) null else state.activeLlm,
                    activeLlmInfo = if (state.activeLlm?.id == model.id) ModelRuntimeInfo() else state.activeLlmInfo,
                    activeSd = if (state.activeSd?.id == model.id) null else state.activeSd
                )
            }
        }
    }

    fun saveSettings(newSettings: InferenceSettings) {
        viewModelScope.launch(Dispatchers.IO) {
            core.saveSettings(newSettings)
            _ui.update { it.copy(settings = newSettings) }
            if (newSettings.systemPrompt.isNotBlank() && core.loadedLlm != null) {
                core.predecodeSystemPrompt(
                    newSettings.systemPrompt,
                    newSettings.enableThinking && core.loadedLlmInfo.supportsThinking
                )
            }
        }
    }

    // ---- Conversations ----

    fun startNewChat() {
        viewModelScope.launch(Dispatchers.IO) {
            core.saveActiveChatKvState()
            val newId = core.db.createConversation("New Chat")
            core.activeConversationId = newId
            val convs = core.db.listConversations()
            core.engineClient.withService { it.llmTrimCache() }
            val settings = _ui.value.settings
            if (settings.systemPrompt.isNotBlank() && core.loadedLlm != null) {
                core.predecodeSystemPrompt(
                    settings.systemPrompt,
                    settings.enableThinking && core.loadedLlmInfo.supportsThinking
                )
            }
            _ui.update {
                it.copy(
                    conversations = convs,
                    activeConversationId = newId,
                    messages = emptyList(),
                    pendingAttachments = emptyList(),
                    streamingPlainText = "",
                    statusNotice = ""
                )
            }
        }
    }

    fun switchConversation(conversationId: Long) {
        if (conversationId == _ui.value.activeConversationId) return
        viewModelScope.launch(Dispatchers.IO) {
            core.saveActiveChatKvState()
            core.activeConversationId = conversationId
            val msgs = core.db.listMessages(conversationId)
            val restored = core.restoreChatKvState(conversationId)
            if (!restored) {
                core.engineClient.withService { it.llmTrimCache() }
            }
            _ui.update {
                it.copy(
                    activeConversationId = conversationId,
                    messages = msgs,
                    pendingAttachments = emptyList(),
                    streamingPlainText = ""
                )
            }
        }
    }

    fun deleteConversation(conversationId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            core.onConversationDeleted(conversationId)
            var convs = core.db.listConversations()
            if (convs.isEmpty()) {
                core.db.createConversation("New Chat")
                convs = core.db.listConversations()
            }
            val nextId = if (_ui.value.activeConversationId == conversationId) {
                convs.first().id
            } else {
                _ui.value.activeConversationId
            }
            core.activeConversationId = nextId
            val msgs = core.db.listMessages(nextId)
            _ui.update {
                it.copy(
                    conversations = convs,
                    activeConversationId = nextId,
                    messages = msgs
                )
            }
        }
    }

    // ---- Attachments ----

    fun attachPhoto(uri: Uri) {
        viewModelScope.launch {
            val att = core.importPhotoAttachment(uri)
            if (att != null) {
                _ui.update { it.copy(pendingAttachments = it.pendingAttachments + att, imageMode = false) }
            } else {
                setNotice("Could not read selected photo.")
            }
        }
    }

    fun attachFile(uri: Uri) {
        viewModelScope.launch {
            val (list, note) = core.importFileAttachment(uri)
            _ui.update {
                it.copy(
                    pendingAttachments = it.pendingAttachments + list,
                    imageMode = false,
                    statusNotice = note
                )
            }
        }
    }

    fun removePendingAttachment(index: Int) {
        _ui.update { state ->
            state.copy(pendingAttachments = state.pendingAttachments.filterIndexed { i, _ -> i != index })
        }
    }

    // ---- Send / Stop ----

    fun send(inputText: String) {
        val text = inputText.trim()
        val state = _ui.value
        if (state.isGenerating || state.isLoadingModel) return
        if (text.isEmpty() && state.pendingAttachments.isEmpty()) return

        if (state.imageMode) {
            sendImagePrompt(text)
        } else {
            sendChatMessage(text, state.pendingAttachments)
        }
    }

    private fun sendChatMessage(text: String, attachments: List<ChatAttachment>) {
        val convId = _ui.value.activeConversationId
        if (convId <= 0L) return

        val llmPrompt = buildString {
            val imgCount = attachments.count { it.kind == "IMAGE" }
            repeat(imgCount) { append(AkhmValidators.MEDIA_MARKER).append('\n') }
            for (att in attachments) {
                if (att.extractedText.isNotBlank()) {
                    append("[File: ${att.name}]\n${att.extractedText}\n\n")
                }
            }
            append(text)
        }.trim()

        val summary = attachments.joinToString(", ") { it.name }
        val imgPaths = attachments.filter { it.kind == "IMAGE" && it.localPath.isNotBlank() }.map { it.localPath }

        val userMsg = ChatMessage(
            conversationId = convId,
            role = "user",
            content = text.ifBlank { summary },
            attachmentsSummary = summary,
            llmPrompt = llmPrompt,
            imagePaths = imgPaths
        )

        activeJob = viewModelScope.launch {
            val historyAfterInsert = withContext(Dispatchers.IO) {
                core.db.insertMessage(userMsg)
                if (_ui.value.messages.isEmpty()) {
                    core.db.updateConversationTitle(convId, text.ifBlank { summary }.take(48))
                }
                core.db.listMessages(convId)
            }
            val convs = withContext(Dispatchers.IO) { core.db.listConversations() }
            _ui.update {
                it.copy(
                    conversations = convs,
                    messages = historyAfterInsert,
                    pendingAttachments = emptyList(),
                    isGenerating = true,
                    streamingPlainText = "",
                    statusNotice = ""
                )
            }

            // Stream plain text with 75 ms UI throttle (within 50-100 ms spec)
            val streamBuf = StringBuilder()
            val flushJob = launch {
                while (true) {
                    delay(75L)
                    val snap = synchronized(streamBuf) { streamBuf.toString() }
                    if (snap != _ui.value.streamingPlainText) {
                        _ui.update { it.copy(streamingPlainText = snap) }
                    }
                }
            }

            val res = core.generateChatReply(
                history = historyAfterInsert,
                settings = _ui.value.settings,
                attachments = attachments,
                onTokenChunk = { piece ->
                    synchronized(streamBuf) { streamBuf.append(piece) }
                }
            )
            flushJob.cancel()

            if (res.error.isNotBlank() && res.fullRawText.isBlank()) {
                _ui.update {
                    it.copy(
                        isGenerating = false,
                        streamingPlainText = "",
                        statusNotice = res.error
                    )
                }
                return@launch
            }

            val split = AkhmValidators.splitThinkingBlocks(res.fullRawText, expectOpenThink = res.openedThinkInPrompt)
            val activeModelName = core.loadedLlm?.name ?: _ui.value.activeLlm?.name ?: ""
            val assistantMsg = ChatMessage(
                conversationId = convId,
                role = "assistant",
                content = split.answer.ifBlank { res.fullRawText },
                thinking = split.thinking,
                tps = res.metrics.decodeTps,
                modelLabel = activeModelName
            )

            val updatedMsgs = withContext(Dispatchers.IO) {
                core.db.insertMessage(assistantMsg)
                core.db.listMessages(convId)
            }
            _ui.update {
                it.copy(
                    messages = updatedMsgs,
                    activeLlm = core.loadedLlm ?: it.activeLlm,
                    activeLlmInfo = core.loadedLlmInfo,
                    isGenerating = false,
                    streamingPlainText = "",
                    lastSpeedReport = res.speedReport ?: it.lastSpeedReport
                )
            }
        }
    }

    private fun sendImagePrompt(prompt: String) {
        val convId = _ui.value.activeConversationId
        if (convId <= 0L || prompt.isBlank()) return

        val userMsg = ChatMessage(
            conversationId = convId,
            role = "user",
            content = prompt
        )

        activeJob = viewModelScope.launch {
            val historyAfterInsert = withContext(Dispatchers.IO) {
                core.db.insertMessage(userMsg)
                if (_ui.value.messages.isEmpty()) {
                    core.db.updateConversationTitle(convId, prompt.take(48))
                }
                core.db.listMessages(convId)
            }
            val convs = withContext(Dispatchers.IO) { core.db.listConversations() }
            _ui.update {
                it.copy(
                    conversations = convs,
                    messages = historyAfterInsert,
                    isGenerating = true,
                    sdProgressLabel = "Preparing image model…",
                    statusNotice = ""
                )
            }

            val res = core.generateImage(prompt) { step, total, sec ->
                val label = if (total > 0) {
                    "Step $step / $total (${"%.1f".format(sec)}s/step)"
                } else {
                    "Generating image…"
                }
                _ui.update { it.copy(sdProgressLabel = label) }
            }

            if (res.error.isNotBlank() || res.imagePath.isBlank()) {
                _ui.update {
                    it.copy(
                        isGenerating = false,
                        sdProgressLabel = "",
                        statusNotice = res.error.ifBlank { "Image generation failed." }
                    )
                }
                return@launch
            }

            val sdName = core.loadedSd?.name ?: _ui.value.activeSd?.name ?: "Image"
            val assistantMsg = ChatMessage(
                conversationId = convId,
                role = "assistant",
                content = "",
                tps = res.secPerStep.toFloat(),
                modelLabel = "$sdName · ${"%.2f".format(res.secPerStep)} s/step",
                imagePaths = listOf(res.imagePath)
            )
            val updatedMsgs = withContext(Dispatchers.IO) {
                core.db.insertMessage(assistantMsg)
                core.db.listMessages(convId)
            }
            _ui.update {
                it.copy(
                    messages = updatedMsgs,
                    activeSd = core.loadedSd ?: it.activeSd,
                    activeLlm = core.loadedLlm,
                    isGenerating = false,
                    sdProgressLabel = "",
                    lastSpeedReport = res.speedReport ?: it.lastSpeedReport
                )
            }
        }
    }

    fun stop() {
        core.stopActiveOperation()
        _ui.update { it.copy(isGenerating = false, isLoadingModel = false, sdProgressLabel = "") }
    }

    fun onAppBackground() {
        viewModelScope.launch(Dispatchers.IO) {
            core.saveActiveChatKvState()
        }
    }

    // ---- Speed report copy & inline image Save / Share ----

    fun copySpeedReport(context: Context) {
        val report = _ui.value.lastSpeedReport ?: core.lastSpeedReport
        if (report == null) {
            setNotice("No speed report available yet.")
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("KHAN-AI Speed Report", report.formatLocalReport()))
        setNotice("Speed report copied.")
    }

    fun saveImageToGallery(context: Context, imagePath: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val file = File(imagePath)
            if (!file.exists()) {
                setNotice("Image file not found.")
                return@launch
            }
            val ok = runCatching {
                val cv = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "KHAN_${System.currentTimeMillis()}.png")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/KHAN-AI")
                    }
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                    ?: return@runCatching false
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { inp -> inp.copyTo(out) }
                } != null
            }.getOrDefault(false)
            setNotice(if (ok) "Image saved to gallery." else "Could not save image.")
        }
    }

    fun shareImage(context: Context, imagePath: String) {
        val file = File(imagePath)
        if (!file.exists()) {
            setNotice("Image file not found.")
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share image"))
        }.onFailure {
            setNotice("Could not share image.")
        }
    }

    override fun onCleared() {
        core.shutdown()
        super.onCleared()
    }
}
