package com.akhm.app.ui.hub

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.akhm.app.data.db.DownloadJobRecord
import com.akhm.app.data.models.RamFitLabel
import com.akhm.app.hub.CompatibilityTier
import com.akhm.app.hub.HfApiClient
import com.akhm.app.hub.HfApiException
import com.akhm.app.hub.HfDownloadableItem
import com.akhm.app.hub.HfModelSummary
import com.akhm.app.hub.HfRepoDetail
import com.akhm.app.hub.HfTokenStore
import com.akhm.app.hub.ModelDownloadManager
import com.akhm.app.ui.onboarding.openExternalUrl
import com.akhm.app.ui.theme.KhanIcons
import com.akhm.app.util.AkhmValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelHubDialog(
    availRamMb: Long,
    lowMemThresholdMb: Long,
    onModelsChanged: () -> Unit,
    onMessage: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val api = remember { HfApiClient() }

    var hubTab by remember { mutableIntStateOf(0) } // 0 = Browse, 1 = Downloads
    var query by remember { mutableStateOf("Qwen3") }
    var searching by remember { mutableStateOf(false) }
    var hasSearched by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchResults by remember { mutableStateOf<List<HfModelSummary>>(emptyList()) }

    var selectedRepo by remember { mutableStateOf<HfRepoDetail?>(null) }
    var repoFiles by remember { mutableStateOf<List<HfDownloadableItem>>(emptyList()) }
    var loadingRepo by remember { mutableStateOf(false) }
    var repoError by remember { mutableStateOf<String?>(null) }

    var showTokenDialog by remember { mutableStateOf(false) }
    var hasToken by remember { mutableStateOf(false) }
    var pendingMeteredDownload by remember { mutableStateOf<Triple<HfRepoDetail, HfDownloadableItem, Boolean>?>(null) }

    val jobs by ModelDownloadManager.jobs.collectAsState()
    val speeds by ModelDownloadManager.speeds.collectAsState()

    DisposableEffect(Unit) {
        ModelDownloadManager.setOnModelRegistered(onModelsChanged)
        onDispose {
            ModelDownloadManager.setOnModelRegistered(null)
        }
    }

    LaunchedEffect(Unit) {
        hasToken = withContext(Dispatchers.IO) { HfTokenStore.hasToken(context) }
        ModelDownloadManager.refreshFromDb(context)
    }

    fun runSearch(q: String) {
        scope.launch {
            searching = true
            searchError = null
            try {
                val tok = withContext(Dispatchers.IO) { HfTokenStore.loadToken(context) }
                val res = withContext(Dispatchers.IO) { api.searchGgufModels(q, limit = 30, token = tok) }
                searchResults = res
                hasSearched = true
            } catch (e: Exception) {
                searchError = e.message ?: "Unable to reach Hugging Face."
            } finally {
                searching = false
            }
        }
    }

    fun openRepo(repoId: String) {
        scope.launch {
            loadingRepo = true
            repoError = null
            repoFiles = emptyList()
            try {
                val tok = withContext(Dispatchers.IO) { HfTokenStore.loadToken(context) }
                val detail = withContext(Dispatchers.IO) { api.getRepoDetail(repoId, tok) }
                val files = withContext(Dispatchers.IO) { api.listRepoFiles(repoId, detail.commitSha, tok) }
                selectedRepo = detail
                repoFiles = files
            } catch (e: HfApiException) {
                repoError = e.message
            } catch (e: Exception) {
                repoError = e.message ?: "Failed to load repository files."
            } finally {
                loadingRepo = false
            }
        }
    }

    fun startDownloadConfirmed(repo: HfRepoDetail, item: HfDownloadableItem, includeMmproj: Boolean) {
        ModelDownloadManager.enqueueDownloadItem(
            context = context,
            repoId = repo.repoId,
            commitSha = repo.commitSha,
            item = item,
            includeMmproj = includeMmproj
        )
        hubTab = 1
        onMessage("Download started: ${item.displayName}")
    }

    fun requestDownload(repo: HfRepoDetail, item: HfDownloadableItem, includeMmproj: Boolean) {
        if (ModelDownloadManager.isMeteredNetwork(context)) {
            pendingMeteredDownload = Triple(repo, item, includeMmproj)
        } else {
            startDownloadConfirmed(repo, item, includeMmproj)
        }
    }

    LaunchedEffect(Unit) {
        runSearch(query)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Text(
                                text = selectedRepo?.repoId ?: "Model Hub (Hugging Face)",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        navigationIcon = {
                            if (selectedRepo != null && hubTab == 0) {
                                IconButton(onClick = { selectedRepo = null; repoError = null }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to search")
                                }
                            } else {
                                IconButton(onClick = onDismiss) {
                                    Icon(Icons.Default.Close, contentDescription = "Close Model Hub")
                                }
                            }
                        },
                        actions = {
                            IconButton(onClick = { showTokenDialog = true }) {
                                Icon(
                                    KhanIcons.Key,
                                    contentDescription = "Hugging Face token",
                                    tint = if (hasToken) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    )
                }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .imePadding()
                ) {
                    val activeCount = jobs.count { it.status == "RUNNING" || it.status == "QUEUED" || it.status == "PAUSED" }
                    PrimaryTabRow(selectedTabIndex = hubTab) {
                        Tab(
                            selected = hubTab == 0,
                            onClick = { hubTab = 0 },
                            text = { Text("Browse GGUF", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        )
                        Tab(
                            selected = hubTab == 1,
                            onClick = { hubTab = 1 },
                            text = { Text(if (activeCount > 0) "Downloads ($activeCount)" else "Downloads", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        )
                    }

                    if (hubTab == 0) {
                        if (selectedRepo != null) {
                            RepoDetailPane(
                                repo = selectedRepo!!,
                                files = repoFiles,
                                loading = loadingRepo,
                                error = repoError,
                                availRamMb = availRamMb,
                                lowMemThresholdMb = lowMemThresholdMb,
                                onOpenInBrowser = { url ->
                                    openExternalUrl(context, url, onMessage)
                                },
                                onOpenTokenDialog = { showTokenDialog = true },
                                onDownload = { item, withMmproj -> requestDownload(selectedRepo!!, item, withMmproj) }
                            )
                        } else {
                            SearchModelsPane(
                                query = query,
                                onQueryChange = { query = it },
                                onSearch = { runSearch(query) },
                                searching = searching,
                                hasSearched = hasSearched,
                                error = searchError,
                                results = searchResults,
                                onSelectRepo = { openRepo(it.repoId) }
                            )
                        }
                    } else {
                        DownloadsPane(
                            jobs = jobs,
                            speeds = speeds,
                            onPause = { ModelDownloadManager.pauseJob(it) },
                            onResume = { ModelDownloadManager.startJob(context, it) },
                            onCancel = { ModelDownloadManager.cancelJob(context, it) },
                            onRemoveCompleted = { ModelDownloadManager.removeCompletedJob(context, it) }
                        )
                    }
                }
            }
        }
    }

    if (showTokenDialog) {
        HfTokenDialog(
            hasToken = hasToken,
            onSave = { token ->
                showTokenDialog = false
                scope.launch {
                    val (ok, present) = withContext(Dispatchers.IO) {
                        val saved = HfTokenStore.saveToken(context, token)
                        saved to HfTokenStore.hasToken(context)
                    }
                    hasToken = present
                    onMessage(if (ok) "Hugging Face token saved securely." else "Could not save token.")
                }
            },
            onClear = {
                showTokenDialog = false
                scope.launch {
                    withContext(Dispatchers.IO) { HfTokenStore.clearToken(context) }
                    hasToken = false
                    onMessage("Hugging Face token cleared.")
                }
            },
            onDismiss = { showTokenDialog = false }
        )
    }

    pendingMeteredDownload?.let { (_, item, includeMmproj) ->
        val totalMb = (item.totalSizeBytes + if (includeMmproj) (item.suggestedMmproj?.sizeBytes ?: 0L) else 0L) / (1024L * 1024L)
        AlertDialog(
            onDismissRequest = { pendingMeteredDownload = null },
            title = { Text("Metered connection detected") },
            text = {
                Text("You are on mobile data or a metered network. Download ${item.displayName} (~$totalMb MB) anyway?")
            },
            confirmButton = {
                Button(onClick = {
                    val req = pendingMeteredDownload
                    pendingMeteredDownload = null
                    if (req != null) startDownloadConfirmed(req.first, req.second, req.third)
                }) { Text("Download anyway") }
            },
            dismissButton = {
                TextButton(onClick = { pendingMeteredDownload = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SearchModelsPane(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    searching: Boolean,
    hasSearched: Boolean,
    error: String?,
    results: List<HfModelSummary>,
    onSelectRepo: (HfModelSummary) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text("Search Hugging Face GGUF models") },
                placeholder = { Text("e.g. Qwen3, Gemma, Llama, SmolLM") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    if (!searching && query.isNotBlank()) onSearch()
                })
            )
            Button(onClick = onSearch, enabled = !searching && query.isNotBlank()) {
                Icon(Icons.Default.Search, contentDescription = "Search")
            }
        }

        Spacer(Modifier.height(8.dp))

        if (searching) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (!error.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
            ) {
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        if (!searching && hasSearched && results.isEmpty() && error.isNullOrBlank()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("No matching GGUF models found", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Try a broader search like Qwen3, Gemma, Llama, or SmolLM.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 6.dp)
        ) {
            items(results, key = { it.repoId }) { repo ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth().clickable { onSelectRepo(repo) }
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = repo.repoId,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (repo.gated) {
                                Icon(
                                    Icons.Default.Lock,
                                    contentDescription = "Gated repository",
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Text(
                            text = "${formatCompactCount(repo.downloads)} downloads • ${formatCompactCount(repo.likes)} likes" +
                                if (repo.gated) " • Gated (license required)" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RepoDetailPane(
    repo: HfRepoDetail,
    files: List<HfDownloadableItem>,
    loading: Boolean,
    error: String?,
    availRamMb: Long,
    lowMemThresholdMb: Long,
    onOpenInBrowser: (String) -> Unit,
    onOpenTokenDialog: () -> Unit,
    onDownload: (HfDownloadableItem, Boolean) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val compatLabel = when (repo.compatibility) {
                    CompatibilityTier.VERIFIED -> "Verified architecture"
                    CompatibilityTier.LIKELY -> "Likely compatible"
                    CompatibilityTier.UNSUPPORTED -> "Unsupported architecture"
                }
                Text(
                    text = "License: ${repo.license} • $compatLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Commit: ${repo.commitSha.take(10)} • ${formatCompactCount(repo.downloads)} downloads",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (repo.gated) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text(
                        text = "This repository is gated. Accept its license on Hugging Face in your browser, then add a read token.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onOpenInBrowser("https://huggingface.co/${repo.repoId}") }) {
                            Text("Open on HF", maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(onClick = onOpenTokenDialog) {
                            Text("Add Token", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        if (loading) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp))
            }
        }
        if (!error.isNullOrBlank()) {
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            items(files, key = { it.displayName }) { item ->
                var includeMmproj by remember(item.displayName) { mutableStateOf(item.suggestedMmproj != null) }
                val est = AkhmValidators.estimateRamFit(
                    modelSizeBytes = item.totalSizeBytes,
                    mmprojSizeBytes = if (includeMmproj) (item.suggestedMmproj?.sizeBytes ?: 0L) else 0L,
                    availRamMb = availRamMb,
                    lowMemThresholdMb = lowMemThresholdMb
                )
                val fitText = when (est.label) {
                    RamFitLabel.FITS -> "Fits (est. ~${est.totalEstimatedMb} MB RAM)"
                    RamFitLabel.TIGHT -> "Tight (est. ~${est.totalEstimatedMb} MB RAM)"
                    RamFitLabel.TOO_LARGE -> "Too large (est. ~${est.totalEstimatedMb} MB RAM)"
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = item.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "${item.quantLabel} • ${formatBytes(item.totalSizeBytes)} • $fitText",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (est.label == RamFitLabel.TOO_LARGE) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (item.suggestedMmproj != null && !item.isMmproj) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = includeMmproj, onCheckedChange = { includeMmproj = it })
                                Text(
                                    text = "Include Vision Encoder (${item.suggestedMmproj.fileName}, ${formatBytes(item.suggestedMmproj.sizeBytes)})",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Button(onClick = { onDownload(item, includeMmproj) }) {
                                Icon(KhanIcons.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Download", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadsPane(
    jobs: List<DownloadJobRecord>,
    speeds: Map<String, Long>,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onCancel: (String) -> Unit,
    onRemoveCompleted: (String) -> Unit
) {
    if (jobs.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("No downloads yet", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(
                "Browse Hugging Face GGUF models to download directly with resume and SHA-256 verification.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(jobs, key = { it.id }) { job ->
            val progress = if (job.expectedSize > 0L) {
                (job.downloadedBytes.toFloat() / job.expectedSize.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val pct = (progress * 100f).toInt()
            val speed = speeds[job.id] ?: 0L
            val statusLabel = when (job.status) {
                "RUNNING" -> if (job.expectedSize > 0L) "Downloading ($pct%)" else "Downloading"
                "PAUSED" -> if (job.expectedSize > 0L) "Paused ($pct%)" else "Paused"
                "QUEUED" -> "Queued"
                "COMPLETED" -> "Completed"
                "FAILED" -> "Failed"
                else -> job.status
            }
            val shaNote = if (job.expectedSha256.isBlank()) " • Unverified SHA" else ""

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(job.fileName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "${job.repoId} • $statusLabel$shaNote" +
                            if (speed > 0L) " • ${formatBytes(speed)}/s" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (job.status == "RUNNING" || job.status == "PAUSED" || job.status == "QUEUED") {
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        text = "${formatBytes(job.downloadedBytes)} / ${if (job.expectedSize > 0L) formatBytes(job.expectedSize) else "Unknown"}",
                        style = MaterialTheme.typography.labelSmall
                    )
                    if (job.errorMessage.isNotBlank()) {
                        Text(
                            text = job.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when (job.status) {
                            "RUNNING" -> {
                                OutlinedButton(onClick = { onPause(job.id) }) {
                                    Icon(KhanIcons.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Pause", maxLines = 1, softWrap = false)
                                }
                                TextButton(onClick = { onCancel(job.id) }) { Text("Cancel") }
                            }
                            "PAUSED", "FAILED", "QUEUED" -> {
                                Button(onClick = { onResume(job.id) }) {
                                    Icon(
                                        if (job.status == "FAILED") Icons.Default.Refresh else Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (job.status == "FAILED") "Retry" else "Resume", maxLines = 1, softWrap = false)
                                }
                                TextButton(onClick = { onCancel(job.id) }) { Text("Cancel") }
                            }
                            "COMPLETED" -> {
                                TextButton(onClick = { onRemoveCompleted(job.id) }) {
                                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Clear")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HfTokenDialog(
    hasToken: Boolean,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    var input by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hugging Face Read Token") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Optional. Needed only for gated models after you accept their license on Hugging Face. Stored encrypted in Android Keystore and never logged.",
                    style = MaterialTheme.typography.bodySmall
                )
                if (hasToken) {
                    Text(
                        "A token is currently saved on this device.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("hf_...") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(input) }, enabled = input.isNotBlank()) { Text("Save") }
        },
        dismissButton = {
            Row {
                if (hasToken) {
                    TextButton(onClick = onClear) { Text("Clear") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) String.format("%.2f GB", mb / 1024.0)
    else if (mb >= 1.0) String.format("%.1f MB", mb)
    else "${bytes / 1024} KB"
}

private fun formatCompactCount(n: Long): String {
    return when {
        n >= 1_000_000L -> String.format("%.1fM", n / 1_000_000.0)
        n >= 1_000L -> String.format("%.1fK", n / 1_000.0)
        else -> n.toString()
    }
}
