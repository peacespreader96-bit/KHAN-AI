package com.akhm.app.ui.about

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.akhm.app.R
import com.akhm.app.ui.onboarding.openExternalUrl

@Composable
fun AboutDialog(
    versionName: String,
    versionCode: Long,
    onDismiss: () -> Unit,
    onOpenUrlError: (String) -> Unit
) {
    val ctx = LocalContext.current
    val instagramUrl = stringResource(R.string.about_instagram_url)
    val llamaCommit = stringResource(R.string.about_llama_commit)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Version $versionName (build $versionCode)", style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.about_developer), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .clickable(role = Role.Button) {
                            openExternalUrl(ctx, instagramUrl, onOpenUrlError)
                        },
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = stringResource(R.string.welcome_instagram_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        textDecoration = TextDecoration.Underline
                    )
                }
                HorizontalDivider()
                Text("llama.cpp commit: $llamaCommit", style = MaterialTheme.typography.bodySmall)
                Text("Open-Source Licenses", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                Text(
                    text = "• llama.cpp & ggml & libmtmd — MIT License\n" +
                        "• KleidiAI (ARM) — Apache-2.0 License\n" +
                        "• Jetpack Compose & AndroidX — Apache-2.0 License\n" +
                        "• Kotlin & Coroutines — Apache-2.0 License\n" +
                        "• PdfBox-Android — Apache-2.0 License",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
