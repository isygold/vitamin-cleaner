package com.isygold.vitamincleaner

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private val vm: CleanerViewModel by viewModels()
    private val updateVm: UpdateViewModel by viewModels()
    private var pendingInstallPermission = false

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

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                vm.setCompanionFolder(uri)
            }
        }

    private val pickCompanionZip =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                vm.setCompanionZip(uri)
            }
        }

    private val saveOutput =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream"),
        ) { uri ->
            if (uri == null) {
                vm.onSaveDestinationCancelled()
            } else {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                vm.saveTo(uri)
            }
        }

    private val manageInstallPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (!pendingInstallPermission) return@registerForActivityResult
            pendingInstallPermission = false
            if (packageManager.canRequestPackageInstalls()) {
                launchUpdateInstaller()
            } else {
                updateVm.onInstallPermissionNeeded()
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        updateVm.checkForUpdates(silent = true)
        setContent {
            val state by vm.state.collectAsStateWithLifecycle()
            val updateState by updateVm.state.collectAsStateWithLifecycle()
            var handledSaveRequest by rememberSaveable { mutableStateOf(0L) }
            var handledInstallRequest by rememberSaveable { mutableStateOf(0L) }
            LaunchedEffect(state.saveRequestId) {
                if (state.saveRequestId > handledSaveRequest) {
                    handledSaveRequest = state.saveRequestId
                    saveOutput.launch(state.suggestedName ?: "cleaned.vpk")
                }
            }
            LaunchedEffect(updateState.installRequestId) {
                if (updateState.installRequestId > handledInstallRequest) {
                    handledInstallRequest = updateState.installRequestId
                    launchUpdateInstaller()
                }
            }
            AppTheme {
                CleanerScreen(
                    state = state,
                    updateState = updateState,
                    onPick = { pickFile.launch(arrayOf("*/*")) },
                    onPickFolder = { pickFolder.launch(null) },
                    onPickCompanionZip = { pickCompanionZip.launch(arrayOf("*/*")) },
                    onClean = vm::clean,
                    onPasswordUnlock = vm::submitPassword,
                    onCancel = vm::cancel,
                    onSave = vm::requestSave,
                    onCheckUpdate = { updateVm.checkForUpdates() },
                    onDownloadUpdate = updateVm::downloadUpdate,
                    onInstallUpdate = updateVm::requestInstall,
                    onReset = vm::reset,
                    onShare = ::share,
                )
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        if (prefs.getBoolean(PREF_NOTIFICATION_PERMISSION_ASKED, false)) return
        prefs.edit().putBoolean(PREF_NOTIFICATION_PERMISSION_ASKED, true).apply()
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun launchUpdateInstaller() {
        val file = updateVm.state.value.downloadedFile
        if (file == null || !file.isFile) {
            updateVm.onInstallFailed("the downloaded update is missing")
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallPermission = true
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName"),
            )
            runCatching { startActivity(settings) }.onFailure {
                pendingInstallPermission = false
                updateVm.onInstallFailed(
                    it.message ?: "could not open install permission settings",
                )
            }
            return
        }
        val apkUri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        }.getOrElse {
            updateVm.onInstallFailed("could not share the downloaded APK")
            return
        }
        val install = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("update", apkUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(install) }.onFailure {
            updateVm.onInstallFailed(it.message ?: "no package installer is available")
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

    private companion object {
        const val PREF_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme
    MaterialTheme(colorScheme = scheme, content = content)
}

private val LightScheme = lightColorScheme(
    primary = Color(0xFF1B6B4C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA8F0CC),
    onPrimaryContainer = Color(0xFF002114),
    secondary = Color(0xFF4E6357),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD0E8DA),
    onSecondaryContainer = Color(0xFF0B1F15),
    background = Color(0xFFF6FBF7),
    onBackground = Color(0xFF171D19),
    surface = Color(0xFFF6FBF7),
    onSurface = Color(0xFF171D19),
    surfaceVariant = Color(0xFFDCE5DD),
    onSurfaceVariant = Color(0xFF404943),
    outlineVariant = Color(0xFFC0C9C1),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF8CD5AE),
    onPrimary = Color(0xFF003824),
    primaryContainer = Color(0xFF005236),
    onPrimaryContainer = Color(0xFFA8F0CC),
    secondary = Color(0xFFB4CCBD),
    onSecondary = Color(0xFF203529),
    secondaryContainer = Color(0xFF364C40),
    onSecondaryContainer = Color(0xFFD0E8DA),
    background = Color(0xFF0F1511),
    onBackground = Color(0xFFDFE4DE),
    surface = Color(0xFF0F1511),
    onSurface = Color(0xFFDFE4DE),
    surfaceVariant = Color(0xFF404943),
    onSurfaceVariant = Color(0xFFC0C9C1),
    outlineVariant = Color(0xFF404943),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CleanerScreen(
    state: CleanerViewModel.State,
    updateState: UpdateViewModel.State,
    onPick: () -> Unit,
    onPickFolder: () -> Unit,
    onPickCompanionZip: () -> Unit,
    onClean: () -> Unit,
    onPasswordUnlock: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onCheckUpdate: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onReset: () -> Unit,
    onShare: (Uri) -> Unit,
) {
    val busy = state.stage == CleanerViewModel.Stage.Working ||
        state.stage == CleanerViewModel.Stage.Saving
    var password by remember { mutableStateOf("") }
    LaunchedEffect(state.inputUri) {
        password = ""
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Vitamin Cleaner") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            IntroCard()

            UpdateCard(
                state = updateState,
                onCheck = onCheckUpdate,
                onDownload = onDownloadUpdate,
                onInstall = onInstallUpdate,
            )

            SourceCard(
                state = state,
                busy = busy,
                onPick = onPick,
                onClean = onClean,
            )

            if (busy) {
                ProgressCard(state = state, onCancel = onCancel)
            }

            when (state.stage) {
                CleanerViewModel.Stage.ReadyToSave,
                CleanerViewModel.Stage.Done -> state.result?.let {
                    ResultCard(
                        result = it,
                        saved = state.stage == CleanerViewModel.Stage.Done,
                        suggestedName = state.suggestedName,
                        savedName = state.savedName,
                        savedLocation = state.savedLocation,
                        savedUri = state.savedUri,
                        message = state.message,
                        saveError = state.saveError,
                        onSave = onSave,
                        onShare = onShare,
                        onReset = onReset,
                    )
                }

                CleanerViewModel.Stage.AlreadyClean -> MessageCard(
                    icon = Icons.Filled.CheckCircle,
                    title = "Already clean",
                    body = state.message ?: "No Vitamin loader found.",
                    error = false,
                )

                CleanerViewModel.Stage.NeedsFolder -> NeedsFolderCard(
                    state = state,
                    onPickFolder = onPickFolder,
                    onPickZip = onPickCompanionZip,
                    onPickOther = onPick,
                )

                CleanerViewModel.Stage.NeedsPassword -> PasswordCard(
                    state = state,
                    password = password,
                    onPasswordChange = { password = it },
                    onUnlock = { onPasswordUnlock(password) },
                    onReset = onReset,
                )

                CleanerViewModel.Stage.Error -> MessageCard(
                    icon = Icons.Filled.Warning,
                    title = "Could not clean this file",
                    body = state.error ?: "Unknown error",
                    error = true,
                    actions = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (state.companionUri != null) {
                                TextButton(onClick = onPickFolder) {
                                    Text("Select folder")
                                }
                                TextButton(onClick = onPickCompanionZip) {
                                    Text("Select zip")
                                }
                            }
                            TextButton(onClick = onReset) {
                                Text("Start over")
                            }
                        }
                    },
                )

                else -> Unit
            }

            Disclaimer()

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun IntroCard() {
    Card(shape = MaterialTheme.shapes.large) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Build,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Repair a legacy Vitamin dump",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "Prefer NoNpDrm or FAGDec if you can re-dump. Vita3K does not " +
                        "support Vitamin dumps, and Vitamin's developers warn that it " +
                        "can corrupt game data or saves.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Repoints module_start and the NID_MODULE_START export at the real " +
                        "entry point, restores Vitamin-hooked I/O import stubs, deletes " +
                        "sce_module/steroid.suprx, and repacks the archive. When cleaning " +
                        "finishes, pick any folder and filename in the system save dialog. " +
                        "Installer-only VPKs are merged with their _ftp folder or zip, " +
                        "zip-wrapped releases are unwrapped automatically, and " +
                        "password-protected zips are unlocked with the password you enter. " +
                        "Your input file is never modified.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun UpdateCard(
    state: UpdateViewModel.State,
    onCheck: () -> Unit,
    onDownload: () -> Unit,
    onInstall: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val errorColor = MaterialTheme.colorScheme.error

    Card(shape = MaterialTheme.shapes.large) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_update),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "App updates",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Installed version ${state.currentVersion}",
                        style = MaterialTheme.typography.bodySmall,
                        color = muted,
                    )
                }
            }

            when (state.stage) {
                UpdateViewModel.Stage.Idle -> {
                    Text(
                        "Check GitHub for a newer signed release.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = muted,
                    )
                    FilledTonalButton(
                        onClick = onCheck,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Check for updates")
                    }
                }

                UpdateViewModel.Stage.Checking -> {
                    Text(
                        "Checking for updates...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = muted,
                    )
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp),
                        strokeCap = StrokeCap.Round,
                    )
                }

                UpdateViewModel.Stage.UpToDate -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            "You're up to date.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    TextButton(onClick = onCheck) {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Check again")
                    }
                }

                UpdateViewModel.Stage.Available -> {
                    val release = state.release
                    if (release != null) {
                        Text(
                            "Version ${release.version} is available.",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (release.notes.isNotBlank()) {
                            val notes = release.notes.trim()
                            Text(
                                notes.take(1200) + if (notes.length > 1200) "..." else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = muted,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = onDownload,
                                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_download),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Download update")
                            }
                            TextButton(onClick = onCheck) {
                                Text("Check again")
                            }
                        }
                        if (state.error != null) {
                            Text(
                                state.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = errorColor,
                            )
                        }
                    } else {
                        Text(
                            "An update is available.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        FilledTonalButton(
                            onClick = onCheck,
                            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                        ) {
                            Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Check again")
                        }
                    }
                }

                UpdateViewModel.Stage.Downloading -> {
                    Text(
                        "Downloading update...",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val total = state.totalBytes
                    if (total != null && total > 0) {
                        LinearProgressIndicator(
                            progress = {
                                (state.downloadedBytes.toFloat() / total).coerceIn(0f, 1f)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp),
                            strokeCap = StrokeCap.Round,
                        )
                        Text(
                            "${formatBytes(state.downloadedBytes)} of ${formatBytes(total)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = muted,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp),
                            strokeCap = StrokeCap.Round,
                        )
                        Text(
                            "${formatBytes(state.downloadedBytes)} downloaded",
                            style = MaterialTheme.typography.bodySmall,
                            color = muted,
                        )
                    }
                }

                UpdateViewModel.Stage.Downloaded -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            "Update downloaded and verified.",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    state.release?.let {
                        Text(
                            "Version ${it.version} is ready to install.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = muted,
                        )
                    }
                    Button(
                        onClick = onInstall,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_system_update),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Install update")
                    }
                    if (state.message != null) {
                        Text(
                            state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = errorColor,
                        )
                    }
                }

                UpdateViewModel.Stage.Error -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = errorColor,
                        )
                        Text(
                            "Update check failed",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        state.error ?: "Unknown error",
                        style = MaterialTheme.typography.bodySmall,
                        color = errorColor,
                    )
                    FilledTonalButton(
                        onClick = onCheck,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Try again")
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceCard(
    state: CleanerViewModel.State,
    busy: Boolean,
    onPick: () -> Unit,
    onClean: () -> Unit,
) {
    Card(shape = MaterialTheme.shapes.large) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "Source VPK",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            val name = state.inputName
            if (name != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    state.inputSize?.let {
                        Text(
                            formatBytes(it),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.companionName?.let {
                        Text(
                            (if (state.companionIsZip) "Data zip: " else "Data folder: ") + it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            } else {
                Text(
                    "Pick the VPK or zip you want to clean.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.inputUri == null) {
                    FilledTonalButton(
                        onClick = onPick,
                        enabled = !busy,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Select VPK")
                    }
                } else {
                    Button(
                        onClick = onClean,
                        enabled = !busy,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(Icons.Filled.Build, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Clean VPK")
                    }
                    TextButton(onClick = onPick, enabled = !busy) {
                        Text("Change")
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressCard(
    state: CleanerViewModel.State,
    onCancel: () -> Unit,
) {
    val saving = state.stage == CleanerViewModel.Stage.Saving
    Card(shape = MaterialTheme.shapes.large) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                when {
                    saving -> "Saving cleaned VPK"
                    state.companionUri != null -> "Merging and cleaning"
                    else -> "Cleaning"
                },
                style = MaterialTheme.typography.titleMedium,
            )

            val total = state.total?.takeIf { it > 0 }
            val percent = progressPercent(state.processed, total)
            val fraction = if (total != null) {
                (state.processed.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            if (total != null && percent != null) {
                LinearProgressIndicator(
                    progress = { fraction.toFloat() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp),
                    strokeCap = StrokeCap.Round,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp),
                    strokeCap = StrokeCap.Round,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (total != null && percent != null) {
                        val action = if (saving) "saved" else "processed"
                        "$percent% • ${formatBytes(state.processed)} of " +
                            "${formatBytes(total)} $action"
                    } else {
                        "${formatBytes(state.processed)} processed"
                    },
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!saving) {
                    TextButton(onClick = onCancel) {
                        Icon(Icons.Filled.Close, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Cancel")
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultCard(
    result: VitaminCleaner.Result,
    saved: Boolean,
    suggestedName: String?,
    savedName: String?,
    savedLocation: String?,
    savedUri: Uri?,
    message: String?,
    saveError: String?,
    onSave: () -> Unit,
    onShare: (Uri) -> Unit,
    onReset: () -> Unit,
) {
    val container = MaterialTheme.colorScheme.primaryContainer
    val content = MaterialTheme.colorScheme.onPrimaryContainer

    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    tint = content,
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (saved) "Cleaned" else "Cleaned — ready to save",
                        style = MaterialTheme.typography.titleLarge,
                        color = content,
                    )
                    if (saved && savedName != null) {
                        Text(
                            if (savedLocation != null) {
                                "Saved to $savedLocation"
                            } else {
                                "Saved as $savedName"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = content.copy(alpha = 0.8f),
                        )
                    } else if (!saved) {
                        Text(
                            if (suggestedName != null) {
                                "Choose a folder and filename in the system dialog. " +
                                    "Suggested: $suggestedName"
                            } else {
                                "Choose a folder and filename in the system dialog."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = content.copy(alpha = 0.8f),
                        )
                    }
                }
            }

            HorizontalDivider(color = content.copy(alpha = 0.15f))

            DetailRow("Module", result.moduleName, content)
            DetailRow("module_start", "0x%08x".format(result.moduleStart), content)
            DetailRow("Real entry", "0x%08x".format(result.entryAddress), content)
            DetailRow(
                "Imports",
                if (result.importCount >= 0) result.importCount.toString() else "unavailable",
                content,
            )
            DetailRow(
                "Removed",
                "${result.removedEntries} steroid " +
                    (if (result.removedEntries == 1) "entry" else "entries"),
                content,
            )
            if (result.mergedFiles > 0) {
                DetailRow("Merged", "${result.mergedFiles} folder files", content)
            }
            DetailRow("Files", result.fileCount.toString(), content)
            DetailRow("Size", formatBytes(result.size), content)

            HorizontalDivider(color = content.copy(alpha = 0.15f))

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "SHA-256",
                    style = MaterialTheme.typography.labelMedium,
                    color = content.copy(alpha = 0.7f),
                )
                Text(
                    result.sha256,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = content,
                )
            }

            if (saveError != null) {
                Text(
                    saveError,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (!saved && message != null) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = content.copy(alpha = 0.8f),
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (saved) {
                    Button(
                        onClick = { savedUri?.let(onShare) },
                        enabled = savedUri != null,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(Icons.Filled.Share, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Share")
                    }
                } else {
                    Button(
                        onClick = onSave,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_save),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Save VPK...")
                    }
                }
                TextButton(onClick = onReset) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Start over")
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, contentColor: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = contentColor.copy(alpha = 0.7f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun MessageCard(
    icon: ImageVector,
    title: String,
    body: String,
    error: Boolean,
    actions: (@Composable () -> Unit)? = null,
) {
    val container = if (error) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val content = if (error) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = content,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = content)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = content)
                if (actions != null) {
                    Spacer(Modifier.height(4.dp))
                    actions()
                }
            }
        }
    }
}

@Composable
private fun PasswordCard(
    state: CleanerViewModel.State,
    password: String,
    onPasswordChange: (String) -> Unit,
    onUnlock: () -> Unit,
    onReset: () -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    val content = MaterialTheme.colorScheme.onSurfaceVariant
    val passwordError = state.passwordError

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "Password protected zip",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Text(
                state.message
                    ?: "This zip is password protected. Enter its password to continue.",
                style = MaterialTheme.typography.bodyMedium,
                color = content,
            )
            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Password") },
                singleLine = true,
                isError = passwordError != null,
                visualTransformation = if (visible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { visible = !visible }) {
                        Icon(
                            painter = painterResource(
                                if (visible) {
                                    R.drawable.ic_visibility_off
                                } else {
                                    R.drawable.ic_visibility
                                }
                            ),
                            contentDescription = if (visible) {
                                "Hide password"
                            } else {
                                "Show password"
                            },
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { if (password.isNotEmpty()) onUnlock() },
                ),
            )
            if (passwordError != null) {
                Text(
                    passwordError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onUnlock,
                    enabled = password.isNotEmpty(),
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(Icons.Filled.Lock, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Unlock")
                }
                TextButton(onClick = onReset) {
                    Text("Start over")
                }
            }
        }
    }
}

@Composable
private fun NeedsFolderCard(
    state: CleanerViewModel.State,
    onPickFolder: () -> Unit,
    onPickZip: () -> Unit,
    onPickOther: () -> Unit,
) {
    val content = MaterialTheme.colorScheme.onSecondaryContainer

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = content,
                )
                Text(
                    "Installer-only VPK",
                    style = MaterialTheme.typography.titleMedium,
                    color = content,
                )
            }
            Text(
                state.message
                    ?: "This VPK only contains eboot.bin and sce_sys. Select the companion folder or zip to merge the game data.",
                style = MaterialTheme.typography.bodyMedium,
                color = content,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onPickFolder,
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Select folder")
                }
                FilledTonalButton(
                    onClick = onPickZip,
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Select zip")
                }
            }
            TextButton(onClick = onPickOther) {
                Text("Pick another VPK")
            }
        }
    }
}

@Composable
private fun Disclaimer() {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Info,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Repairs existing Vitamin dumps only. This is not a NoNpDrm dump: a " +
                    "genuine NoNpDrm dump has to be re-dumped on a Vita with NoNpDrm/FAGDec, " +
                    "and this app cannot repair game data or saves corrupted during dumping.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
