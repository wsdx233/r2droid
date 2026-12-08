package top.wsdx233.r2droid.feature.settings

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.net.Uri
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FontDownload
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.feature.ai.AiViewModel
import top.wsdx233.r2droid.feature.ai.ui.AiProviderSettingsScreen
import top.wsdx233.r2droid.util.UriUtils
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.MainScope
import org.json.JSONArray
import org.json.JSONObject
import top.wsdx233.r2droid.core.ui.dialogs.ProotInstallDialog
import top.wsdx233.r2droid.service.KeepAliveService
import top.wsdx233.r2droid.util.AppCacheCleaner
import top.wsdx233.r2droid.util.AppVariant
import top.wsdx233.r2droid.util.DocumentsUiOpenDocumentTreeContract
import top.wsdx233.r2droid.util.ProotInstaller
import top.wsdx233.r2droid.util.ProotRootfsCatalog
import top.wsdx233.r2droid.util.TerminalLauncher
import top.wsdx233.r2droid.util.UpdateManager
import java.io.File

private val appLanguageOptions = mapOf(
    "system" to R.string.settings_language_system,
    "en" to R.string.settings_language_english,
    "zh" to R.string.settings_language_chinese,
    "ru" to R.string.settings_language_russian,
    "pt-BR" to R.string.settings_language_portuguese_brazil,
    "pt-PT" to R.string.settings_language_portuguese_portugal
)

data class PersistedTreeAccess(
    val uri: Uri,
    val title: String,
    val summary: String
)

private fun queryPersistedTreeAccess(context: Context): List<PersistedTreeAccess> {
    return context.contentResolver.persistedUriPermissions
        .asSequence()
        .filter { DocumentsContract.isTreeUri(it.uri) }
        .filter { it.isReadPermission || it.isWritePermission }
        .sortedByDescending { it.persistedTime }
        .map { permission ->
            val accessLabel = if (permission.isWritePermission) {
                context.getString(R.string.settings_saf_permission_read_write)
            } else {
                context.getString(R.string.settings_saf_permission_read_only)
            }
            PersistedTreeAccess(
                uri = permission.uri,
                title = resolveTreeAccessTitle(context, permission.uri),
                summary = listOfNotNull(permission.uri.authority, accessLabel).joinToString(" · ")
            )
        }
        .toList()
}

private fun resolveTreeAccessTitle(context: Context, uri: Uri): String {
    val documentUri = runCatching {
        DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
    }.getOrNull()
    val displayName = documentUri?.let { queryDisplayName(context, it) }
    if (!displayName.isNullOrBlank()) {
        return displayName
    }

    val treeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
    return treeId?.replace(':', '/')?.takeIf { it.isNotBlank() } ?: uri.toString()
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}

private fun persistedUriFlags(permission: UriPermission): Int {
    var flags = 0
    if (permission.isReadPermission) {
        flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
    }
    if (permission.isWritePermission) {
        flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
    return if (flags == 0) Intent.FLAG_GRANT_READ_URI_PERMISSION else flags
}

class SettingsViewModel : ViewModel() {
    // R2RC Content State
    private val _r2rcContent = MutableStateFlow("")
    val r2rcContent = _r2rcContent.asStateFlow()

    private val _fontPath = MutableStateFlow(SettingsManager.fontPath)
    val fontPath = _fontPath.asStateFlow()

    private val _language = MutableStateFlow(SettingsManager.language)
    val language = _language.asStateFlow()

    private val _projectHome = MutableStateFlow(SettingsManager.projectHome)
    val projectHome = _projectHome.asStateFlow()

    private val _persistedTreeAccess = MutableStateFlow<List<PersistedTreeAccess>>(emptyList())
    val persistedTreeAccess = _persistedTreeAccess.asStateFlow()

    private val _darkMode = MutableStateFlow(SettingsManager.darkMode)
    val darkMode = _darkMode.asStateFlow()

    private val _menuAtTouch = MutableStateFlow(SettingsManager.menuAtTouch)
    val menuAtTouch = _menuAtTouch.asStateFlow()

    private val _aiEnabled = MutableStateFlow(SettingsManager.aiEnabled)
    val aiEnabled = _aiEnabled.asStateFlow()

    private val _aiOutputTruncateLimit = MutableStateFlow(SettingsManager.aiOutputTruncateLimit)
    val aiOutputTruncateLimit = _aiOutputTruncateLimit.asStateFlow()

    private val _aiMaxToolRounds = MutableStateFlow(SettingsManager.aiMaxToolRounds)
    val aiMaxToolRounds = _aiMaxToolRounds.asStateFlow()

    private val _useHttpMode = MutableStateFlow(SettingsManager.useHttpMode)
    val useHttpMode = _useHttpMode.asStateFlow()

    private val _useProotMode = MutableStateFlow(SettingsManager.useProotMode)
    val useProotMode = _useProotMode.asStateFlow()

    private val _prootBuildMode = MutableStateFlow(SettingsManager.prootBuildMode)
    val prootBuildMode = _prootBuildMode.asStateFlow()

    private val _prootCustomCommand = MutableStateFlow(SettingsManager.prootCustomCommand)
    val prootCustomCommand = _prootCustomCommand.asStateFlow()

    private val _prootRootfsAlias = MutableStateFlow(SettingsManager.prootRootfsAlias)
    val prootRootfsAlias = _prootRootfsAlias.asStateFlow()

    private val _httpPort = MutableStateFlow(SettingsManager.httpPort)
    val httpPort = _httpPort.asStateFlow()

    private val _defaultJumpTarget = MutableStateFlow(SettingsManager.defaultJumpTarget)
    val defaultJumpTarget = _defaultJumpTarget.asStateFlow()

    private val _decompilerShowLineNumbers = MutableStateFlow(SettingsManager.decompilerShowLineNumbers)
    val decompilerShowLineNumbers = _decompilerShowLineNumbers.asStateFlow()

    private val _decompilerWordWrap = MutableStateFlow(SettingsManager.decompilerWordWrap)
    val decompilerWordWrap = _decompilerWordWrap.asStateFlow()

    private val _decompilerDefault = MutableStateFlow(SettingsManager.decompilerDefault)
    val decompilerDefault = _decompilerDefault.asStateFlow()

    private val _maxLogEntries = MutableStateFlow(SettingsManager.maxLogEntries)
    val maxLogEntries = _maxLogEntries.asStateFlow()

    private val _keepAlive = MutableStateFlow(SettingsManager.keepAliveNotification)
    val keepAlive = _keepAlive.asStateFlow()

    private val _useFluidCloudNotification = MutableStateFlow(SettingsManager.useFluidCloudNotification)
    val useFluidCloudNotification = _useFluidCloudNotification.asStateFlow()

    private val _terminalLaunchMode = MutableStateFlow(SettingsManager.terminalLaunchMode)
    val terminalLaunchMode = _terminalLaunchMode.asStateFlow()

    private val _autoCheckUpdates = MutableStateFlow(SettingsManager.autoCheckUpdates)
    val autoCheckUpdates = _autoCheckUpdates.asStateFlow()

    // Initialize r2rc content
    fun loadR2rcContent(context: Context) {
        _r2rcContent.value = SettingsManager.getR2rcContent(context)
    }

    fun loadPersistedTreeAccess(context: Context) {
        _persistedTreeAccess.value = queryPersistedTreeAccess(context)
    }
    
    fun saveR2rcContent(context: Context, content: String) {
        SettingsManager.setR2rcContent(context, content)
        _r2rcContent.value = content
    }

    fun addPersistedTreeAccess(context: Context, uri: Uri): Boolean {
        val resolver = context.contentResolver
        val granted = runCatching {
            resolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.recoverCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess

        if (granted) {
            loadPersistedTreeAccess(context)
        }
        return granted
    }

    fun revokePersistedTreeAccess(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        runCatching {
            resolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.recoverCatching {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        loadPersistedTreeAccess(context)
    }
    
    fun setFontPath(path: String?) {
        SettingsManager.fontPath = path
        _fontPath.value = path
    }
    
    fun setLanguage(lang: String) {
        SettingsManager.language = lang
        _language.value = lang
    }
    
    fun setProjectHome(path: String?) {
        SettingsManager.projectHome = path
        _projectHome.value = path
    }

    suspend fun migrateProjects(context: Context, oldPath: String?, newPath: String): Result<Unit> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val appContext = context.applicationContext
                val oldDir = File(oldPath ?: appContext.filesDir.absolutePath, "projects").canonicalFile
                val newDir = File(newPath, "projects").canonicalFile
                if (!oldDir.exists() || !oldDir.isDirectory) return@runCatching
                if (oldDir == newDir) return@runCatching

                val oldPrefix = oldDir.path
                val newPrefix = newDir.path
                require(!newPrefix.startsWith(oldPrefix + File.separator)) {
                    "Destination directory cannot be inside the current projects directory"
                }
                require(!oldPrefix.startsWith(newPrefix + File.separator)) {
                    "Current projects directory cannot be inside the destination directory"
                }

                if (!newDir.exists() && !newDir.mkdirs()) {
                    throw java.io.IOException("Failed to create target projects directory: $newPrefix")
                }

                var copyFailed = false
                val copied = oldDir.copyRecursively(newDir, overwrite = true) { _, _ ->
                    copyFailed = true
                    OnErrorAction.TERMINATE
                }
                if (!copied || copyFailed) {
                    throw java.io.IOException("Failed to copy projects to $newPrefix; original projects were preserved")
                }

                fun rewritePathPrefix(raw: String): String {
                    return when {
                        raw == oldPrefix -> newPrefix
                        raw.startsWith(oldPrefix + File.separator) -> newPrefix + raw.removePrefix(oldPrefix)
                        else -> raw
                    }
                }

                fun rewriteObject(obj: JSONObject) {
                    for (key in listOf("scriptPath", "binaryPath")) {
                        val value = obj.optString(key, "")
                        if (value.isNotEmpty()) {
                            val rewritten = rewritePathPrefix(value)
                            if (rewritten != value) {
                                obj.put(key, rewritten)
                            }
                        }
                    }
                }

                fun rewriteJson(file: File, isIndex: Boolean) {
                    if (!file.exists()) return
                    try {
                        val text = file.readText()
                        if (isIndex) {
                            val arr = JSONArray(text)
                            for (i in 0 until arr.length()) {
                                rewriteObject(arr.getJSONObject(i))
                            }
                            file.writeText(arr.toString(2))
                        } else {
                            val obj = JSONObject(text)
                            rewriteObject(obj)
                            file.writeText(obj.toString(2))
                        }
                    } catch (_: Exception) {
                    }
                }

                rewriteJson(File(newDir, "index.json"), true)
                newDir.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
                    rewriteJson(File(dir, "project.json"), false)
                }

                top.wsdx233.r2droid.util.SafeFileOps.deleteRecursivelyNoFollow(oldDir)
            }
        }

    fun setDarkMode(mode: String) {
        SettingsManager.darkMode = mode
        _darkMode.value = mode
    }

    fun setMenuAtTouch(value: Boolean) {
        SettingsManager.menuAtTouch = value
        _menuAtTouch.value = value
    }

    fun setAiEnabled(value: Boolean) {
        SettingsManager.aiEnabled = value
        _aiEnabled.value = value
    }

    fun setAiOutputTruncateLimit(value: Int) {
        SettingsManager.aiOutputTruncateLimit = value
        _aiOutputTruncateLimit.value = value
    }

    fun setAiMaxToolRounds(value: Int) {
        val normalized = value.coerceAtLeast(0)
        SettingsManager.aiMaxToolRounds = normalized
        _aiMaxToolRounds.value = normalized
    }

    fun setUseHttpMode(value: Boolean) {
        SettingsManager.useHttpMode = value
        _useHttpMode.value = value
    }

    fun setUseProotMode(value: Boolean) {
        SettingsManager.useProotMode = value
        _useProotMode.value = SettingsManager.useProotMode
    }

    fun setProotBuildMode(value: String) {
        SettingsManager.prootBuildMode = value
        _prootBuildMode.value = SettingsManager.prootBuildMode
    }

    fun setProotCustomCommand(value: String) {
        SettingsManager.prootCustomCommand = value
        _prootCustomCommand.value = SettingsManager.prootCustomCommand
    }

    fun setProotRootfsAlias(value: String) {
        SettingsManager.prootRootfsAlias = value
        _prootRootfsAlias.value = SettingsManager.prootRootfsAlias
    }

    fun setHttpPort(value: Int) {
        SettingsManager.httpPort = value
        _httpPort.value = value
    }

    fun setDefaultJumpTarget(value: String) {
        SettingsManager.defaultJumpTarget = value
        _defaultJumpTarget.value = value
    }

    fun setDecompilerShowLineNumbers(value: Boolean) {
        SettingsManager.decompilerShowLineNumbers = value
        _decompilerShowLineNumbers.value = value
    }

    fun setDecompilerWordWrap(value: Boolean) {
        SettingsManager.decompilerWordWrap = value
        _decompilerWordWrap.value = value
    }

    fun setDecompilerDefault(value: String) {
        SettingsManager.decompilerDefault = value
        _decompilerDefault.value = value
    }

    fun setMaxLogEntries(value: Int) {
        SettingsManager.maxLogEntries = value
        _maxLogEntries.value = value
    }

    fun setKeepAlive(context: Context, value: Boolean) {
        SettingsManager.keepAliveNotification = value
        _keepAlive.value = value
        if (value) {
            KeepAliveService.start(context)
        } else {
            KeepAliveService.stop(context)
        }
    }

    fun setUseFluidCloudNotification(context: Context, value: Boolean) {
        SettingsManager.useFluidCloudNotification = value
        _useFluidCloudNotification.value = value
        if (SettingsManager.keepAliveNotification) {
            KeepAliveService.start(context)
        }
    }

    fun setTerminalLaunchMode(value: String) {
        SettingsManager.terminalLaunchMode = value
        _terminalLaunchMode.value = SettingsManager.terminalLaunchMode
    }

    fun setAutoCheckUpdates(value: Boolean) {
        SettingsManager.autoCheckUpdates = value
        _autoCheckUpdates.value = value
    }

    fun resetAll(context: Context) {
        context.contentResolver.persistedUriPermissions.forEach { permission ->
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    permission.uri,
                    persistedUriFlags(permission)
                )
            }
        }
        SettingsManager.fontPath = null
        SettingsManager.language = "system"
        SettingsManager.projectHome = null
        SettingsManager.darkMode = "system"
        SettingsManager.setR2rcContent(context, "")
        SettingsManager.decompilerShowLineNumbers = true
        SettingsManager.decompilerWordWrap = false
        SettingsManager.decompilerDefault = "r2ghidra"
        SettingsManager.maxLogEntries = 100
        SettingsManager.keepAliveNotification = true
        SettingsManager.useFluidCloudNotification = true
        SettingsManager.autoCheckUpdates = true
        SettingsManager.menuAtTouch = true
        SettingsManager.aiEnabled = true
        SettingsManager.aiOutputTruncateLimit = 100000
        SettingsManager.aiMaxToolRounds = 0
        SettingsManager.useHttpMode = false
        SettingsManager.useProotMode = false
        SettingsManager.terminalLaunchMode = SettingsManager.TERMINAL_LAUNCH_MODE_PROOT
        SettingsManager.prootBuildMode = "auto"
        SettingsManager.prootCustomCommand = ""
        SettingsManager.prootRootfsAlias = "ubuntu"
        SettingsManager.httpPort = 9090
        SettingsManager.defaultJumpTarget = "ask"
        SettingsManager.tutorialPrompted = false
        SettingsManager.tutorialCompleted = false
        _fontPath.value = null
        _language.value = "system"
        _projectHome.value = null
        _darkMode.value = "system"
        _r2rcContent.value = ""
        _decompilerShowLineNumbers.value = true
        _decompilerWordWrap.value = false
        _decompilerDefault.value = "r2ghidra"
        _maxLogEntries.value = 100
        _keepAlive.value = true
        _useFluidCloudNotification.value = true
        _autoCheckUpdates.value = true
        _menuAtTouch.value = true
        _aiEnabled.value = true
        _aiOutputTruncateLimit.value = 100000
        _aiMaxToolRounds.value = 0
        _useHttpMode.value = SettingsManager.useHttpMode
        _useProotMode.value = SettingsManager.useProotMode
        _terminalLaunchMode.value = SettingsManager.terminalLaunchMode
        _prootBuildMode.value = SettingsManager.prootBuildMode
        _prootCustomCommand.value = SettingsManager.prootCustomCommand
        _prootRootfsAlias.value = SettingsManager.prootRootfsAlias
        _httpPort.value = SettingsManager.httpPort
        _defaultJumpTarget.value = SettingsManager.defaultJumpTarget
        KeepAliveService.start(context)
        loadPersistedTreeAccess(context)
    }
}

@SuppressLint("BatteryLife", "LocalContextGetResourceValueCall")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel = viewModel(),
    onBackClick: () -> Unit,
    onStartTutorial: () -> Unit = {}
) {
    val r2rcContent by viewModel.r2rcContent.collectAsState()
    val fontPath by viewModel.fontPath.collectAsState()
    val language by viewModel.language.collectAsState()
    val projectHome by viewModel.projectHome.collectAsState()
    val persistedTreeAccess by viewModel.persistedTreeAccess.collectAsState()
    val darkMode by viewModel.darkMode.collectAsState()
    val decompilerShowLineNumbers by viewModel.decompilerShowLineNumbers.collectAsState()
    val decompilerWordWrap by viewModel.decompilerWordWrap.collectAsState()
    val decompilerDefault by viewModel.decompilerDefault.collectAsState()
    val maxLogEntries by viewModel.maxLogEntries.collectAsState()
    val keepAlive by viewModel.keepAlive.collectAsState()
    val useFluidCloudNotification by viewModel.useFluidCloudNotification.collectAsState()
    val terminalLaunchMode by viewModel.terminalLaunchMode.collectAsState()
    val autoCheckUpdates by viewModel.autoCheckUpdates.collectAsState()
    val menuAtTouch by viewModel.menuAtTouch.collectAsState()
    val aiEnabled by viewModel.aiEnabled.collectAsState()
    val aiOutputTruncateLimit by viewModel.aiOutputTruncateLimit.collectAsState()
    val aiMaxToolRounds by viewModel.aiMaxToolRounds.collectAsState()
    val useHttpMode by viewModel.useHttpMode.collectAsState()
    val useProotMode by viewModel.useProotMode.collectAsState()
    val prootBuildMode by viewModel.prootBuildMode.collectAsState()
    val prootCustomCommand by viewModel.prootCustomCommand.collectAsState()
    val prootRootfsAlias by viewModel.prootRootfsAlias.collectAsState()
    val httpPort by viewModel.httpPort.collectAsState()
    val defaultJumpTarget by viewModel.defaultJumpTarget.collectAsState()

    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val isForcedProotBuild = AppVariant.isProotOnlyBuild
    val prootInstallState by ProotInstaller.state.collectAsState()
    val prootToggleChecked = useProotMode || prootInstallState.isWorking
    var prootRootfsOptions by remember(context) { mutableStateOf(ProotRootfsCatalog.load(context)) }
    val selectedProotRootfs = remember(prootRootfsAlias, prootRootfsOptions) {
        prootRootfsOptions.firstOrNull { it.alias == prootRootfsAlias }
            ?: prootRootfsOptions.first()
    }
    
    LaunchedEffect(useProotMode) {
        viewModel.loadR2rcContent(context)
    }

    LaunchedEffect(Unit) {
        viewModel.loadPersistedTreeAccess(context)
    }

    LaunchedEffect(context) {
        prootRootfsOptions = ProotRootfsCatalog.refresh(context)
    }

    
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showR2rcDialog by remember { mutableStateOf(false) }
    var showDarkModeDialog by remember { mutableStateOf(false) }
    var showRestartDialog by remember { mutableStateOf(false) }
    var showMigrateDialog by remember { mutableStateOf(false) }
    var showSafPermissionsDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showDecompilerDialog by remember { mutableStateOf(false) }
    var showAiProviderSettings by remember { mutableStateOf(false) }
    var showMaxLogDialog by remember { mutableStateOf(false) }
    var tempMaxLog by remember { mutableStateOf("") }
    var showAiTruncateDialog by remember { mutableStateOf(false) }
    var tempAiTruncateLimit by remember { mutableStateOf("") }
    var showAiMaxRoundsDialog by remember { mutableStateOf(false) }
    var tempAiMaxRounds by remember { mutableStateOf("") }
    var showHttpPortDialog by remember { mutableStateOf(false) }
    var tempHttpPort by remember { mutableStateOf("") }
    var showDefaultJumpTargetDialog by remember { mutableStateOf(false) }
    var showTerminalLaunchModeDialog by remember { mutableStateOf(false) }
    var showProotBuildModeDialog by remember { mutableStateOf(false) }
    var showProotRootfsDialog by remember { mutableStateOf(false) }
    var showProotCustomCommandDialog by remember { mutableStateOf(false) }
    var tempProotCustomCommand by remember { mutableStateOf("") }
    var tempProotRootfsAlias by remember { mutableStateOf(prootRootfsAlias) }
    var pendingProotBuildMode by remember { mutableStateOf("auto") }

    LaunchedEffect(prootRootfsAlias) {
        tempProotRootfsAlias = prootRootfsAlias
    }
    var showProotReinstallDialog by remember { mutableStateOf(false) }
    var pendingNewProjectHome by remember { mutableStateOf<String?>(null) }
    var oldProjectHome by remember { mutableStateOf<String?>(null) }
    
    // R2RC Dialog state
    var tempR2rcContent by remember { mutableStateOf("") }
    
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
             viewModel.setFontPath(UriUtils.getPath(context, it))
        }
    }
    
    val dirPicker = rememberLauncherForActivityResult(DocumentsUiOpenDocumentTreeContract()) { uri ->
        uri?.let {
            val newPath = UriUtils.getTreePath(context, it)
            if (newPath != null) {
                oldProjectHome = projectHome
                pendingNewProjectHome = newPath
                showMigrateDialog = true
            }
        }
    }

    val safDirPicker = rememberLauncherForActivityResult(DocumentsUiOpenDocumentTreeContract()) { uri ->
        uri?.let {
            val granted = viewModel.addPersistedTreeAccess(context, it)
            Toast.makeText(
                context,
                context.getString(
                    if (granted) R.string.settings_saf_grant_success else R.string.settings_saf_grant_failed
                ),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.settings_title),
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold)
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent
                ),
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            item {
                SettingsSectionHeader(stringResource(R.string.settings_general))
            }
            
            item {
                SettingsItem(
                    title = stringResource(R.string.settings_r2rc),
                    subtitle = if (r2rcContent.isBlank()) stringResource(R.string.settings_default_value) else stringResource(R.string.settings_customized_value),
                    icon = Icons.Default.Settings,
                    onClick = { 
                        tempR2rcContent = r2rcContent
                        showR2rcDialog = true 
                    }
                )
            }
            
            item {
                SettingsItem(
                    title = stringResource(R.string.settings_project_dir),
                    subtitle = projectHome ?: stringResource(R.string.settings_project_dir_desc),
                    icon = Icons.Default.Folder,
                    onClick = { dirPicker.launch(null) }
                )
            }
            
            item {
                SettingsItem(
                    title = stringResource(R.string.settings_max_log_entries),
                    subtitle = maxLogEntries.toString(),
                    icon = Icons.Default.Settings,
                    onClick = {
                        tempMaxLog = maxLogEntries.toString()
                        showMaxLogDialog = true
                    }
                )
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_clear_cache),
                    subtitle = stringResource(R.string.settings_clear_cache_desc),
                    icon = Icons.Default.Delete,
                    onClick = {
                        coroutineScope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    AppCacheCleaner.clearAppCache(context)
                                }
                            }.onSuccess { result ->
                                val formattedSize = Formatter.formatShortFileSize(context, result.freedBytes)
                                val messageRes = if (result.sharedCacheCleared) {
                                    R.string.settings_cache_cleared
                                } else {
                                    R.string.settings_cache_cleared_partial
                                }
                                Toast.makeText(
                                    context,
                                    context.getString(messageRes, formattedSize),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }.onFailure {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.settings_cache_clear_failed),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                )
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_tutorial_title),
                    subtitle = stringResource(R.string.settings_tutorial_desc),
                    icon = Icons.Default.PlayArrow,
                    onClick = onStartTutorial
                )
            }

            item {
                HorizontalDivider()
                SettingsSectionHeader(stringResource(R.string.settings_storage_access))
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_saf_grant_folder),
                    subtitle = stringResource(R.string.settings_saf_grant_folder_desc),
                    icon = Icons.Default.Folder,
                    onClick = { safDirPicker.launch(null) }
                )
            }

            item {
                val safSummary = if (persistedTreeAccess.isEmpty()) {
                    stringResource(R.string.settings_saf_manage_folders_desc)
                } else {
                    stringResource(
                        R.string.settings_saf_granted_count_with_first,
                        persistedTreeAccess.size,
                        persistedTreeAccess.first().title
                    )
                }
                SettingsItem(
                    title = stringResource(R.string.settings_saf_manage_folders),
                    subtitle = safSummary,
                    icon = Icons.Default.Folder,
                    onClick = { showSafPermissionsDialog = true }
                )
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_ai_enabled),
                    subtitle = stringResource(R.string.settings_ai_enabled_desc),
                    checked = aiEnabled,
                    onCheckedChange = { viewModel.setAiEnabled(it) }
                )
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_ai_provider),
                    subtitle = stringResource(R.string.settings_ai_provider_desc),
                    icon = Icons.Default.SmartToy,
                    onClick = { showAiProviderSettings = true }
                )
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_ai_truncate_limit),
                    subtitle = aiOutputTruncateLimit.toString(),
                    icon = Icons.Default.SmartToy,
                    onClick = {
                        tempAiTruncateLimit = aiOutputTruncateLimit.toString()
                        showAiTruncateDialog = true
                    }
                )
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_ai_max_tool_rounds),
                    subtitle = if (aiMaxToolRounds <= 0) stringResource(R.string.settings_ai_max_tool_rounds_unlimited) else aiMaxToolRounds.toString(),
                    icon = Icons.Default.SmartToy,
                    onClick = {
                        tempAiMaxRounds = if (aiMaxToolRounds <= 0) "" else aiMaxToolRounds.toString()
                        showAiMaxRoundsDialog = true
                    }
                )
            }

            item {
                HorizontalDivider()
                SettingsSectionHeader(stringResource(R.string.settings_r2pipe_mode))
            }

            item {
                if (isForcedProotBuild) {
                    SettingsItem(
                        title = stringResource(R.string.settings_use_proot_mode),
                        subtitle = stringResource(R.string.settings_use_proot_mode_forced_desc),
                        icon = Icons.Default.Check,
                        onClick = { }
                    )
                } else {
                    SettingsToggleItem(
                        title = stringResource(R.string.settings_use_proot_mode),
                        subtitle = stringResource(R.string.settings_use_proot_mode_desc),
                        checked = prootToggleChecked,
                        onCheckedChange = { enabled ->
                            if (prootInstallState.isWorking) {
                                Unit
                            } else if (!enabled) {
                                viewModel.setUseProotMode(false)
                            } else {
                                // Show build mode selection dialog
                                showProotBuildModeDialog = true
                            }
                        }
                    )
                }
            }

            if (useProotMode) {
                item {
                    val terminalLaunchModeLabel = when (terminalLaunchMode) {
                        SettingsManager.TERMINAL_LAUNCH_MODE_SYSTEM -> stringResource(R.string.terminal_launch_system_title)
                        SettingsManager.TERMINAL_LAUNCH_MODE_ASK -> stringResource(R.string.terminal_launch_ask_title)
                        else -> stringResource(R.string.terminal_launch_proot_title)
                    }
                    SettingsItem(
                        title = stringResource(R.string.settings_terminal_launch_mode),
                        subtitle = stringResource(R.string.settings_terminal_launch_mode_desc, terminalLaunchModeLabel),
                        icon = Icons.Default.Terminal,
                        onClick = { showTerminalLaunchModeDialog = true }
                    )
                }

                item {
                    val buildModeLabel = when (prootBuildMode) {
                        "manual" -> stringResource(R.string.proot_build_mode_manual)
                        "custom" -> stringResource(R.string.proot_build_mode_custom)
                        else -> stringResource(R.string.proot_build_mode_auto)
                    }
                    SettingsItem(
                        title = stringResource(R.string.proot_build_mode_title),
                        subtitle = stringResource(R.string.proot_build_mode_label, buildModeLabel),
                        icon = Icons.Default.Settings,
                        onClick = { showProotBuildModeDialog = true }
                    )
                }

                if (prootBuildMode != "custom") {
                    item {
                        SettingsItem(
                            title = stringResource(R.string.proot_rootfs_title),
                            subtitle = buildString {
                                append(selectedProotRootfs.displayName)
                                if (selectedProotRootfs.comment.isNotBlank()) {
                                    append(" · ")
                                    append(selectedProotRootfs.comment)
                                }
                            },
                            icon = Icons.Default.Folder,
                            onClick = {
                                tempProotRootfsAlias = selectedProotRootfs.alias
                                showProotRootfsDialog = true
                            }
                        )
                    }
                }

                if (prootBuildMode == "custom") {
                    item {
                        SettingsItem(
                            title = stringResource(R.string.proot_custom_command),
                            subtitle = prootCustomCommand.ifBlank { stringResource(R.string.proot_custom_command_hint) },
                            icon = Icons.Default.Settings,
                            onClick = {
                                tempProotCustomCommand = prootCustomCommand
                                showProotCustomCommandDialog = true
                            }
                        )
                    }
                }

                item {
                    SettingsItem(
                        title = stringResource(R.string.proot_open_terminal),
                        subtitle = stringResource(R.string.proot_open_terminal_desc),
                        icon = Icons.Default.ChevronRight,
                        onClick = { TerminalLauncher.start(context, mode = SettingsManager.TERMINAL_LAUNCH_MODE_PROOT) }
                    )
                }

                if (prootBuildMode != "custom") {
                    item {
                        SettingsItem(
                            title = stringResource(R.string.proot_reinstall),
                            subtitle = stringResource(R.string.proot_reinstall_desc),
                            icon = Icons.Default.Restore,
                            onClick = { showProotReinstallDialog = true }
                        )
                    }
                }
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_use_http_mode),
                    subtitle = stringResource(R.string.settings_use_http_mode_desc),
                    checked = useHttpMode,
                    onCheckedChange = { viewModel.setUseHttpMode(it) }
                )
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_http_port),
                    subtitle = httpPort.toString(),
                    icon = Icons.Default.Settings,
                    onClick = {
                        tempHttpPort = httpPort.toString()
                        showHttpPortDialog = true
                    }
                )
            }

            item {
                HorizontalDivider()
                SettingsSectionHeader(stringResource(R.string.settings_background))
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_keep_alive),
                    subtitle = stringResource(R.string.settings_keep_alive_desc),
                    checked = keepAlive,
                    onCheckedChange = { viewModel.setKeepAlive(context, it) }
                )
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_fluid_cloud_notification),
                    subtitle = stringResource(R.string.settings_fluid_cloud_notification_desc),
                    checked = useFluidCloudNotification,
                    onCheckedChange = { viewModel.setUseFluidCloudNotification(context, it) }
                )
            }

            item {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val isIgnoring = pm.isIgnoringBatteryOptimizations(context.packageName)
                SettingsItem(
                    title = stringResource(R.string.settings_ignore_battery),
                    subtitle = if (isIgnoring) stringResource(R.string.settings_ignore_battery_already)
                        else stringResource(R.string.settings_ignore_battery_desc),
                    icon = Icons.Default.BatteryAlert,
                    onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = "package:${context.packageName}".toUri()
                        }
                        runCatching {
                            context.startActivity(intent)
                        }.recoverCatching {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }.onFailure { e ->
                            Toast.makeText(
                                context,
                                e.message ?: context.getString(R.string.common_error),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            }

            item {
                SettingsItem(
                    title = stringResource(R.string.settings_dontkillmyapp),
                    subtitle = stringResource(R.string.settings_dontkillmyapp_desc),
                    icon = Icons.AutoMirrored.Filled.OpenInNew,
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, "https://dontkillmyapp.com/".toUri()))
                        }.onFailure { e ->
                            Toast.makeText(
                                context,
                                e.message ?: context.getString(R.string.common_error),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            }

            item {
                HorizontalDivider()
                SettingsSectionHeader(stringResource(R.string.settings_appearance))
            }
            
            item {
                SettingsItem(
                    title = stringResource(R.string.settings_font),
                    subtitle = fontPath ?: stringResource(R.string.settings_font_default),
                    icon = Icons.Default.FontDownload,
                    onClick = { fontPicker.launch("*/*") }
                )
            }
            
            item {
                val languageLabel = stringResource(appLanguageOptions[language] ?: R.string.settings_language_system)
                SettingsItem(
                    title = stringResource(R.string.settings_language),
                    subtitle = languageLabel,
                    icon = Icons.Default.Language,
                    onClick = { showLanguageDialog = true }
                )
            }

            item {
                val darkModeLabel = when(darkMode) {
                    "light" -> stringResource(R.string.settings_dark_mode_light)
                    "dark" -> stringResource(R.string.settings_dark_mode_dark)
                    else -> stringResource(R.string.settings_dark_mode_system)
                }
                SettingsItem(
                    title = stringResource(R.string.settings_dark_mode),
                    subtitle = darkModeLabel,
                    icon = Icons.Default.DarkMode,
                    onClick = { showDarkModeDialog = true }
                )
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_menu_at_touch),
                    subtitle = stringResource(R.string.settings_menu_at_touch_desc),
                    checked = menuAtTouch,
                    onCheckedChange = { viewModel.setMenuAtTouch(it) }
                )
            }

            item {
                val defaultJumpTargetLabel = when (defaultJumpTarget) {
                    "hex" -> stringResource(R.string.settings_default_jump_target_hex)
                    "disasm" -> stringResource(R.string.settings_default_jump_target_disasm)
                    else -> stringResource(R.string.settings_default_jump_target_ask)
                }
                SettingsItem(
                    title = stringResource(R.string.settings_default_jump_target),
                    subtitle = defaultJumpTargetLabel,
                    icon = Icons.Default.Settings,
                    onClick = { showDefaultJumpTargetDialog = true }
                )
            }

            item {
                HorizontalDivider()
                SettingsSectionHeader(stringResource(R.string.settings_decompiler))
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_decompiler_show_line_numbers),
                    subtitle = stringResource(R.string.settings_decompiler_show_line_numbers_desc),
                    checked = decompilerShowLineNumbers,
                    onCheckedChange = { viewModel.setDecompilerShowLineNumbers(it) }
                )
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_decompiler_word_wrap),
                    subtitle = stringResource(R.string.settings_decompiler_word_wrap_desc),
                    checked = decompilerWordWrap,
                    onCheckedChange = { viewModel.setDecompilerWordWrap(it) }
                )
            }

            item {
                val decompilerLabel = when(decompilerDefault) {
                    "native" -> stringResource(R.string.decompiler_native)
                    "r2dec" -> stringResource(R.string.decompiler_r2dec)
                    "aipdg" -> stringResource(R.string.decompiler_aipdg)
                    else -> stringResource(R.string.decompiler_r2ghidra)
                }
                SettingsItem(
                    title = stringResource(R.string.settings_decompiler_default),
                    subtitle = decompilerLabel,
                    icon = Icons.Default.Settings,
                    onClick = { showDecompilerDialog = true }
                )
            }

            item {
                HorizontalDivider()
                SettingsSectionHeader(stringResource(R.string.settings_about))
            }

            item {
                SettingsToggleItem(
                    title = stringResource(R.string.settings_auto_check_updates),
                    subtitle = stringResource(R.string.settings_auto_check_updates_desc),
                    checked = autoCheckUpdates,
                    onCheckedChange = { viewModel.setAutoCheckUpdates(it) }
                )
            }

            item {
                val isChecking by UpdateManager.isChecking.collectAsState()
                val checkingText = if (isChecking) stringResource(R.string.update_checking) else stringResource(R.string.update_check_desc)

                SettingsItem(
                    title = stringResource(R.string.update_check_title),
                    subtitle = checkingText,
                    icon = Icons.Default.SystemUpdate,
                    onClick = {
                        if (!isChecking) {
                            // 使用 CoroutineScope 启动协程
                            MainScope().launch {
                                try {
                                    val update = UpdateManager.checkForUpdate(context)
                                    if (update == null) {
                                        // Show "no update available" message
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.update_no_update),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                } catch (_: Exception) {
                                    // Show error message
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.update_check_failed),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }
                )
            }

            item {
                HorizontalDivider()
                Spacer(modifier = Modifier.height(8.dp))
                SettingsItem(
                    title = stringResource(R.string.settings_reset_all),
                    subtitle = stringResource(R.string.settings_reset_all_desc),
                    icon = Icons.Default.Restore,
                    onClick = { showResetDialog = true }
                )
            }
        }
    }
    
    if (showR2rcDialog) {
        AlertDialog(
            onDismissRequest = { showR2rcDialog = false },
            title = { Text(stringResource(R.string.settings_r2rc)) },
            text = {
                Column(modifier = Modifier.focusable()) {
                    OutlinedTextField(
                        value = tempR2rcContent,
                        onValueChange = { tempR2rcContent = it },
                        label = { Text(stringResource(R.string.settings_content_label)) },
                        modifier = Modifier.fillMaxWidth().height(300.dp),
                        maxLines = 20
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.saveR2rcContent(context, tempR2rcContent)
                    showR2rcDialog = false
                }) {
                    Text(stringResource(R.string.settings_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showR2rcDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }
    
    if (showLanguageDialog) {
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text(stringResource(R.string.settings_language)) },
            text = {
                Column {
                    appLanguageOptions.forEach { (tag, label) ->
                        LanguageOption(stringResource(label), tag, language) {
                            viewModel.setLanguage(it)
                            showLanguageDialog = false
                            showRestartDialog = true
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showRestartDialog) {
        AlertDialog(
            onDismissRequest = { showRestartDialog = false },
            title = { Text(stringResource(R.string.settings_restart_title)) },
            text = { Text(stringResource(R.string.settings_restart_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showRestartDialog = false
                    (context as? Activity)?.recreate()
                }) {
                    Text(stringResource(R.string.settings_restart_now))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartDialog = false }) {
                    Text(stringResource(R.string.settings_restart_later))
                }
            }
        )
    }

    if (showMigrateDialog && pendingNewProjectHome != null) {
        AlertDialog(
            onDismissRequest = {
                showMigrateDialog = false
                pendingNewProjectHome = null
            },
            title = { Text(stringResource(R.string.settings_migrate_title)) },
            text = { Text(stringResource(R.string.settings_migrate_message)) },
            confirmButton = {
                TextButton(onClick = {
                    val newPath = pendingNewProjectHome ?: return@TextButton
                    val previousPath = oldProjectHome
                    showMigrateDialog = false
                    pendingNewProjectHome = null
                    coroutineScope.launch {
                        val result = viewModel.migrateProjects(context, previousPath, newPath)
                        result.onSuccess {
                            viewModel.setProjectHome(newPath)
                        }.onFailure { err ->
                            Toast.makeText(
                                context,
                                err.message ?: "Migration failed",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }) {
                    Text(stringResource(R.string.settings_migrate_yes))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showMigrateDialog = false
                    viewModel.setProjectHome(pendingNewProjectHome)
                    pendingNewProjectHome = null
                }) {
                    Text(stringResource(R.string.settings_migrate_no))
                }
            }
        )
    }

    if (showSafPermissionsDialog) {
        val scrollState = rememberScrollState()
        AlertDialog(
            onDismissRequest = { showSafPermissionsDialog = false },
            title = { Text(stringResource(R.string.settings_saf_dialog_title)) },
            text = {
                if (persistedTreeAccess.isEmpty()) {
                    Text(stringResource(R.string.settings_saf_dialog_empty))
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(scrollState)
                    ) {
                        persistedTreeAccess.forEachIndexed { index, grant ->
                            ListItem(
                                headlineContent = { Text(grant.title) },
                                supportingContent = { Text(grant.summary) },
                                trailingContent = {
                                    TextButton(onClick = {
                                        viewModel.revokePersistedTreeAccess(context, grant.uri)
                                    }) {
                                        Text(stringResource(R.string.settings_saf_revoke))
                                    }
                                }
                            )
                            if (index != persistedTreeAccess.lastIndex) {
                                HorizontalDivider()
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSafPermissionsDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showDarkModeDialog) {
        AlertDialog(
            onDismissRequest = { showDarkModeDialog = false },
            title = { Text(stringResource(R.string.settings_dark_mode)) },
            text = {
                Column {
                    LanguageOption(stringResource(R.string.settings_dark_mode_system), "system", darkMode) { viewModel.setDarkMode(it); showDarkModeDialog = false }
                    LanguageOption(stringResource(R.string.settings_dark_mode_light), "light", darkMode) { viewModel.setDarkMode(it); showDarkModeDialog = false }
                    LanguageOption(stringResource(R.string.settings_dark_mode_dark), "dark", darkMode) { viewModel.setDarkMode(it); showDarkModeDialog = false }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDarkModeDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showDecompilerDialog) {
        AlertDialog(
            onDismissRequest = { showDecompilerDialog = false },
            title = { Text(stringResource(R.string.settings_decompiler_default)) },
            text = {
                Column {
                    LanguageOption(stringResource(R.string.decompiler_r2ghidra), "r2ghidra", decompilerDefault) { viewModel.setDecompilerDefault(it); showDecompilerDialog = false }
                    LanguageOption(stringResource(R.string.decompiler_r2dec), "r2dec", decompilerDefault) { viewModel.setDecompilerDefault(it); showDecompilerDialog = false }
                    LanguageOption(stringResource(R.string.decompiler_native), "native", decompilerDefault) { viewModel.setDecompilerDefault(it); showDecompilerDialog = false }
                    LanguageOption(stringResource(R.string.decompiler_aipdg), "aipdg", decompilerDefault) { viewModel.setDecompilerDefault(it); showDecompilerDialog = false }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDecompilerDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showDefaultJumpTargetDialog) {
        AlertDialog(
            onDismissRequest = { showDefaultJumpTargetDialog = false },
            title = { Text(stringResource(R.string.settings_default_jump_target)) },
            text = {
                Column {
                    LanguageOption(stringResource(R.string.settings_default_jump_target_ask), "ask", defaultJumpTarget) {
                        viewModel.setDefaultJumpTarget(it)
                        showDefaultJumpTargetDialog = false
                    }
                    LanguageOption(stringResource(R.string.settings_default_jump_target_hex), "hex", defaultJumpTarget) {
                        viewModel.setDefaultJumpTarget(it)
                        showDefaultJumpTargetDialog = false
                    }
                    LanguageOption(stringResource(R.string.settings_default_jump_target_disasm), "disasm", defaultJumpTarget) {
                        viewModel.setDefaultJumpTarget(it)
                        showDefaultJumpTargetDialog = false
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDefaultJumpTargetDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showTerminalLaunchModeDialog) {
        AlertDialog(
            onDismissRequest = { showTerminalLaunchModeDialog = false },
            title = { Text(stringResource(R.string.settings_terminal_launch_mode)) },
            text = {
                Column {
                    LanguageOption(
                        stringResource(R.string.terminal_launch_proot_title),
                        SettingsManager.TERMINAL_LAUNCH_MODE_PROOT,
                        terminalLaunchMode
                    ) {
                        viewModel.setTerminalLaunchMode(it)
                        showTerminalLaunchModeDialog = false
                    }
                    LanguageOption(
                        stringResource(R.string.terminal_launch_system_title),
                        SettingsManager.TERMINAL_LAUNCH_MODE_SYSTEM,
                        terminalLaunchMode
                    ) {
                        viewModel.setTerminalLaunchMode(it)
                        showTerminalLaunchModeDialog = false
                    }
                    LanguageOption(
                        stringResource(R.string.terminal_launch_ask_title),
                        SettingsManager.TERMINAL_LAUNCH_MODE_ASK,
                        terminalLaunchMode
                    ) {
                        viewModel.setTerminalLaunchMode(it)
                        showTerminalLaunchModeDialog = false
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTerminalLaunchModeDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showMaxLogDialog) {
        AlertDialog(
            onDismissRequest = { showMaxLogDialog = false },
            title = { Text(stringResource(R.string.settings_max_log_entries)) },
            text = {
                Column(modifier = Modifier.focusable()) {
                    OutlinedTextField(
                        value = tempMaxLog,
                        onValueChange = { tempMaxLog = it.filter { c -> c.isDigit() } },
                        label = { Text(stringResource(R.string.settings_max_log_entries_desc)) },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val value = tempMaxLog.toIntOrNull()
                    if (value != null && value > 0) {
                        viewModel.setMaxLogEntries(value)
                    }
                    showMaxLogDialog = false
                }) {
                    Text(stringResource(R.string.settings_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showMaxLogDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showAiTruncateDialog) {
        AlertDialog(
            onDismissRequest = { showAiTruncateDialog = false },
            title = { Text(stringResource(R.string.settings_ai_truncate_limit)) },
            text = {
                Column(modifier = Modifier.focusable()) {
                    OutlinedTextField(
                        value = tempAiTruncateLimit,
                        onValueChange = { tempAiTruncateLimit = it.filter { c -> c.isDigit() } },
                        label = { Text(stringResource(R.string.settings_ai_truncate_limit_desc)) },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val value = tempAiTruncateLimit.toIntOrNull()
                    if (value != null && value > 0) {
                        viewModel.setAiOutputTruncateLimit(value)
                    }
                    showAiTruncateDialog = false
                }) {
                    Text(stringResource(R.string.settings_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAiTruncateDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showAiMaxRoundsDialog) {
        AlertDialog(
            onDismissRequest = { showAiMaxRoundsDialog = false },
            title = { Text(stringResource(R.string.settings_ai_max_tool_rounds)) },
            text = {
                Column(modifier = Modifier.focusable()) {
                    OutlinedTextField(
                        value = tempAiMaxRounds,
                        onValueChange = { tempAiMaxRounds = it.filter { c -> c.isDigit() } },
                        label = { Text(stringResource(R.string.settings_ai_max_tool_rounds_desc)) },
                        placeholder = { Text(stringResource(R.string.settings_ai_max_tool_rounds_unlimited)) },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val value = tempAiMaxRounds.toIntOrNull() ?: 0
                    viewModel.setAiMaxToolRounds(value)
                    showAiMaxRoundsDialog = false
                }) {
                    Text(stringResource(R.string.settings_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAiMaxRoundsDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showHttpPortDialog) {
        AlertDialog(
            onDismissRequest = { showHttpPortDialog = false },
            title = { Text(stringResource(R.string.settings_http_port)) },
            text = {
                Column(modifier = Modifier.focusable()) {
                    OutlinedTextField(
                        value = tempHttpPort,
                        onValueChange = { tempHttpPort = it.filter { c -> c.isDigit() } },
                        label = { Text(stringResource(R.string.settings_http_port_desc)) },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val value = tempHttpPort.toIntOrNull()
                    if (value != null && value in 1024..65535) {
                        viewModel.setHttpPort(value)
                    }
                    showHttpPortDialog = false
                }) {
                    Text(stringResource(R.string.settings_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showHttpPortDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showProotBuildModeDialog) {
        AlertDialog(
            onDismissRequest = { showProotBuildModeDialog = false },
            title = { Text(stringResource(R.string.proot_build_mode_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.proot_build_mode_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                    // Auto
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                pendingProotBuildMode = "auto"
                                viewModel.setProotBuildMode("auto")
                                showProotBuildModeDialog = false
                                coroutineScope.launch {
                                    if (ProotInstaller.isEnvironmentReady(context)) {
                                        viewModel.setUseProotMode(true)
                                    } else {
                                        val result = ProotInstaller.install(context, rootfsAlias = prootRootfsAlias)
                                        viewModel.setUseProotMode(result.isSuccess)
                                    }
                                }
                            }
                            .padding(vertical = 8.dp, horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = prootBuildMode == "auto" && useProotMode,
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(stringResource(R.string.proot_build_mode_auto))
                            Text(
                                text = stringResource(R.string.proot_build_mode_auto_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    // Manual
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                pendingProotBuildMode = "manual"
                                viewModel.setProotBuildMode("manual")
                                tempProotRootfsAlias = prootRootfsAlias
                                showProotBuildModeDialog = false
                                showProotRootfsDialog = true
                            }
                            .padding(vertical = 8.dp, horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = prootBuildMode == "manual" && useProotMode,
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(stringResource(R.string.proot_build_mode_manual))
                            Text(
                                text = stringResource(R.string.proot_build_mode_manual_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    // Custom
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                pendingProotBuildMode = "custom"
                                viewModel.setProotBuildMode("custom")
                                viewModel.setUseProotMode(true)
                                showProotBuildModeDialog = false
                            }
                            .padding(vertical = 8.dp, horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = prootBuildMode == "custom" && useProotMode,
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(stringResource(R.string.proot_build_mode_custom))
                            Text(
                                text = stringResource(R.string.proot_build_mode_custom_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showProotBuildModeDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showProotRootfsDialog) {
        AlertDialog(
            onDismissRequest = { showProotRootfsDialog = false },
            title = { Text(stringResource(R.string.proot_rootfs_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stringResource(R.string.proot_rootfs_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                    prootRootfsOptions.forEach { option ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { tempProotRootfsAlias = option.alias }
                                .padding(vertical = 8.dp, horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = tempProotRootfsAlias == option.alias,
                                onClick = null
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(option.displayName)
                                val rootfsSubtitle = buildString {
                                    append(option.alias)
                                    if (option.comment.isNotBlank()) {
                                        append(" · ")
                                        append(option.comment)
                                    }
                                }
                                Text(
                                    text = rootfsSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val selectedAlias = tempProotRootfsAlias.ifBlank { prootRootfsAlias }
                    viewModel.setProotRootfsAlias(selectedAlias)
                    showProotRootfsDialog = false
                    coroutineScope.launch {
                        val result = if (prootBuildMode == "auto") {
                            ProotInstaller.install(context, rootfsAlias = selectedAlias)
                        } else {
                            ProotInstaller.installManual(
                                context,
                                rootfsAlias = selectedAlias
                            )
                        }
                        viewModel.setUseProotMode(result.isSuccess)
                    }
                }) {
                    Text(stringResource(R.string.proot_rootfs_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showProotRootfsDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showProotCustomCommandDialog) {
        AlertDialog(
            onDismissRequest = { showProotCustomCommandDialog = false },
            title = { Text(stringResource(R.string.proot_custom_command)) },
            text = {
                Column(modifier = Modifier.focusable()) {
                    OutlinedTextField(
                        value = tempProotCustomCommand,
                        onValueChange = { tempProotCustomCommand = it },
                        label = { Text(stringResource(R.string.proot_custom_command_desc)) },
                        placeholder = { Text(stringResource(R.string.proot_custom_command_hint)) },
                        modifier = Modifier.fillMaxWidth().height(150.dp),
                        maxLines = 5
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setProotCustomCommand(tempProotCustomCommand)
                    showProotCustomCommandDialog = false
                }) {
                    Text(stringResource(R.string.settings_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showProotCustomCommandDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showProotReinstallDialog) {
        AlertDialog(
            onDismissRequest = { showProotReinstallDialog = false },
            title = { Text(stringResource(R.string.proot_reinstall)) },
            text = { Text(stringResource(R.string.proot_reinstall_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showProotReinstallDialog = false
                    coroutineScope.launch {
                        if (prootBuildMode == "manual") {
                            ProotInstaller.installManual(
                                context,
                                rootfsAlias = prootRootfsAlias,
                                forceReinstall = true
                            )
                        } else {
                            ProotInstaller.install(context, rootfsAlias = prootRootfsAlias, forceReinstall = true)
                        }
                    }
                }) {
                    Text(stringResource(R.string.settings_reset))
                }
            },
            dismissButton = {
                TextButton(onClick = { showProotReinstallDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (prootInstallState.status != top.wsdx233.r2droid.util.ProotInstallState.Status.IDLE) {
        ProotInstallDialog(
            state = prootInstallState,
            onClose = { ProotInstaller.resetState() },
            onRetry = {
                coroutineScope.launch {
                    if (prootBuildMode == "manual") {
                        ProotInstaller.installManual(context, rootfsAlias = prootRootfsAlias, forceReinstall = false)
                    } else {
                        ProotInstaller.install(context, rootfsAlias = prootRootfsAlias, forceReinstall = false)
                    }
                }
            }
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.settings_reset_all)) },
            text = { Text(stringResource(R.string.settings_reset_all_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showResetDialog = false
                    viewModel.resetAll(context)
                    showRestartDialog = true
                }) {
                    Text(stringResource(R.string.settings_reset))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showAiProviderSettings) {
        Dialog(
            onDismissRequest = { showAiProviderSettings = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(modifier = Modifier.fillMaxSize()) {
                val aiViewModel: AiViewModel = hiltViewModel()
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text(stringResource(R.string.settings_ai_provider)) },
                            navigationIcon = {
                                IconButton(onClick = { showAiProviderSettings = false }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                                }
                            }
                        )
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        AiProviderSettingsScreen(viewModel = aiViewModel)
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 24.dp, bottom = 8.dp)
    )
}

@Composable
fun SettingsItem(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = { Icon(icon, contentDescription = null) },
        trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = null) },
        modifier = Modifier.clickable(onClick = onClick)
    )
}

@Composable
fun SettingsToggleItem(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        trailingContent = {
            Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            thumbContent = if (checked) {
            {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize),
                )
            }
            } else {
                {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        modifier = Modifier.size(SwitchDefaults.IconSize),
                        )
                    }
                }
            )
        },
        modifier = Modifier.clickable { onCheckedChange(!checked) }
    )
}

@Composable
fun LanguageOption(label: String, value: String, currentValue: String, onSelect: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect(value) }
            .padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(
            selected = (value == currentValue),
            onClick = { onSelect(value) }
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = label)
    }
}
