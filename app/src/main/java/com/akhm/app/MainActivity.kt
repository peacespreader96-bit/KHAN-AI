package com.akhm.app

import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.akhm.app.ui.KhanViewModel
import com.akhm.app.ui.chat.ChatScreen
import com.akhm.app.ui.sheets.ActionSheet
import com.akhm.app.ui.sheets.ChatsSheet
import com.akhm.app.ui.sheets.DiffusionModePickerDialog
import com.akhm.app.ui.sheets.ModelSheet
import com.akhm.app.ui.sheets.SettingsSheet
import com.akhm.app.ui.theme.KhanTheme

class MainActivity : ComponentActivity() {
    private val viewModel: KhanViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.parseColor("#060908")),
            navigationBarStyle = SystemBarStyle.dark(Color.parseColor("#060908"))
        )
        super.onCreate(savedInstanceState)

        setContent {
            KhanTheme {
                val state by viewModel.ui.collectAsState()
                val context = LocalContext.current

                // Keep screen on while generating or loading
                LaunchedEffect(state.isGenerating, state.isLoadingModel) {
                    if (state.isGenerating || state.isLoadingModel) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                var showActionSheet by remember { mutableStateOf(false) }
                var showModelSheet by remember { mutableStateOf(false) }
                var showChatsSheet by remember { mutableStateOf(false) }
                var showSettingsSheet by remember { mutableStateOf(false) }

                val importModelLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) viewModel.importModel(uri)
                }

                val pickPhotoLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.GetContent()
                ) { uri ->
                    if (uri != null) viewModel.attachPhoto(uri)
                }

                val pickFileLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) viewModel.attachFile(uri)
                }

                ChatScreen(
                    state = state,
                    onOpenActionSheet = { showActionSheet = true },
                    onOpenChats = { showChatsSheet = true },
                    onImportModel = { importModelLauncher.launch(arrayOf("*/*")) },
                    onSend = { viewModel.send(it) },
                    onStop = { viewModel.stop() },
                    onRemoveAttachment = { viewModel.removePendingAttachment(it) },
                    onCopySpeedReport = { viewModel.copySpeedReport(context) },
                    onSaveImage = { viewModel.saveImageToGallery(context, it) },
                    onShareImage = { viewModel.shareImage(context, it) },
                    onDismissNotice = { viewModel.clearNotice() }
                )

                if (showActionSheet) {
                    ActionSheet(
                        imageModeActive = state.imageMode,
                        onDismiss = { showActionSheet = false },
                        onPickPhoto = { pickPhotoLauncher.launch("image/*") },
                        onPickFile = { pickFileLauncher.launch(arrayOf("application/pdf", "text/*")) },
                        onToggleCreateImage = { viewModel.toggleImageMode() },
                        onOpenModels = { showModelSheet = true },
                        onOpenChats = { showChatsSheet = true },
                        onOpenSettings = { showSettingsSheet = true }
                    )
                }

                if (showModelSheet) {
                    ModelSheet(
                        models = state.models,
                        activeLlmPath = state.activeLlm?.path ?: "",
                        activeSdPath = state.activeSd?.path ?: "",
                        onDismiss = { showModelSheet = false },
                        onImportModel = { importModelLauncher.launch(arrayOf("*/*")) },
                        onSelectLlm = { viewModel.selectLlmModel(it, userInitiated = true) },
                        onSelectSd = { viewModel.selectSdModel(it) },
                        onDeleteModel = { viewModel.deleteModel(it) },
                        onPairMmproj = { llm, mmprojPath -> viewModel.pairMmproj(llm, mmprojPath) },
                        onUpdateDiffusionProfile = { sd, profile -> viewModel.updateDiffusionProfile(sd, profile) }
                    )
                }

                if (showChatsSheet) {
                    ChatsSheet(
                        conversations = state.conversations,
                        activeConversationId = state.activeConversationId,
                        onDismiss = { showChatsSheet = false },
                        onNewChat = { viewModel.startNewChat() },
                        onSelectChat = { viewModel.switchConversation(it) },
                        onDeleteChat = { viewModel.deleteConversation(it) }
                    )
                }

                if (showSettingsSheet) {
                    SettingsSheet(
                        settings = state.settings,
                        modelSupportsThinking = state.activeLlmInfo.supportsThinking,
                        onDismiss = { showSettingsSheet = false },
                        onSave = { viewModel.saveSettings(it) }
                    )
                }

                state.pendingDiffusionModeModel?.let { sdModel ->
                    DiffusionModePickerDialog(
                        modelName = sdModel.name,
                        onSelect = { mode -> viewModel.confirmDiffusionMode(sdModel, mode) }
                    )
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppBackground()
    }
}
