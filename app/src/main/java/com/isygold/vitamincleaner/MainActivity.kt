package com.isygold.vitamincleaner

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private val vm: CleanerViewModel by viewModels()

    private val pickFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                vm.setInput(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state by vm.state.collectAsStateWithLifecycle()
            AppTheme {
                CleanerScreen(
                    state = state,
                    onPick = { pickFile.launch(arrayOf("*/*")) },
                    onClean = vm::clean,
                    onCancel = vm::cancel,
                    onReset = vm::reset,
                    onShare = ::share,
                )
            }
        }
    }

    private fun share(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share cleaned VPK"))
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) {
        darkColorScheme(
            primary = Color(0xFF7FD7B2),
            secondary = Color(0xFF9BD4BF),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF176B4D),
            secondary = Color(0xFF3B6B5A),
        )
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CleanerScreen(
    state: CleanerViewModel.State,
    onPick: () -> Unit,
    onClean: () -> Unit,
    onCancel: () -> Unit,
    onReset: () -> Unit,
    onShare: (Uri) -> Unit,
) {
    val busy = state.stage == CleanerViewModel.Stage.Working ||
        state.stage == CleanerViewModel.Stage.Saving

    Scaffold(topBar = { TopAppBar(title = { Text("Vitamin Cleaner") }) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Remove the Vitamin loader",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Repoints module_start at the game's real entry point, deletes " +
                            "sce_module/steroid.suprx, and repacks the archive. The input " +
                            "file is never modified.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            Card {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("1. Choose a VPK", style = MaterialTheme.typography.titleMedium)
                    val name = state.inputName
                    if (name != null) {
                        Text(
                            name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                        )
                        state.inputSize?.let {
                            Text(
                                formatBytes(it),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Text(
                            "No file selected.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onPick, enabled = !busy) {
                            Text(if (state.inputUri == null) "Select VPK" else "Choose another")
                        }
                        Button(
                            onClick = onClean,
                            enabled = state.inputUri != null && !busy,
                        ) {
                            Text("Clean")
                        }
                    }
                }
            }

            if (busy) {
                Card {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            if (state.stage == CleanerViewModel.Stage.Saving) {
                                "Saving to Downloads"
                            } else {
                                "Cleaning"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        val total = state.total
                        if (state.stage == CleanerViewModel.Stage.Working && total != null && total > 0) {
                            LinearProgressIndicator(
                                progress = {
                                    (state.processed.toFloat() / total).coerceIn(0f, 1f)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Text(
                            "${formatBytes(state.processed)} processed",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (state.stage == CleanerViewModel.Stage.Working) {
                            TextButton(onClick = onCancel) { Text("Cancel") }
                        }
                    }
                }
            }

            when (state.stage) {
                CleanerViewModel.Stage.Done -> state.result?.let {
                    ResultCard(
                        result = it,
                        savedName = state.savedName,
                        savedUri = state.savedUri,
                        onShare = onShare,
                        onReset = onReset,
                    )
                }

                CleanerViewModel.Stage.AlreadyClean -> InfoCard(
                    title = "Already clean",
                    body = state.message ?: "No Vitamin loader found.",
                )

                CleanerViewModel.Stage.Error -> InfoCard(
                    title = "Could not clean this file",
                    body = state.error ?: "Unknown error",
                    error = true,
                )

                else -> Unit
            }

            Text(
                "Handles decrypted Vitamin dumps only. This is not a NoNpDrm dump: a " +
                    "genuine NoNpDrm dump has to be re-dumped on a Vita with NoNpDrm/FAGDec.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ResultCard(
    result: VitaminCleaner.Result,
    savedName: String?,
    savedUri: Uri?,
    onShare: (Uri) -> Unit,
    onReset: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Cleaned",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            if (savedName != null) {
                Text(
                    "Saved to Downloads/$savedName",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            DetailRow("Module", result.moduleName)
            DetailRow("module_start", "0x%08x".format(result.moduleStart))
            DetailRow("Real entry", "0x%08x".format(result.entryAddress))
            DetailRow(
                "Imports",
                if (result.importCount >= 0) result.importCount.toString() else "unavailable",
            )
            DetailRow(
                "Removed",
                "${result.removedEntries} steroid " +
                    if (result.removedEntries == 1) "entry" else "entries",
            )
            DetailRow("Files", result.fileCount.toString())
            DetailRow("Size", formatBytes(result.size))
            Text("SHA-256", style = MaterialTheme.typography.labelMedium)
            Text(
                result.sha256,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { savedUri?.let(onShare) },
                    enabled = savedUri != null,
                ) {
                    Text("Share")
                }
                TextButton(onClick = onReset) { Text("Start over") }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun InfoCard(title: String, body: String, error: Boolean = false) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (error) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            },
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB")
    var value = bytes.toDouble() / 1024
    var index = 0
    while (value >= 1024 && index < units.size - 1) {
        value /= 1024
        index++
    }
    return "%.1f %s".format(value, units[index])
}
