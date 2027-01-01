package com.akhm.app.ui.device

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.akhm.app.AkhmNative
import com.akhm.app.R
import com.akhm.app.data.models.DeviceHealth
import com.akhm.app.data.models.InferenceMetrics
import com.akhm.app.data.models.ThinkingCapability
import com.akhm.app.ui.theme.KhanIcons

data class BenchmarkUiState(
    val running: Boolean = false,
    val statusText: String = "",
    val lastJsonReport: String = ""
)

@Composable
fun DeviceInfoTab(
    health: DeviceHealth,
    thinkingCapability: ThinkingCapability,
    thinkingStyle: String,
    lastMetrics: InferenceMetrics?,
    benchmarkState: BenchmarkUiState,
    hasActiveModel: Boolean,
    logPreview: String,
    onRefresh: () -> Unit,
    onCopyDiag: () -> Unit,
    onRunBenchmark: () -> Unit,
    onStopBenchmark: () -> Unit,
    onCopyBenchmarkJson: () -> Unit,
    onCopyLogs: () -> Unit,
    onClearLogs: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            stringResource(R.string.label_device_information),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DiagRow("Chipset / SoC", health.socLabel)
                DiagRow("CPU Cores (Big / Total)", "${health.bigCoreCount} Big / ${health.totalCores} Total")
                DiagRow("Free / Total RAM", "${health.availRamMb} MB / ${health.totalRamMb} MB")
                DiagRow("Thermal Governor", health.thermalLabel)
                if (!health.thermalHeadroom.isNaN() && health.thermalHeadroom > 0f) {
                    DiagRow("Thermal Headroom (10s)", "${"%.2f".format(health.thermalHeadroom)}")
                }
                val thinkDesc = when (thinkingCapability) {
                    ThinkingCapability.UNSUPPORTED -> "Unsupported"
                    ThinkingCapability.TOGGLEABLE -> "Toggleable ($thinkingStyle)"
                    ThinkingCapability.ALWAYS_ON -> "Always On ($thinkingStyle)"
                }
                DiagRow("Thinking Capability", thinkDesc)
                DiagRow(
                    "Inference Engine",
                    if (AkhmNative.isLoaded) "llama.cpp + KleidiAI + mtmd (Loaded)" else "llama.cpp + KleidiAI + mtmd (Standby)"
                )
                if (lastMetrics != null) {
                    HorizontalDivider()
                    DiagRow("Last TTFT", "${"%.0f".format(lastMetrics.ttftMs)} ms")
                    DiagRow("Prefill / Decode", "${"%.1f".format(lastMetrics.prefillTps)} / ${"%.1f".format(lastMetrics.decodeTps)} tok/s")
                    DiagRow("KV Prefix Reused", "${lastMetrics.reusedTokens} / ${lastMetrics.promptTokens} tokens")
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRefresh, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)) { Text("Refresh", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            OutlinedButton(onClick = onCopyDiag, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)) { Text("Copy Report", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
        }

        HorizontalDivider()
        Text(
            "On-Device Benchmark",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Protocol: 1 warm-up + 3 greedy measured runs (cold TTFT, follow-up TTFT, prefill tok/s, decode tok/s, peak PSS). Run in airplane mode, unplugged, >50% battery.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (benchmarkState.running) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (benchmarkState.statusText.isNotBlank()) {
                    Text(
                        benchmarkState.statusText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (benchmarkState.running) {
                        Button(onClick = onStopBenchmark, modifier = Modifier.weight(1f)) {
                            Icon(KhanIcons.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        Button(onClick = onRunBenchmark, enabled = hasActiveModel, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (hasActiveModel) "Run Benchmark" else "Load Model", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedButton(
                        onClick = onCopyBenchmarkJson,
                        enabled = benchmarkState.lastJsonReport.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(KhanIcons.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy JSON", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        HorizontalDivider()
        Text(
            stringResource(R.string.label_application_logs),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onCopyLogs, modifier = Modifier.weight(1f)) {
                        Icon(KhanIcons.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_copy_logs), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = onClearLogs, modifier = Modifier.weight(1f)) {
                        Text("Clear Logs", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.44f).padding(end = 8.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.56f)
        )
    }
}
