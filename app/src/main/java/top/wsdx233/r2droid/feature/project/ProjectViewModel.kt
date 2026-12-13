package top.wsdx233.r2droid.feature.project

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import org.radare.r2pipe.kotlin.R2PipeSession

import top.wsdx233.r2droid.core.data.db.*
import top.wsdx233.r2droid.core.data.model.*
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.feature.bininfo.data.BinInfoRepository
import top.wsdx233.r2droid.feature.disasm.data.DisasmAddressLayout
import top.wsdx233.r2droid.feature.project.data.PreparedReplayScript
import top.wsdx233.r2droid.feature.project.data.AnalysisIndex
import top.wsdx233.r2droid.feature.project.data.functionOverview
import top.wsdx233.r2droid.feature.project.data.functionPages
import top.wsdx233.r2droid.feature.project.data.ProjectRepository
import top.wsdx233.r2droid.feature.project.data.SavedProjectRepository
import top.wsdx233.r2droid.feature.r2frida.data.R2FridaRepository
import top.wsdx233.r2droid.util.ProjectFileUtils
import top.wsdx233.r2droid.util.ProgressiveAnalysis
import top.wsdx233.r2droid.util.R2PipeManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject

/**
 * Extensible graph type enum. Add new types here as needed.
 */
enum class GraphType {
    FunctionFlow,   // agj - function basic block flow graph
    XrefGraph,       // agrj - cross-reference graph
    CallGraph,       // agcj - function call graph
    GlobalCallGraph, // agCj - global function call graph
    DataRefGraph     // agaj - data reference graph
}

sealed interface ProjectEvent {
    data class JumpToAddress(val address: Long) : ProjectEvent
    data class UpdateCursor(val address: Long) : ProjectEvent
    object NavigateBack : ProjectEvent
    object RequestScrollToSelection : ProjectEvent
    object RefreshAllViews : ProjectEvent
    data class LoadSections(val forceRefresh: Boolean = false) : ProjectEvent
    data class LoadSymbols(val forceRefresh: Boolean = false) : ProjectEvent
    data class LoadExports(val forceRefresh: Boolean = false) : ProjectEvent
    data class LoadImports(val forceRefresh: Boolean = false) : ProjectEvent
    data class LoadRelocations(val forceRefresh: Boolean = false) : ProjectEvent
    data class LoadStrings(val forceRefresh: Boolean = false) : ProjectEvent
    data class LoadFunctions(val forceRefresh: Boolean = false) : ProjectEvent
    object LoadDecompilation : ProjectEvent
    data class JumpAndDecompile(val address: Long) : ProjectEvent
    data class SwitchDecompiler(val decompilerType: String) : ProjectEvent
    data class LoadGraph(val graphType: GraphType) : ProjectEvent
    object Initialize : ProjectEvent
    object StartRestoreSession : ProjectEvent
    object StartCustomCommandSession : ProjectEvent
    data class StartAnalysisSession(
        val cmd: String,
        val writable: Boolean,
        val flags: String,
        val saveAsProject: Boolean = false,
        val projectName: String = "",
        val copyBinary: Boolean = false,
        val writeCacheEnabled: Boolean = false,
        val mode: ProjectMode = ProjectMode.FAST
    ) : ProjectEvent
    object ClearLogs : ProjectEvent
    data class ExecuteCommand(val cmd: String, val callback: (String) -> Unit) : ProjectEvent
    data class SaveProject(
        val name: String,
        val analysisLevel: String = "",
        val copyBinary: Boolean = false
    ) : ProjectEvent
    data class UpdateProject(val projectId: String) : ProjectEvent
    data class ExportBinaryCopy(val uri: android.net.Uri) : ProjectEvent
    data class ExportLegacyScript(val uri: android.net.Uri, val projectId: String? = null) : ProjectEvent
    object ResetSaveState : ProjectEvent
    object ResetReconnectState : ProjectEvent
    object ClearFunctionsCache : ProjectEvent
}

sealed class ProjectUiState {
    object Idle : ProjectUiState()
    data class Configuring(val filePath: String) : ProjectUiState()
    data class Analyzing(val isRestoring: Boolean = false) : ProjectUiState()
    object Loading : ProjectUiState()
    data class Success(
        val binInfo: BinInfo? = null,
        val sections: List<Section>? = null,
        val symbols: List<Symbol>? = null,
        val exports: List<ExportInfo>? = null,
        val imports: List<ImportInfo>? = null,
        val relocations: List<Relocation>? = null,
        val strings: List<StringInfo>? = null,
        val functions: List<FunctionInfo>? = null,
        val hexReady: Boolean = false, // Indicates hex viewer is ready (virtualized)
        val disasmReady: Boolean = false, // Indicates disasm viewer is ready (virtualized)
        val disassembly: List<DisasmInstruction>? = null,
        val decompilation: DecompilationData? = null,
        val decompilationLoading: Boolean = false,
        val decompilationError: String? = null,
        val graphData: GraphData? = null,
        val graphType: GraphType = GraphType.FunctionFlow,
        val graphLoading: Boolean = false,
        val cursorAddress: Long = 0L,
        val sessionToken: R2PipeSession,
        val disasmLayout: DisasmAddressLayout? = null, // null means the initial snapshot is still pending
        val sectionsSyncFailed: Boolean = false,
        val functionsSyncFailed: Boolean = false
    ) : ProjectUiState()
    data class Error(val message: String) : ProjectUiState()
}



// Save project state
sealed class SaveProjectState {
    object Idle : SaveProjectState()
    object Saving : SaveProjectState()
    data class Success(val message: String) : SaveProjectState()
    data class Error(val message: String) : SaveProjectState()
}

sealed class ExportBinaryState {
    object Idle : ExportBinaryState()
    object Exporting : ExportBinaryState()
    data class Success(val message: String) : ExportBinaryState()
    data class Error(val message: String) : ExportBinaryState()
}

sealed class ReconnectState {
    object Idle : ReconnectState()
    object Reconnecting : ReconnectState()
    data class Success(val message: String) : ReconnectState()
    data class Error(val message: String) : ReconnectState()
}

data class LegacyRestoreNotice(
    val projectId: String,
    val projectName: String,
    val sessionToken: R2PipeSession
)

/**
 * Debug wrapper: logs every load() call from the Paging library
 * so we can see exactly what offset/limit is being requested.
 */
private class LoggingPagingSource<T : Any>(
    private val delegate: PagingSource<Int, T>,
    private val tag: String
) : PagingSource<Int, T>() {

    init {
        // Forward invalidation from delegate to this wrapper
        delegate.registerInvalidatedCallback { invalidate() }
        registerInvalidatedCallback { delegate.invalidate() }
    }

    override fun getRefreshKey(state: PagingState<Int, T>): Int? {
        return delegate.getRefreshKey(state)
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val type = when (params) {
            is LoadParams.Refresh -> "REFRESH"
            is LoadParams.Append -> "APPEND"
            is LoadParams.Prepend -> "PREPEND"
        }
        Log.d(tag, "load($type) key=${params.key}, loadSize=${params.loadSize}")
        val start = System.currentTimeMillis()
        val result = delegate.load(params)
        val elapsed = System.currentTimeMillis() - start
        when (result) {
            is LoadResult.Page -> Log.d(tag, "  -> Page: ${result.data.size} items, prev=${result.prevKey}, next=${result.nextKey}, ${elapsed}ms")
            is LoadResult.Error -> Log.e(tag, "  -> Error: ${result.throwable}", result.throwable)
            is LoadResult.Invalid -> Log.w(tag, "  -> Invalid, ${elapsed}ms")
        }
        return result
    }

    override val jumpingSupported: Boolean get() = delegate.jumpingSupported
}

@HiltViewModel
class ProjectViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: ProjectRepository,
    private val savedProjectRepository: SavedProjectRepository,
    private val binInfoRepository: BinInfoRepository,
    private val stringDao: StringDao,
    private val sectionDao: SectionDao,
    private val symbolDao: SymbolDao,
    private val importDao: ImportDao,
    private val relocationDao: RelocationDao,
    private val functionDao: FunctionDao
) : ViewModel() {

    // Detect active pipe changes without treating selection of the same pipe as a reconnect.
    private var observedSessionToken: R2PipeSession? = null
    private var sectionSyncJob: Job? = null
    private var sectionSyncSession: R2PipeSession? = null

    private sealed interface LastLaunchAttempt {
        data class Analysis(
            val filePath: String,
            val analysisCmd: String,
            val writable: Boolean,
            val startupFlags: String,
            val saveAsProject: Boolean,
            val projectName: String,
            val copyBinary: Boolean,
            val writeCacheEnabled: Boolean,
            val mode: ProjectMode
        ) : LastLaunchAttempt

        data class Restore(
            val filePath: String,
            val restore: R2PipeManager.PendingProjectRestore
        ) : LastLaunchAttempt

        data class CustomCommand(
            val rawArgs: String
        ) : LastLaunchAttempt
    }

    @Volatile
    private var lastLaunchAttempt: LastLaunchAttempt? = null

    private fun setErrorState(message: String) {
        val firstLine = message.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val currentLogs = top.wsdx233.r2droid.util.LogManager.logs.value
        val alreadyLogged = firstLine.isNotEmpty() && currentLogs.lastOrNull()?.let {
            it.type == top.wsdx233.r2droid.util.LogType.ERROR && it.message.contains(firstLine)
        } == true
        if (!alreadyLogged) {
            top.wsdx233.r2droid.util.LogManager.log(top.wsdx233.r2droid.util.LogType.ERROR, message)
        }
        _uiState.value = ProjectUiState.Error(message)
    }

    fun canReconfigureFailedSession(): Boolean = lastLaunchAttempt is LastLaunchAttempt.Analysis

    fun reconfigureFailedSession() {
        val attempt = lastLaunchAttempt as? LastLaunchAttempt.Analysis ?: return
        _uiState.value = ProjectUiState.Configuring(attempt.filePath)
    }

    private val _uiState = MutableStateFlow<ProjectUiState>(ProjectUiState.Idle)
    val uiState: StateFlow<ProjectUiState> = _uiState.asStateFlow()

    // Expose logs from LogManager
    val logs: StateFlow<List<top.wsdx233.r2droid.util.LogEntry>> = top.wsdx233.r2droid.util.LogManager.logs
    
    // Clear logs
    fun clearLogs() {
        top.wsdx233.r2droid.util.LogManager.clear()
    }
    
    // Save project state
    private val _saveProjectState = MutableStateFlow<SaveProjectState>(SaveProjectState.Idle)
    val saveProjectState: StateFlow<SaveProjectState> = _saveProjectState.asStateFlow()

    private val _exportBinaryState = MutableStateFlow<ExportBinaryState>(ExportBinaryState.Idle)
    val exportBinaryState: StateFlow<ExportBinaryState> = _exportBinaryState.asStateFlow()

    private val _exportLegacyScriptState = MutableStateFlow<ExportBinaryState>(ExportBinaryState.Idle)
    val exportLegacyScriptState: StateFlow<ExportBinaryState> = _exportLegacyScriptState.asStateFlow()

    private val _hasLegacyScript = MutableStateFlow(false)
    val hasLegacyScript: StateFlow<Boolean> = _hasLegacyScript.asStateFlow()

    private val _legacyRestoreNotice = MutableStateFlow<LegacyRestoreNotice?>(null)
    val legacyRestoreNotice: StateFlow<LegacyRestoreNotice?> = _legacyRestoreNotice.asStateFlow()

    private val _reconnectState = MutableStateFlow<ReconnectState>(ReconnectState.Idle)
    val reconnectState: StateFlow<ReconnectState> = _reconnectState.asStateFlow()
    
    // === Strings Paging ===
    private val _stringsSearchQuery = MutableStateFlow("")
    val stringsSearchQuery: StateFlow<String> = _stringsSearchQuery.asStateFlow()

    // 字符串是否正在同步到数据库
    private val _stringsSyncing = MutableStateFlow(false)
    val stringsSyncing: StateFlow<Boolean> = _stringsSyncing.asStateFlow()

    private val _stringsUseFullRange = MutableStateFlow(false)
    val stringsUseFullRange: StateFlow<Boolean> = _stringsUseFullRange.asStateFlow()

    private fun escapeLikeQuery(query: String): String =
        query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    @OptIn(ExperimentalCoroutinesApi::class)
    val stringsPagingData: Flow<PagingData<StringEntity>> = _stringsSearchQuery.flatMapLatest { query ->
        Pager(PagingConfig(pageSize = 100, prefetchDistance = 30, enablePlaceholders = true, initialLoadSize = 200)) {
            if (query.isBlank()) stringDao.getPagingSource()
            else stringDao.searchStrings(escapeLikeQuery(query))
        }.flow
    }.cachedIn(viewModelScope)

    fun updateStringsSearchQuery(query: String) {
        _stringsSearchQuery.value = query
    }

    fun setStringsUseFullRange(enabled: Boolean) {
        if (_stringsUseFullRange.value == enabled) return
        _stringsUseFullRange.value = enabled
        val current = _uiState.value as? ProjectUiState.Success ?: return
        _uiState.value = current.copy(strings = null)
        loadStrings()
    }

    // === Sections Paging ===
    private val _sectionsSearchQuery = MutableStateFlow("")
    val sectionsSearchQuery: StateFlow<String> = _sectionsSearchQuery.asStateFlow()
    private val _sectionsSyncing = MutableStateFlow(false)
    val sectionsSyncing: StateFlow<Boolean> = _sectionsSyncing.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val sectionsPagingData: Flow<PagingData<SectionEntity>> = _sectionsSearchQuery.flatMapLatest { query ->
        Pager(PagingConfig(pageSize = 100, prefetchDistance = 30, enablePlaceholders = true, initialLoadSize = 200)) {
            if (query.isBlank()) sectionDao.getPagingSource() else sectionDao.search(escapeLikeQuery(query))
        }.flow
    }.cachedIn(viewModelScope)

    fun updateSectionsSearchQuery(query: String) { _sectionsSearchQuery.value = query }

    // === Symbols Paging ===
    private val _symbolsSearchQuery = MutableStateFlow("")
    val symbolsSearchQuery: StateFlow<String> = _symbolsSearchQuery.asStateFlow()
    private val _symbolsSyncing = MutableStateFlow(false)
    val symbolsSyncing: StateFlow<Boolean> = _symbolsSyncing.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val symbolsPagingData: Flow<PagingData<SymbolEntity>> = _symbolsSearchQuery.flatMapLatest { query ->
        Pager(PagingConfig(pageSize = 100, prefetchDistance = 30, enablePlaceholders = true, initialLoadSize = 200)) {
            if (query.isBlank()) symbolDao.getPagingSource() else symbolDao.search(escapeLikeQuery(query))
        }.flow
    }.cachedIn(viewModelScope)

    fun updateSymbolsSearchQuery(query: String) { _symbolsSearchQuery.value = query }

    // === Exports ===
    private val _exportsSearchQuery = MutableStateFlow("")
    val exportsSearchQuery: StateFlow<String> = _exportsSearchQuery.asStateFlow()
    private val _exportsLoading = MutableStateFlow(false)
    val exportsLoading: StateFlow<Boolean> = _exportsLoading.asStateFlow()

    fun updateExportsSearchQuery(query: String) { _exportsSearchQuery.value = query }

    // === Imports Paging ===
    private val _importsSearchQuery = MutableStateFlow("")
    val importsSearchQuery: StateFlow<String> = _importsSearchQuery.asStateFlow()
    private val _importsSyncing = MutableStateFlow(false)
    val importsSyncing: StateFlow<Boolean> = _importsSyncing.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val importsPagingData: Flow<PagingData<ImportEntity>> = _importsSearchQuery.flatMapLatest { query ->
        Pager(PagingConfig(pageSize = 100, prefetchDistance = 30, enablePlaceholders = true, initialLoadSize = 200)) {
            if (query.isBlank()) importDao.getPagingSource() else importDao.search(escapeLikeQuery(query))
        }.flow
    }.cachedIn(viewModelScope)

    fun updateImportsSearchQuery(query: String) { _importsSearchQuery.value = query }

    // === Relocations Paging ===
    private val _relocationsSearchQuery = MutableStateFlow("")
    val relocationsSearchQuery: StateFlow<String> = _relocationsSearchQuery.asStateFlow()
    private val _relocationsSyncing = MutableStateFlow(false)
    val relocationsSyncing: StateFlow<Boolean> = _relocationsSyncing.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val relocationsPagingData: Flow<PagingData<RelocationEntity>> = _relocationsSearchQuery.flatMapLatest { query ->
        Pager(PagingConfig(pageSize = 100, prefetchDistance = 30, enablePlaceholders = true, initialLoadSize = 200)) {
            if (query.isBlank()) relocationDao.getPagingSource() else relocationDao.search(escapeLikeQuery(query))
        }.flow
    }.cachedIn(viewModelScope)

    fun updateRelocationsSearchQuery(query: String) { _relocationsSearchQuery.value = query }

    // === Functions Paging ===
    private val _functionsSearchQuery = MutableStateFlow("")
    private val functionIndex = MutableStateFlow<AnalysisIndex?>(null)
    val functionsSearchQuery: StateFlow<String> = _functionsSearchQuery.asStateFlow()
    private val _functionsSyncing = MutableStateFlow(false)
    val functionsSyncing: StateFlow<Boolean> = _functionsSyncing.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val functionsPagingData: Flow<PagingData<FunctionEntity>> =
        _functionsSearchQuery.combine(functionIndex, ::Pair).flatMapLatest { (query, index) ->
        Pager(PagingConfig(pageSize = 100, prefetchDistance = 30, enablePlaceholders = true, initialLoadSize = 200)) {
            val source = index?.takeIf { it.directPages }?.functionPages(query)
                ?: if (query.isBlank()) functionDao.getPagingSource() else functionDao.search(escapeLikeQuery(query))
            LoggingPagingSource(source, "PagingLoad-Functions")
        }.flow
    }.cachedIn(viewModelScope)

    fun updateFunctionsSearchQuery(query: String) { _functionsSearchQuery.value = query }

    // === Hex/Disasm coordination ===
    // Event to notify UI that data might have changed globally (e.g. via console command)
    private val _globalDataInvalidated = MutableStateFlow(0L)
    val globalDataInvalidated: StateFlow<Long> = _globalDataInvalidated.asStateFlow()

    // Scroll to selection trigger - increment to trigger scroll to current cursor position
    private val _scrollToSelectionTrigger = MutableStateFlow(0)
    val scrollToSelectionTrigger: StateFlow<Int> = _scrollToSelectionTrigger.asStateFlow()

    // Track current detail tab to avoid unnecessary decompilation calls
    // 0=Hex, 1=Disasm, 2=Decompiler, 3=Graph
    var currentDetailTab: Int = 1

    // Project-scoped decompiler type (initialized from global default)
    private val _currentDecompiler = MutableStateFlow(SettingsManager.decompilerDefault)
    val currentDecompiler: StateFlow<String> = _currentDecompiler.asStateFlow()

    // Decompiler display settings (reactive)
    private val _decompilerShowLineNumbers = MutableStateFlow(SettingsManager.decompilerShowLineNumbers)
    val decompilerShowLineNumbers: StateFlow<Boolean> = _decompilerShowLineNumbers.asStateFlow()

    private val _decompilerWordWrap = MutableStateFlow(SettingsManager.decompilerWordWrap)
    val decompilerWordWrap: StateFlow<Boolean> = _decompilerWordWrap.asStateFlow()

    private val _decompilerSoraMode = MutableStateFlow(false)
    val decompilerSoraMode: StateFlow<Boolean> = _decompilerSoraMode.asStateFlow()
    fun toggleSoraMode() { _decompilerSoraMode.value = !_decompilerSoraMode.value }

    private val _decompilerZoomScale = MutableStateFlow(SettingsManager.decompilerZoomScale)
    val decompilerZoomScale: StateFlow<Float> = _decompilerZoomScale.asStateFlow()

    private val _resetZoomTrigger = MutableStateFlow(0)
    val resetZoomTrigger: StateFlow<Int> = _resetZoomTrigger.asStateFlow()

    fun toggleLineNumbers() {
        val new = !_decompilerShowLineNumbers.value
        _decompilerShowLineNumbers.value = new
        SettingsManager.decompilerShowLineNumbers = new
    }

    fun toggleWordWrap() {
        val new = !_decompilerWordWrap.value
        _decompilerWordWrap.value = new
        SettingsManager.decompilerWordWrap = new
    }

    fun updateDecompilerZoomScale(scale: Float) {
        _decompilerZoomScale.value = scale
        SettingsManager.decompilerZoomScale = scale
    }

    fun resetDecompilerZoom() {
        _decompilerZoomScale.value = 1f
        SettingsManager.decompilerZoomScale = 1f
        _resetZoomTrigger.value++
    }
    
    fun onEvent(event: ProjectEvent) {
        when (event) {
            is ProjectEvent.Initialize -> initialize()
            is ProjectEvent.StartRestoreSession -> startRestoreSession()
            is ProjectEvent.StartCustomCommandSession -> startCustomCommandSession()
            is ProjectEvent.StartAnalysisSession -> startAnalysisSession(
                event.cmd,
                event.writable,
                event.flags,
                event.saveAsProject,
                event.projectName,
                event.copyBinary,
                event.writeCacheEnabled,
                event.mode
            )
            is ProjectEvent.JumpToAddress -> jumpToAddress(event.address)
            is ProjectEvent.UpdateCursor -> updateCursor(event.address)
            is ProjectEvent.NavigateBack -> navigateBack()
            is ProjectEvent.RequestScrollToSelection -> requestScrollToSelection()
            is ProjectEvent.RefreshAllViews -> refreshAllViews()
            is ProjectEvent.LoadSections -> loadSections(event.forceRefresh)
            is ProjectEvent.LoadSymbols -> loadSymbols(event.forceRefresh)
            is ProjectEvent.LoadExports -> loadExports(event.forceRefresh)
            is ProjectEvent.LoadImports -> loadImports(event.forceRefresh)
            is ProjectEvent.LoadRelocations -> loadRelocations(event.forceRefresh)
            is ProjectEvent.LoadStrings -> loadStrings(event.forceRefresh)
            is ProjectEvent.LoadFunctions -> loadFunctions(event.forceRefresh)
            is ProjectEvent.LoadDecompilation -> loadDecompilation()
            is ProjectEvent.JumpAndDecompile -> jumpAndDecompile(event.address)
            is ProjectEvent.SwitchDecompiler -> switchDecompiler(event.decompilerType)
            is ProjectEvent.LoadGraph -> loadGraph(event.graphType)
            is ProjectEvent.ClearLogs -> clearLogs()
            is ProjectEvent.ExecuteCommand -> executeCommand(event.cmd, event.callback)
            is ProjectEvent.SaveProject -> saveProject(event.name, event.analysisLevel, event.copyBinary)
            is ProjectEvent.UpdateProject -> updateProject(event.projectId)
            is ProjectEvent.ExportBinaryCopy -> exportBinaryCopy(event.uri)
            is ProjectEvent.ExportLegacyScript -> exportLegacyProjectScript(event.uri, event.projectId)
            is ProjectEvent.ResetSaveState -> resetSaveState()
            is ProjectEvent.ResetReconnectState -> resetReconnectState()
            is ProjectEvent.ClearFunctionsCache -> clearFunctionsCache()
        }
    }
    
    /**
     * Request the active viewer to scroll to the current cursor position (centered).
     * Called from TopAppBar button.
     */
    fun requestScrollToSelection() {
        _scrollToSelectionTrigger.value++
    }

    /**
     * Clear all caches and refresh hex/disasm/decompile views.
     * Called from long-press on the locate button.
     */
    fun refreshAllViews() {
        invalidateBinaryViews()
        loadDecompilation()
    }

    // Patch actions run outside the detail tabs. Discard stale bytes now; decompile on return.
    internal fun invalidateBinaryViews() {
        _globalDataInvalidated.value = System.currentTimeMillis()
        val current = _uiState.value as? ProjectUiState.Success ?: return
        _uiState.value = current.copy(decompilation = null, graphData = null)
        if (currentDetailTab == 2) loadDecompilation()
    }

    // Reload decompilation/graph after signature, variable type, or local type edits.
    internal fun invalidateDecompilationAndGraph() {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        _uiState.value = current.copy(decompilation = null, graphData = null)
        if (currentDetailTab == 2) loadDecompilation()
        else if (currentDetailTab == 3) loadGraph(current.graphType)
    }

    private fun clearFunctionsCache() {
        viewModelScope.launch {
            functionIndex.value?.invalidatePages() ?: functionDao.clearAll()
            val current = _uiState.value as? ProjectUiState.Success
            if (current != null) {
                _uiState.value = current.copy(functions = null)
            }
            refreshDisasmStructureOverlay()
        }
    }

    private val _disasmStructureOverlay = MutableStateFlow(AddressStructureOverlay.Empty)
    val disasmStructureOverlay: StateFlow<AddressStructureOverlay> = _disasmStructureOverlay.asStateFlow()
    private var structureOverlayJob: Job? = null
    private var autoFunctionsJob: Job? = null
    private var replayJob: Job? = null
    private var overviewDetailsJob: Job? = null

    private fun refreshDisasmStructureOverlay() {
        val state = _uiState.value as? ProjectUiState.Success ?: return
        val token = state.sessionToken
        val bin = state.binInfo
        val includeFunctions = state.functions != null
        val includeStrings = state.strings != null
        structureOverlayJob?.cancel()
        structureOverlayJob = viewModelScope.launch(Dispatchers.IO) {
            val markers = ArrayList<OverviewMarker>()
            bin?.entryPoints?.forEach { entry ->
                if (entry.vAddr >= 0) markers.add(OverviewMarker(entry.vAddr, OverviewMarkerKind.ENTRY))
            }
            bin?.mainAddr?.let { main ->
                if (main.vaddr > 0) markers.add(OverviewMarker(main.vaddr, OverviewMarkerKind.ENTRY))
            }
            val functions = if (includeFunctions) {
                runCatching { functionIndex.value?.functionOverview() ?: functionDao.getOverviewRows() }.getOrDefault(emptyList())
                    .mapNotNull { FunctionSpan.from(it.addr, it.size, it.name, it.nbbs) }
            } else emptyList()
            val strings = if (includeStrings) {
                runCatching { stringDao.getOverviewRows() }.getOrDefault(emptyList())
                    .mapNotNull { StringSpan.from(it.vAddr, it.length) }
            } else emptyList()
            val overlay = AddressStructureOverlay.of(functions, strings, markers)
            if (token === R2PipeManager.activeSessionPipe) {
                _disasmStructureOverlay.value = overlay
            }
        }
    }

    
    // === Address History Navigation ===
    // Stack to store previous addresses for back navigation
    private val addressHistory = ArrayDeque<Long>()
    private val MAX_HISTORY_SIZE = 50 // Limit history size to avoid memory issues

    // StateFlow to notify UI about history availability
    private val _canGoBack = MutableStateFlow(false)
    val canGoBack: StateFlow<Boolean> = _canGoBack.asStateFlow()

    // History dialog state
    data class HistoryState(
        val visible: Boolean = false,
        val isLoading: Boolean = false,
        val entries: List<top.wsdx233.r2droid.core.data.model.HistoryEntry> = emptyList()
    )

    private val _historyState = MutableStateFlow(HistoryState())
    val historyState: StateFlow<HistoryState> = _historyState.asStateFlow()

    fun showHistoryDialog() {
        if (addressHistory.isEmpty()) return
        _historyState.value = HistoryState(visible = true, isLoading = true)
        viewModelScope.launch {
            val addresses = addressHistory.toList().reversed()
            val result = repository.getHistoryDetails(addresses)
            val entries = result.getOrDefault(
                addresses.map { top.wsdx233.r2droid.core.data.model.HistoryEntry(address = it) }
            )
            _historyState.value = _historyState.value.copy(isLoading = false, entries = entries)
        }
    }

    fun dismissHistoryDialog() {
        _historyState.value = _historyState.value.copy(visible = false)
    }
    
    /**
     * Push current address to history before navigating to a new address.
     */
    private fun pushAddressToHistory(addr: Long) {
        // Don't push if it's the same as the last address in history
        if (addressHistory.lastOrNull() == addr) return
        
        addressHistory.addLast(addr)
        
        // Trim history if it exceeds max size
        while (addressHistory.size > MAX_HISTORY_SIZE) {
            addressHistory.removeFirst()
        }
        
        _canGoBack.value = addressHistory.isNotEmpty()
    }
    
    /**
     * Navigate back to the previous address in history.
     */
    fun navigateBack() {
        if (addressHistory.isEmpty()) return
        
        val previousAddr = addressHistory.removeLast()
        _canGoBack.value = addressHistory.isNotEmpty()
        
        // Navigate to previous address without adding to history
        jumpToAddressInternal(previousAddr)
    }
    
    // Global pointer
    private var currentOffset: Long = 0L

    init {
        // Init logic moved to initialize() to support ViewModel reuse
        // in simple navigation setups (Activity-scoped ViewModel)
    }

    private var symbolsSyncJob: Job? = null
    private var exportsLoadJob: Job? = null
    private var importsSyncJob: Job? = null
    private var relocationsSyncJob: Job? = null
    private var stringsSyncJob: Job? = null
    private var functionsSyncJob: Job? = null
    private var candidatesJob: Job? = null
    private var analysisChangesJob: Job? = null
    private var decompilationJob: Job? = null
    private var graphJob: Job? = null

    private fun cancelSessionBackgroundJobs() {
        sectionSyncJob?.cancel()
        replayJob?.cancel()
        overviewDetailsJob?.cancel()
        functionIndex.value = null
        autoFunctionsJob?.cancel()
        structureOverlayJob?.cancel()
        symbolsSyncJob?.cancel()
        exportsLoadJob?.cancel()
        importsSyncJob?.cancel()
        relocationsSyncJob?.cancel()
        stringsSyncJob?.cancel()
        functionsSyncJob?.cancel()
        functionsSyncJob = null
        candidatesJob?.cancel()
        candidatesJob = null
        analysisChangesJob?.cancel()
        decompilationJob?.cancel()
        graphJob?.cancel()
        _sectionsSyncing.value = false
        _symbolsSyncing.value = false
        _exportsLoading.value = false
        _importsSyncing.value = false
        _relocationsSyncing.value = false
        _stringsSyncing.value = false
        _functionsSyncing.value = false
    }

    private fun resetSessionTransientState(token: R2PipeSession?) {
        cancelSessionBackgroundJobs()
        currentOffset = 0L
        addressHistory.clear()
        _canGoBack.value = false
        _historyState.value = HistoryState()
        _disasmStructureOverlay.value = AddressStructureOverlay.Empty
        _saveProjectState.value = SaveProjectState.Idle
        _hasLegacyScript.value = false
        if (_legacyRestoreNotice.value?.sessionToken !== token) {
            _legacyRestoreNotice.value = null
        }
        refreshLegacyScriptAvailability(R2PipeManager.currentProjectId)
    }

    private fun onSessionSwitchedIfNeeded(): Boolean {
        val token = R2PipeManager.activeSessionPipe
        if (token === observedSessionToken) return false
        observedSessionToken = token
        resetSessionTransientState(token)
        _uiState.value = ProjectUiState.Loading
        return true
    }

    fun initialize() {
        // 避免在分析流程进行中被会话切换触发的 Initialize 覆盖状态（导致界面闪回配置页）
        if (_uiState.value is ProjectUiState.Analyzing) {
            return
        }

        val sessionChanged = onSessionSwitchedIfNeeded()
        val path = R2PipeManager.pendingFilePath
        val pendingRestore = R2PipeManager.pendingProjectRestore
        val customCmd = R2PipeManager.pendingCustomCommand

        if (customCmd != null) {
            // Custom command - skip config, go directly to analyzing
            _uiState.value = ProjectUiState.Analyzing(isRestoring = false)
        } else if (path != null) {
            if (pendingRestore != null) {
                // Restoring a saved project - skip config screen
                _uiState.value = ProjectUiState.Analyzing(isRestoring = true)
            } else {
                // New file waiting to be configured
                _uiState.value = ProjectUiState.Configuring(path)
            }
        } else {
             // No new file pending.
             // If we are already displaying data (Success), do nothing.
             // If we are Idle/Error, try to recover session if connected.
             if (sessionChanged || _uiState.value is ProjectUiState.Idle || _uiState.value is ProjectUiState.Error) {
                 if (R2PipeManager.isConnected) {
                    if (R2PipeManager.isR2FridaSession) {
                        showFridaSession(currentOffset)
                    } else {
                        loadOverview()
                    }
                } else {
                     _uiState.value = ProjectUiState.Error("No file selected or session active")
                }
             }
        }
    }
    
    /**
     * Start a restore session for a saved project.
     * Called from LaunchedEffect when restoring.
     * Opens the binary file and prepares a temporary filtered replay script concurrently without
     * modifying the stored project.r2.
     */
    fun startRestoreSession() {
        val path = R2PipeManager.pendingFilePath ?: return
        val restore = R2PipeManager.pendingProjectRestore ?: return

        // Consume pending restore immediately so intermediate session updates cannot re-trigger it.
        R2PipeManager.pendingFilePath = null
        R2PipeManager.pendingProjectRestore = null
        lastLaunchAttempt = LastLaunchAttempt.Restore(path, restore)
        
        viewModelScope.launch {
            _uiState.value = ProjectUiState.Analyzing(isRestoring = true)
            val started = System.nanoTime()
            
            // Clear logs before starting new session
            clearLogs()

            val preparedRef = AtomicReference<PreparedReplayScript?>(null)
            try {
                val (openResult, preparedResult) = coroutineScope {
                    val scriptDeferred = async {
                        savedProjectRepository.prepareReplayScript(restore.projectId).also { res ->
                            res.getOrNull()?.prepared?.let { preparedRef.set(it) }
                        }
                    }
                    val openDeferred = async {
                        R2PipeManager.createSession(
                            context, path, writeCacheEnabled = restore.writeCacheEnabled, currentProjectId = restore.projectId
                        )
                    }
                    openDeferred.await() to scriptDeferred.await()
                }
                
                val sessionId = openResult.getOrNull()
                if (sessionId == null) {
                    setErrorState(openResult.exceptionOrNull()?.message ?: "Unknown error")
                    return@launch
                }

                val openedSession = R2PipeManager.sessions.value[sessionId]
                val preparedReplay = preparedResult.getOrNull()
                if (preparedReplay == null) {
                    openedSession?.let {
                        R2PipeManager.closeSession(it, requireActive = false, discardWriteCache = true)
                    }
                    setErrorState(
                        preparedResult.exceptionOrNull()?.message ?: "Failed to restore project script"
                    )
                    return@launch
                }

                if (openedSession == null || openedSession.pipe !== R2PipeManager.activeSessionPipe) return@launch
                val result = savedProjectRepository.restore(openedSession, preparedReplay)
                if (openedSession.pipe !== R2PipeManager.activeSessionPipe) return@launch
                if (result.isFailure) {
                    R2PipeManager.closeSession(openedSession, requireActive = true, discardWriteCache = true)
                    setErrorState(result.exceptionOrNull()?.message ?: "Failed to restore project script")
                    return@launch
                }
                val replayReport = preparedReplay.prepared.report
                val restoredProject = preparedReplay.project
                openedSession.progressiveAnalysis.enabled = restoredProject.analysisLevel == ProgressiveAnalysis.LEVEL
                
                // Load Data (Overview only) and await before entry-point seek
                if (!loadOverviewSuspend()) return@launch
                
                val loaded = _uiState.value as? ProjectUiState.Success ?: return@launch
                if (loaded.sessionToken !== openedSession.pipe) return@launch
                currentOffset = loaded.binInfo?.entryPoints?.firstOrNull()?.vAddr ?: 0L
                _uiState.value = loaded.copy(cursorAddress = currentOffset)
                openedSession.restoreMetrics.update { it?.copy(foregroundMs = (System.nanoTime() - started) / 1_000_000) }

                refreshLegacyScriptAvailability(restore.projectId)
                if (replayReport.filteredLegacyPatches) {
                    _legacyRestoreNotice.value = LegacyRestoreNotice(
                        projectId = restoredProject.id,
                        projectName = restoredProject.name,
                        sessionToken = openedSession.pipe
                    )
                }
            } finally {
                preparedRef.getAndSet(null)?.cleanup()
            }
        }
    }

    fun startCustomCommandSession() {
        val rawArgs = R2PipeManager.pendingCustomCommand ?: return
        R2PipeManager.pendingCustomCommand = null
        lastLaunchAttempt = LastLaunchAttempt.CustomCommand(rawArgs)
        viewModelScope.launch {
            _uiState.value = ProjectUiState.Analyzing(isRestoring = false)
            clearLogs()
            val result = R2PipeManager.openRaw(context, rawArgs)
            if (result.isSuccess) {
                if (R2PipeManager.isR2FridaSession) {
                    showFridaSession(0L)
                } else {
                    loadOverview()
                }
            } else {
                setErrorState(
                    result.exceptionOrNull()?.message ?: "Unknown error"
                )
            }
        }
    }

    fun startAnalysisSession(
        analysisCmd: String,
        writable: Boolean,
        startupFlags: String,
        saveAsProject: Boolean = false,
        projectName: String = "",
        copyBinary: Boolean = false,
        writeCacheEnabled: Boolean = false,
        mode: ProjectMode = ProjectMode.FAST
    ) {
         val currentState = _uiState.value
         if (currentState is ProjectUiState.Configuring) {
             lastLaunchAttempt = LastLaunchAttempt.Analysis(
                 filePath = currentState.filePath,
                 analysisCmd = analysisCmd,
                 writable = writable,
                 startupFlags = startupFlags,
                 saveAsProject = saveAsProject,
                 projectName = projectName,
                 copyBinary = copyBinary,
                writeCacheEnabled = writeCacheEnabled,
                mode = mode
             )
             // 立即消费 pending 路径，避免 open() 过程中触发的 Initialize 将界面重置回配置/分析页
             R2PipeManager.pendingFilePath = null
             R2PipeManager.pendingAutoSaveProject = if (saveAsProject) {
                 R2PipeManager.PendingAutoSaveProject(
                     name = projectName.ifBlank { java.io.File(currentState.filePath).name.ifBlank { "Project" } },
                     analysisLevel = analysisCmd,
                     copyBinary = copyBinary
                 )
             } else {
                 null
             }

             viewModelScope.launch {
                 _uiState.value = ProjectUiState.Analyzing(isRestoring = false)
                 
                 // Clear logs before starting new session
                 clearLogs()
                 
                 val flags = if (writable && !writeCacheEnabled) "-w $startupFlags" else startupFlags
                 val openFilePath = if (copyBinary) {
                     runCatching {
                         withContext(Dispatchers.IO) {
                             ProjectFileUtils.copyFileToProjectBinaries(
                                 context = context,
                                 sourcePath = currentState.filePath,
                                 preferredName = java.io.File(currentState.filePath).name
                             ).absolutePath
                         }
                     }.getOrElse { error ->
                         R2PipeManager.pendingAutoSaveProject = null
                         setErrorState(
                             error.message ?: context.getString(top.wsdx233.r2droid.R.string.home_error_open_file)
                         )
                         return@launch
                     }
                 } else {
                     currentState.filePath
                 }
                 
                 // Open Session
                 val openResult = R2PipeManager.createSession(context, openFilePath, flags.trim(), writeCacheEnabled)

                 if (openResult.isSuccess) {
                     val session = R2PipeManager.sessions.value[openResult.getOrThrow()] ?: return@launch
                     if (session.pipe !== R2PipeManager.activeSessionPipe) return@launch
                     session.projectMode.value = mode.availableMode(session.supportsProjectDatabase)
                     if (analysisCmd == ProgressiveAnalysis.LEVEL) {
                         session.progressiveAnalysis.enabled = true
                     } else if (analysisCmd.isNotBlank() && analysisCmd != "none") {
                         R2PipeManager.execute(session, "$analysisCmd; iIj")
                     }
                     // Load Data (Overview only) and wait before entry-point seek / auto-save
                     if (!loadOverviewSuspend()) {
                         R2PipeManager.pendingAutoSaveProject = null
                         return@launch
                     }
                     
                     // Set initial offset to entry point if possible, else 0
                     val entryPointsResult = repository.getEntryPoints()
                     if (entryPointsResult.isSuccess) {
                         val entries = entryPointsResult.getOrNull()
                         // Use first entry point's vaddr
                         currentOffset = entries?.firstOrNull()?.vAddr ?: 0L
                     } else {
                         // Fallback to 0 if fails
                         currentOffset = 0L
                     }
                     
                     // Update cursor address in state
                     (_uiState.value as? ProjectUiState.Success)?.let {
                         _uiState.value = it.copy(cursorAddress = currentOffset)
                     }

                     R2PipeManager.pendingAutoSaveProject?.let { pending ->
                         saveProject(
                             name = pending.name,
                             analysisLevel = pending.analysisLevel,
                             copyBinary = false,
                             ownsCurrentBinaryCopy = pending.copyBinary,
                             currentOwnedBinaryPath = if (pending.copyBinary) openFilePath else null
                         )
                     }
                     
                 } else {
                     R2PipeManager.pendingAutoSaveProject = null
                     setErrorState(openResult.exceptionOrNull()?.message ?: "Unknown error")
                 }
             }
         }
    }

    internal fun reconnectCurrentSession(
        previousSession: R2PipeManager.R2Session,
        discardWriteCache: Boolean
    ) {
        if (R2PipeManager.activeSessionPipe !== previousSession.pipe ||
            _reconnectState.value is ReconnectState.Reconnecting) return
        if (previousSession.writeCacheEnabled && !discardWriteCache) return
        if (previousSession.projectPath.isNullOrBlank() && previousSession.customCommand.isNullOrBlank()) {
            _reconnectState.value = ReconnectState.Error(context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_no_target))
            return
        }

        _reconnectState.value = ReconnectState.Reconnecting
        viewModelScope.launch {

            val previousState = _uiState.value as? ProjectUiState.Success
            val previousProjectId = previousSession.currentProjectId
            val previousDirty = previousSession.isDirtyAfterSave
            currentOffset = previousState?.cursorAddress ?: currentOffset

            val reconnectSnapshot = if (
                (previousSession.analysisIndex?.reliable != true || previousProjectId == null) &&
                !previousSession.isFridaSession && previousSession.isConnected.get() &&
                R2PipeManager.activeSessionPipe === previousSession.pipe && !R2PipeManager.esilOwnsActivePipe &&
                previousSession.state.value !is R2PipeManager.State.Executing
            ) {
                runCatching {
                    val snapshotDir = java.io.File(context.cacheDir, "r2-reconnect").apply { mkdirs() }
                    java.io.File(snapshotDir, "session-${System.currentTimeMillis()}.r2").also { file ->
                        val result = savedProjectRepository.saveAnalysisScript(previousSession, file)
                        if (result.isFailure) {
                            file.delete()
                            result.getOrThrow()
                        }
                    }
                }.getOrNull()
            } else {
                null
            }

            val savedProject = previousProjectId?.let { savedProjectRepository.getProjectById(it) }
            if (R2PipeManager.activeSessionPipe !== previousSession.pipe) {
                reconnectSnapshot?.delete()
                _reconnectState.value = ReconnectState.Idle
                return@launch
            }

            val reconnectResult = R2PipeManager.replaceActiveSession(
                context = context,
                filePath = previousSession.projectPath,
                flags = previousSession.launchFlags,
                rawArgs = previousSession.customCommand,
                writeCacheEnabled = previousSession.writeCacheEnabled,
                expectedSession = previousSession,
                discardWriteCache = discardWriteCache
            )

            if (reconnectResult.isFailure) {
                runCatching { reconnectSnapshot?.delete() }
                _reconnectState.value = ReconnectState.Error(
                    reconnectResult.exceptionOrNull()?.message
                        ?: context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_failed)
                )
                return@launch
            }
            val reopenedSession = reconnectResult.getOrThrow()
            reopenedSession.projectMode.value = previousSession.projectMode.value
            val sessionToken = reopenedSession.pipe
            if (sessionToken !== R2PipeManager.activeSessionPipe) {
                reconnectSnapshot?.delete()
                _reconnectState.value = ReconnectState.Idle
                return@launch
            }
            // The drawer ID stays unchanged on reconnect; immediately retire the old layout.
            (_uiState.value as? ProjectUiState.Success)?.let { _uiState.value = it.copy(disasmLayout = null) }
            sectionSyncJob?.cancel()
            _sectionsSyncing.value = false
            functionsSyncJob?.cancel()
            functionsSyncJob = null
            _functionsSyncing.value = false
            observedSessionToken = sessionToken

            var reconnectMessage = context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_success_reopened)
            var restoredProjectId: String? = null
            var restoredDirty = false
            var legacyRestoredProject: SavedProject? = null

            val liveRestoreResult = reconnectSnapshot?.let { file ->
                R2PipeManager.replayProjectScript(reopenedSession, file)
            }

            when {
                liveRestoreResult?.isSuccess == true -> {
                    restoredProjectId = previousProjectId
                    restoredDirty = previousDirty
                    reconnectMessage = context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_success_restored)
                }
                savedProject != null -> {
                    val savedRestoreResult = savedProjectRepository.prepareReplayScript(savedProject.id).mapCatching { prepared ->
                        try {
                            savedProjectRepository.restore(reopenedSession, prepared).getOrThrow()
                            prepared.prepared.report to prepared.project
                        } finally { prepared.prepared.cleanup() }
                    }
                    if (savedRestoreResult.isSuccess) {
                        val (report, project) = savedRestoreResult.getOrThrow()
                        restoredProjectId = savedProject.id
                        restoredDirty = reopenedSession.isDirtyAfterSave
                        if (report.filteredLegacyPatches) legacyRestoredProject = project
                        reconnectMessage = context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_success_saved_project)
                    } else {
                        reconnectMessage = context.getString(
                            top.wsdx233.r2droid.R.string.proj_reconnect_success_restore_warning,
                            savedRestoreResult.exceptionOrNull()?.message
                                ?: context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_restore_unknown_error)
                        )
                    }
                }
                previousProjectId != null -> {
                    reconnectMessage = context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_missing_saved_project)
                }
                liveRestoreResult?.isFailure == true -> {
                    reconnectMessage = context.getString(
                        top.wsdx233.r2droid.R.string.proj_reconnect_success_restore_warning,
                        liveRestoreResult.exceptionOrNull()?.message
                            ?: context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_restore_unknown_error)
                    )
                }
            }

            runCatching { reconnectSnapshot?.delete() }
            if (sessionToken !== R2PipeManager.activeSessionPipe) {
                _reconnectState.value = ReconnectState.Idle
                return@launch
            }

            reopenedSession.currentProjectId = restoredProjectId
            reopenedSession.isDirtyAfterSave = restoredDirty
            reopenedSession.progressiveAnalysis.enabled = previousSession.progressiveAnalysis.enabled

            if (reopenedSession.isFridaSession) {
                showFridaSession(currentOffset)
            } else {
                val overviewResult = repository.getOverview()
                if (sessionToken !== R2PipeManager.activeSessionPipe) {
                    _reconnectState.value = ReconnectState.Idle
                    return@launch
                }
                if (overviewResult.isFailure) {
                    val message = overviewResult.exceptionOrNull()?.message
                        ?: context.getString(top.wsdx233.r2droid.R.string.proj_reconnect_failed)
                    _uiState.value = ProjectUiState.Error(message)
                    _reconnectState.value = ReconnectState.Error(message)
                    return@launch
                }

                _uiState.value = ProjectUiState.Success(
                    binInfo = overviewResult.getOrNull(),
                    cursorAddress = currentOffset,
                    sessionToken = sessionToken
                )

                observeAnalysis(reopenedSession)
                loadSections()
                if (previousState?.symbols != null) loadSymbols(forceRefresh = true)
                if (previousState?.exports != null) loadExports(forceRefresh = true)
                if (previousState?.imports != null) loadImports(forceRefresh = true)
                if (previousState?.relocations != null) loadRelocations(forceRefresh = true)
                if (previousState?.strings != null) loadStrings(forceRefresh = true)
                if (previousState?.functions != null) loadFunctions(forceRefresh = true)
                if (previousState?.graphData != null) loadGraph(previousState.graphType)
            }

            _globalDataInvalidated.value = System.currentTimeMillis()
            if (previousState?.decompilation != null) {
                loadDecompilation()
            }
            requestScrollToSelection()

            legacyRestoredProject?.let { project ->
                reconnectMessage = "$reconnectMessage\n${context.getString(top.wsdx233.r2droid.R.string.project_legacy_restore_patches_skipped)}"
                _legacyRestoreNotice.value = LegacyRestoreNotice(
                    projectId = project.id,
                    projectName = project.name,
                    sessionToken = sessionToken
                )
            }
            if (previousSession.writeCacheEnabled) {
                reconnectMessage = "$reconnectMessage\n${context.getString(top.wsdx233.r2droid.R.string.write_cache_reconnect_not_restored)}"
            }
            refreshLegacyScriptAvailability(restoredProjectId)
            _reconnectState.value = ReconnectState.Success(reconnectMessage)
        }
    }

    override fun onCleared() {
        super.onCleared()
        clearLogs()
        observedSessionToken?.let(R2PipeManager::closeOwnedNonCacheSession)
    }

    private fun loadOverview() {
        val sessionToken = R2PipeManager.activeSessionPipe ?: return
        val selection = R2PipeManager.sessionId
        if (sessionToken !== observedSessionToken) {
            observedSessionToken = sessionToken
            resetSessionTransientState(sessionToken)
        } else {
            _disasmStructureOverlay.value = AddressStructureOverlay.Empty
        }
        viewModelScope.launch {
            loadOverviewSuspend(sessionToken, selection)
        }
    }

    private suspend fun loadOverviewSuspend(
        sessionToken: R2PipeSession? = R2PipeManager.activeSessionPipe,
        selection: Int = R2PipeManager.sessionId
    ): Boolean {
        val activeToken = sessionToken ?: return false
        if (activeToken !== observedSessionToken) {
            observedSessionToken = activeToken
            resetSessionTransientState(activeToken)
        } else {
            _disasmStructureOverlay.value = AddressStructureOverlay.Empty
        }
        val indexed = R2PipeManager.activeSession()?.analysisIndex != null
        val binInfoResult = repository.getOverview(quick = indexed)
        if (activeToken !== R2PipeManager.activeSessionPipe || selection != R2PipeManager.sessionId) return false
        if (binInfoResult.isFailure) {
            setErrorState("Failed to load binary info: ${binInfoResult.exceptionOrNull()?.message}")
            return false
        }

        _uiState.value = ProjectUiState.Success(
            binInfo = binInfoResult.getOrNull(),
            cursorAddress = currentOffset,
            sessionToken = activeToken
        )

        R2PipeManager.activeSession()?.let { observeAnalysis(it) }
        if (indexed) {
            // Don't put whole-file entropy, hashes or header formatting on the first-frame path.
            loadFunctions()
            overviewDetailsJob?.cancel()
            overviewDetailsJob = viewModelScope.launch(Dispatchers.IO) {
                delay(450)
                if (activeToken !== R2PipeManager.activeSessionPipe || selection != R2PipeManager.sessionId) return@launch
                val details = repository.getOverview().getOrNull() ?: return@launch
                withContext(Dispatchers.Main) {
                    if (selection == R2PipeManager.sessionId) updateSessionState(activeToken) { it.copy(binInfo = details) }
                }
            }
        }
        // Populate Room and capture the initial Disassembly overview from the same stream.
        loadSections()
        return true
    }

    fun loadSections(forceRefresh: Boolean = false) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession() ?: return
        if (session.pipe !== current.sessionToken) return
        if (!forceRefresh && (current.sections != null || current.sectionsSyncFailed)) return
        if (sectionSyncSession === session.pipe && sectionSyncJob?.isActive == true) return
        sectionSyncJob?.cancel()
        sectionSyncSession = session.pipe

        val bin = current.binInfo
        sectionSyncJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            _sectionsSyncing.value = true
            updateSessionState(session.pipe) { it.copy(sectionsSyncFailed = false) }
            try {
                // Don't cache a failed section sync in the session's one-shot layout capture.
                val cached = session.cachedSections?.takeUnless { forceRefresh }
                val synced = binInfoRepository.syncSectionsToDb(
                    session, captureSnapshot = cached == null, forceRefresh = forceRefresh
                ).getOrThrow()
                val sections = cached ?: synced.also { session.cachedSections = it }
                if (session.pipe !== R2PipeManager.activeSessionPipe) return@launch
                if (!session.isFridaSession) {
                    val (capture) = session.disasmLayout.acquire(session.jobScope) {
                        val virtual = DisasmAddressLayout.parseIoVa(
                            R2PipeManager.execute(session, "e io.va", markDirty = false).getOrNull()
                        )
                        val isElf = bin?.binType.equals("elf", ignoreCase = true) ||
                            bin?.binaryClass?.startsWith("ELF", ignoreCase = true) == true
                        val ioMaps = if (virtual == true) {
                            R2PipeManager.execute(session, "omj", markDirty = false).getOrNull()
                        } else null
                        val localFile = resolveLocalFile(session.projectPath, bin)
                        val baseLayout = DisasmAddressLayout.forFile(
                            sections, virtual, localFile?.length() ?: fileLength(session.projectPath, bin),
                            isElf, ioMapsJson = ioMaps
                        )
                        val byteProfile = withContext(Dispatchers.IO) {
                            BinaryByteSampler.sampleForLayout(
                                file = localFile,
                                sections = sections,
                                virtualAddressing = virtual,
                                startAddress = baseLayout.startAddress,
                                endAddress = baseLayout.endAddress,
                                isElf = isElf
                            ) ?: BinaryByteProfile.Empty
                        }
                        baseLayout.withByteProfile(byteProfile)
                    }
                    val layout = capture.await()
                    updateSessionState(session.pipe) { it.copy(disasmLayout = layout) }
                    refreshDisasmStructureOverlay()
                    if ((_uiState.value as? ProjectUiState.Success)?.functions == null) {
                        autoFunctionsJob?.cancel()
                        autoFunctionsJob = viewModelScope.launch {
                            kotlinx.coroutines.delay(350)
                            if (session.pipe === R2PipeManager.activeSessionPipe) loadFunctions()
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                updateSessionState(session.pipe) { it.copy(sections = sections) }
                startAutoAnalysis(session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ProjectViewModel", "Failed to sync sections", e)
                updateSessionState(session.pipe) { it.copy(sectionsSyncFailed = true) }
            } finally {
                if (sectionSyncJob === coroutineContext[Job] && session.pipe === R2PipeManager.activeSessionPipe) {
                    _sectionsSyncing.value = false
                }
            }
        }
        sectionSyncJob?.start()
    }

    private inline fun updateSessionState(token: R2PipeSession, transform: (ProjectUiState.Success) -> ProjectUiState.Success) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        if (token === current.sessionToken && token === R2PipeManager.activeSessionPipe) _uiState.value = transform(current)
    }

    private fun showFridaSession(cursor: Long) {
        val session = R2PipeManager.activeSession() ?: return
        val token = session.pipe
        observedSessionToken = token
        _disasmStructureOverlay.value = AddressStructureOverlay.Empty
        _uiState.value = ProjectUiState.Success(cursorAddress = cursor, sessionToken = token)
        val (capture) = session.disasmLayout.acquire(session.jobScope) {
            val mappings = R2FridaRepository().getMappingsForSession(session).getOrDefault(emptyList())
            DisasmAddressLayout.forFrida(mappings, fileLength(session.projectPath, null))
        }
        viewModelScope.launch {
            val layout = capture.await()
            updateSessionState(token) { it.copy(disasmLayout = layout) }
        }
    }

    private fun resolveLocalFile(path: String?, bin: BinInfo?): File? = runCatching {
        sequenceOf(bin?.file, path).filterNotNull().filter { it.isNotBlank() }
            .map(::File).firstOrNull { it.isFile }
    }.getOrNull()

    private fun fileLength(path: String?, bin: BinInfo?): Long? {
        val file = resolveLocalFile(path, bin)?.length()
        return file ?: bin?.size?.takeIf { it in 1 until Long.MAX_VALUE }
    }

    fun loadSymbols(forceRefresh: Boolean = false) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession() ?: return
        if (session.pipe !== current.sessionToken) return
        if (!forceRefresh && current.symbols != null) return

        symbolsSyncJob?.cancel()
        symbolsSyncJob = viewModelScope.launch {
            _symbolsSyncing.value = true
            try {
                val res = binInfoRepository.syncSymbolsToDb(session, forceRefresh)
                if (res.isSuccess) {
                    updateSessionState(session.pipe) { it.copy(symbols = emptyList()) }
                }
            } finally {
                if (session.pipe === R2PipeManager.activeSessionPipe) _symbolsSyncing.value = false
            }
        }
    }

    fun loadExports(forceRefresh: Boolean = false) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession() ?: return
        if (session.pipe !== current.sessionToken) return
        if (!forceRefresh && current.exports != null) return

        exportsLoadJob?.cancel()
        exportsLoadJob = viewModelScope.launch {
            _exportsLoading.value = true
            try {
                val result = binInfoRepository.getExports(session, forceRefresh)
                updateSessionState(session.pipe) {
                    it.copy(exports = result.getOrElse { err ->
                        Log.e("ProjectViewModel", "Failed to load exports", err)
                        emptyList()
                    })
                }
            } finally {
                if (session.pipe === R2PipeManager.activeSessionPipe) _exportsLoading.value = false
            }
        }
    }

    fun loadImports(forceRefresh: Boolean = false) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession() ?: return
        if (session.pipe !== current.sessionToken) return
        if (!forceRefresh && current.imports != null) return

        importsSyncJob?.cancel()
        importsSyncJob = viewModelScope.launch {
            _importsSyncing.value = true
            try {
                val res = binInfoRepository.syncImportsToDb(session, forceRefresh)
                if (res.isSuccess) {
                    updateSessionState(session.pipe) { it.copy(imports = emptyList()) }
                }
            } finally {
                if (session.pipe === R2PipeManager.activeSessionPipe) _importsSyncing.value = false
            }
        }
    }

    fun loadRelocations(forceRefresh: Boolean = false) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession() ?: return
        if (session.pipe !== current.sessionToken) return
        if (!forceRefresh && current.relocations != null) return

        relocationsSyncJob?.cancel()
        relocationsSyncJob = viewModelScope.launch {
            _relocationsSyncing.value = true
            try {
                val res = binInfoRepository.syncRelocationsToDb(session, forceRefresh)
                if (res.isSuccess) {
                    updateSessionState(session.pipe) { it.copy(relocations = emptyList()) }
                }
            } finally {
                if (session.pipe === R2PipeManager.activeSessionPipe) _relocationsSyncing.value = false
            }
        }
    }

    fun loadStrings(forceRefresh: Boolean = false) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession() ?: return
        if (session.pipe !== current.sessionToken) return
        if (!forceRefresh && current.strings != null) return

        stringsSyncJob?.cancel()
        stringsSyncJob = viewModelScope.launch {
            _stringsSyncing.value = true
            try {
                val res = binInfoRepository.syncStringsToDb(useFullRange = _stringsUseFullRange.value, session = session, forceRefresh = forceRefresh)
                if (res.isSuccess) {
                    updateSessionState(session.pipe) { it.copy(strings = emptyList()) }
                    refreshDisasmStructureOverlay()
                }
            } finally {
                if (session.pipe === R2PipeManager.activeSessionPipe) _stringsSyncing.value = false
            }
        }
    }

    private fun observeAnalysis(session: R2PipeManager.R2Session) {
        analysisChangesJob?.cancel()
        candidatesJob?.cancel()
        candidatesJob = null
        functionIndex.value = session.analysisIndex?.takeIf { it.directPages }
        replayJob?.cancel()
        if (session.replay?.active == true) {
            replayJob = viewModelScope.launch(Dispatchers.IO) {
                session.progressiveAnalysis.restorePending(
                    available = { session.pipe === R2PipeManager.activeSessionPipe && session.isConnected.get() && !R2PipeManager.esilOwnsActivePipe },
                    throttled = ::powerLimited
                )
            }
        }
        val analysis = session.progressiveAnalysis
        if (!analysis.enabled) return
        analysisChangesJob = viewModelScope.launch {
            var lastOverlay = 0L
            analysis.functionChanges.collect { revision ->
                if (revision == 0L || session.pipe !== R2PipeManager.activeSessionPipe) return@collect
                delay(350)
                if (session.pipe !== R2PipeManager.activeSessionPipe ||
                    analysis.status.value == ProgressiveAnalysis.Status.Running) return@collect
                val delta = analysis.drainChanges()
                if (delta.isEmpty()) return@collect
                try {
                    binInfoRepository.insertFunctions(session, delta, candidates = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("ProjectViewModel", "Failed to update function list", e)
                    updateSessionState(session.pipe) { it.copy(functionsSyncFailed = true) }
                    return@collect
                }
                if (session.pipe !== R2PipeManager.activeSessionPipe) return@collect
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastOverlay > 3000) {
                    lastOverlay = now
                    refreshDisasmStructureOverlay()
                }
            }
        }
    }

    fun runFullAnalysis() {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession()?.takeIf { it.pipe === current.sessionToken } ?: return
        val target = R2PipeManager.captureActiveTarget(session.pipe) ?: return
        viewModelScope.launch {
            try {
                session.progressiveAnalysis.runFull(onFinished = {
                    if (session.pipe === R2PipeManager.activeSessionPipe &&
                        (_uiState.value as? ProjectUiState.Success)?.sessionToken === session.pipe) {
                        loadFunctions(forceRefresh = true)
                        _globalDataInvalidated.value = System.currentTimeMillis()
                        invalidateDecompilationAndGraph()
                    }
                }) {
                    candidatesJob?.cancel()
                    candidatesJob = null
                    R2PipeManager.analysisTransaction(session) { session.replay?.finish(it) }.getOrThrow()
                    target.checkedTransaction("aaa", markDirty = true) { it("aaa") }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ProjectViewModel", "Full analysis failed", e)
            }
        }
    }

    private val power by lazy { context.getSystemService(android.os.PowerManager::class.java) }
    private fun powerLimited() = power?.isPowerSaveMode == true || (android.os.Build.VERSION.SDK_INT >= 29 &&
        (power?.currentThermalStatus ?: 0) >= android.os.PowerManager.THERMAL_STATUS_MODERATE)

    private fun startAutoAnalysis(session: R2PipeManager.R2Session) {
        val currentState = _uiState.value as? ProjectUiState.Success ?: return
        if (session.pipe !== currentState.sessionToken || session.pipe !== R2PipeManager.activeSessionPipe) return
        val sections = currentState.sections ?: return
        if (currentState.functions == null || currentState.sectionsSyncFailed || currentState.functionsSyncFailed) return
        val analysis = session.progressiveAnalysis
        if (analysis.status.value == ProgressiveAnalysis.Status.Running) return
        val needsAnalysis = analysis.enabled && analysis.status.value != ProgressiveAnalysis.Status.Complete
        if (!needsAnalysis && session.replay?.active != true) return
        val info = currentState.binInfo
        if (candidatesJob?.isActive == true) return
        candidatesJob = viewModelScope.launch(Dispatchers.IO) {
            fun current() = session.pipe === R2PipeManager.activeSessionPipe && session.isConnected.get()
            while (current()) {
                if (R2PipeManager.esilOwnsActivePipe) {
                    delay(400)
                    continue
                }
                session.progressiveAnalysis.work(
                    sections, available = { current() && !R2PipeManager.esilOwnsActivePipe },
                    throttled = ::powerLimited,
                    discover = { virtual, insert -> binInfoRepository.discoverFunctions(session, info, virtual, context.cacheDir, insert) },
                    insert = { binInfoRepository.insertFunctions(session, it, candidates = true) }
                )
                if (!R2PipeManager.esilOwnsActivePipe) break
            }
            if (current()) withContext(Dispatchers.Main) { refreshDisasmStructureOverlay() }
        }
    }

    fun loadFunctions(forceRefresh: Boolean = false) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val session = R2PipeManager.activeSession() ?: return
        if (session.pipe !== current.sessionToken) return
        if (!forceRefresh && (current.functions != null || current.functionsSyncFailed || functionsSyncJob?.isActive == true)) return
        val preserve = current.functions != null && session.progressiveAnalysis.enabled &&
            session.progressiveAnalysis.status.value != ProgressiveAnalysis.Status.Complete

        functionsSyncJob?.cancel()
        functionsSyncJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            _functionsSyncing.value = true
            updateSessionState(session.pipe) { it.copy(functionsSyncFailed = false) }
            try {
                binInfoRepository.syncFunctionsToDb(session, preserveCandidates = preserve, forceRefresh = forceRefresh).getOrThrow()
                if (session.pipe !== R2PipeManager.activeSessionPipe) return@launch
                functionIndex.value = session.analysisIndex?.takeIf { it.directPages }
                updateSessionState(session.pipe) { it.copy(functions = emptyList()) }
                refreshDisasmStructureOverlay()
                startAutoAnalysis(session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ProjectViewModel", "Failed to sync functions", e)
                updateSessionState(session.pipe) { it.copy(functionsSyncFailed = true) }
            } finally {
                if (functionsSyncJob === coroutineContext[Job] && session.pipe === R2PipeManager.activeSessionPipe) {
                    _functionsSyncing.value = false
                }
            }
        }
        functionsSyncJob?.start()
    }

    // === Xrefs ===
    // Uses XrefsData from top.wsdx233.r2droid.core.data.model.XrefsData
    data class XrefsState(
        val visible: Boolean = false,
        val data: XrefsData = XrefsData(),
        val isLoading: Boolean = false,
        val targetAddress: Long = 0L  // The address being analyzed
    )
    
    private val _xrefsState = MutableStateFlow(XrefsState())
    val xrefsState: StateFlow<XrefsState> = _xrefsState.asStateFlow()
    
    fun fetchXrefs(addr: Long) {
        // Show loading
        _xrefsState.value = _xrefsState.value.copy(
            visible = true, 
            isLoading = true, 
            data = XrefsData(),
            targetAddress = addr
        )
        
        viewModelScope.launch {
            val session = R2PipeManager.activeSession() ?: return@launch
            session.progressiveAnalysis.prioritize(addr)
            if (session.pipe !== R2PipeManager.activeSessionPipe) return@launch
            val result = repository.getXrefs(addr)
            if (session.pipe !== R2PipeManager.activeSessionPipe || _xrefsState.value.targetAddress != addr) return@launch
            val xrefsData = result.getOrElse { XrefsData() }
            _xrefsState.value = _xrefsState.value.copy(isLoading = false, data = xrefsData)
        }
    }
    
    fun dismissXrefs() {
        _xrefsState.value = _xrefsState.value.copy(visible = false)
    }

    /**
     * Update cursor position and save previous address to history.
     * This is called when user clicks on a byte/instruction.
     */
    fun updateCursor(addr: Long) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val target = R2PipeManager.captureActiveTarget(current.sessionToken) ?: return
        
        // Save current address to history before updating (only if significantly different)
        // We add to history when the address change is significant (not just scrolling)
        if (kotlin.math.abs(addr - currentOffset) > 16) {
            pushAddressToHistory(currentOffset)
        }
        
        // Update state immediately for UI highlight
        currentOffset = addr
        
        _uiState.value = current.copy(cursorAddress = addr)
        
        viewModelScope.launch {
            target.execute("s 0x${addr.toULong().toString(16)}", markDirty = false)
        }
    }

    /**
     * Jump to a specific address - updates cursor and reloads views.
     * Saves current address to history for back navigation.
     */
    fun jumpToAddress(addr: Long) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        
        // Save current address to history before jumping
        pushAddressToHistory(currentOffset)
        
        jumpToAddressInternal(addr)
    }
    
    /**
     * Internal jump implementation without adding to history.
     * Used by both jumpToAddress and navigateBack.
     */
    private fun jumpToAddressInternal(addr: Long) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val target = R2PipeManager.captureActiveTarget(current.sessionToken) ?: return
        currentOffset = addr
        val analysis = R2PipeManager.activeSession()?.progressiveAnalysis
        analysis?.prioritize(addr)

        viewModelScope.launch {
            analysis?.restoreAddress(addr)
            // A signed negative decimal would be a relative seek, not a high virtual address.
            target.execute("s 0x${addr.toULong().toString(16)}", markDirty = false)
            if (!target.isCurrent()) return@launch
            val latest = _uiState.value as? ProjectUiState.Success ?: return@launch
            if (latest.sessionToken !== current.sessionToken) return@launch
            // Updating cursorAddress triggers LaunchedEffect(state.cursorAddress) on Tab 2/3,
            // so don't fire a duplicate decompilation request here.
            val sameAddress = latest.cursorAddress == addr
            _uiState.value = latest.copy(
                decompilation = if (currentDetailTab == 2) null else latest.decompilation,
                decompilationError = if (currentDetailTab == 2) null else latest.decompilationError,
                decompilationLoading = if (currentDetailTab == 2) true else latest.decompilationLoading,
                cursorAddress = addr
            )
            if (currentDetailTab == 2 && sameAddress) {
                loadDecompilation()
            }
        }
    }

    /**
     * Jump to address from the decompiler view.
     * Delegates to jumpToAddress which handles decompilation reload when on tab 2.
     */
    fun jumpAndDecompile(addr: Long) {
        jumpToAddress(addr)
    }

    fun jumpToGraphNode(node: GraphNode) {
        val current = _uiState.value as? ProjectUiState.Success ?: return

        if (current.graphType == GraphType.FunctionFlow && node.address != 0L) {
            jumpToAddress(node.address)
            return
        }

        viewModelScope.launch {
            val resolvedAddress = resolveGraphNodeAddress(node, current.graphType)
            if (resolvedAddress != 0L) {
                jumpToAddress(resolvedAddress)
            }
        }
    }

    private suspend fun resolveGraphNodeAddress(node: GraphNode, graphType: GraphType): Long {
        val candidates = linkedSetOf<String>()
        node.title.trim().takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
        node.body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { candidates.add(it) }

        val safeCandidates = candidates.filter(top.wsdx233.r2droid.util.R2Sanitizer::isSafeIdentifier)

        if (graphType != GraphType.FunctionFlow) {
            for (candidate in safeCandidates) {
                val resolved = repository.resolveExpression("[$candidate]").getOrNull() ?: 0L
                if (resolved != 0L) return resolved
            }
        }

        if (node.address != 0L) return node.address

        extractAddressFromText(node.title)?.let { return it }
        extractAddressFromText(node.body)?.let { return it }

        for (candidate in safeCandidates) {
            val resolved = repository.resolveFunctionAddress(candidate)
            if (resolved != 0L) return resolved
        }

        return 0L
    }

    private fun extractAddressFromText(text: String): Long? {
        val match = Regex("0x([0-9a-fA-F]+)").find(text) ?: return null
        return match.groupValues.getOrNull(1)?.toULongOrNull(16)?.toLong()
    }

    fun loadGraph(graphType: GraphType) {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val token = current.sessionToken

        graphJob?.cancel()
        graphJob = viewModelScope.launch {
            updateSessionState(token) { it.copy(graphLoading = true, graphType = graphType, graphData = null) }

            val address = currentOffset
            val session = R2PipeManager.activeSession()?.takeIf { it.pipe === token } ?: return@launch
            if (graphType != GraphType.GlobalCallGraph) session.progressiveAnalysis.ensureFunction(address)
            if (graphType == GraphType.GlobalCallGraph && session.replay?.active == true) {
                R2PipeManager.analysisTransaction(session) { session.replay?.finish(it) }
            }
            if (token !== R2PipeManager.activeSessionPipe) return@launch
            val funcStart = repository.getFunctionStart(address).getOrDefault(address)
            if (token !== R2PipeManager.activeSessionPipe) return@launch
            val result = when (graphType) {
                GraphType.FunctionFlow -> repository.getFunctionGraph(funcStart)
                GraphType.XrefGraph -> repository.getXrefGraph(funcStart)
                GraphType.CallGraph -> repository.getCallGraph(funcStart)
                GraphType.GlobalCallGraph -> repository.getGlobalCallGraph()
                GraphType.DataRefGraph -> repository.getDataRefGraph(funcStart)
            }

            updateSessionState(token) {
                it.copy(
                    graphData = result.getOrNull(),
                    graphLoading = false
                )
            }
        }
    }

    fun switchDecompiler(decompilerType: String) {
        _currentDecompiler.value = decompilerType
        // Clear current decompilation to force reload
        val current = _uiState.value as? ProjectUiState.Success ?: return
        _uiState.value = current.copy(decompilation = null, decompilationError = null, decompilationLoading = true)
        loadDecompilation()
    }

    fun loadDecompilation() {
        val current = _uiState.value as? ProjectUiState.Success ?: return
        val token = current.sessionToken

        decompilationJob?.cancel()
        decompilationJob = viewModelScope.launch {
            updateSessionState(token) { it.copy(decompilationLoading = true, decompilationError = null) }
            val address = currentOffset
            val session = R2PipeManager.activeSession()?.takeIf { it.pipe === token } ?: return@launch
            session.progressiveAnalysis.ensureFunction(address)
            if (token !== R2PipeManager.activeSessionPipe) return@launch
            val funcStart = repository.getFunctionStart(address).getOrDefault(address)
            if (token !== R2PipeManager.activeSessionPipe) return@launch
            val result = repository.getDecompilation(funcStart, _currentDecompiler.value)

            updateSessionState(token) { state ->
                if (result.isSuccess) {
                    state.copy(
                        decompilation = result.getOrNull(),
                        decompilationLoading = false,
                        decompilationError = null
                    )
                } else {
                    state.copy(
                        decompilation = null,
                        decompilationLoading = false,
                        decompilationError = result.exceptionOrNull()?.message ?: "Decompilation failed"
                    )
                }
            }
        }
    }

    fun loadAllData() {
        // Deprecated or fallback to loading overview
        loadOverview()
    }

    fun retryLoadAll() {
        val active = R2PipeManager.activeSession()
        if (active != null && active.isConnected.get() && active.pipe.isRunning()) {
            if (active.isFridaSession) {
                showFridaSession(currentOffset)
            } else {
                loadOverview()
            }
            return
        }
        if (active != null) {
            reconnectCurrentSession(active, discardWriteCache = active.writeCacheEnabled)
            return
        }
        when (val attempt = lastLaunchAttempt) {
            is LastLaunchAttempt.Analysis -> {
                _uiState.value = ProjectUiState.Configuring(attempt.filePath)
                startAnalysisSession(
                    analysisCmd = attempt.analysisCmd,
                    writable = attempt.writable,
                    startupFlags = attempt.startupFlags,
                    saveAsProject = attempt.saveAsProject,
                    projectName = attempt.projectName,
                    copyBinary = attempt.copyBinary,
                    writeCacheEnabled = attempt.writeCacheEnabled,
                    mode = attempt.mode
                )
            }
            is LastLaunchAttempt.Restore -> {
                R2PipeManager.pendingFilePath = attempt.filePath
                R2PipeManager.pendingProjectRestore = attempt.restore
                startRestoreSession()
            }
            is LastLaunchAttempt.CustomCommand -> {
                R2PipeManager.pendingCustomCommand = attempt.rawArgs
                startCustomCommandSession()
            }
            null -> {
                loadOverview()
            }
        }
    }
    
    // Generic command execution
    fun executeCommand(cmd: String, callback: (String) -> Unit) {
        viewModelScope.launch {
            val result = R2PipeManager.execute(cmd)
            val output = result.getOrDefault("")

            callback(output)

            // If command might modify data, reload
            if (cmd.startsWith("w") || cmd.startsWith("p")) {
                _globalDataInvalidated.value = System.currentTimeMillis()
            }
        }
    }

    /**
     * Resolve an expression (function name, symbol, or expression) to an address.
     */
    suspend fun resolveExpression(expression: String): Result<Long> {
        return repository.resolveExpression(expression)
    }
    
    // === Project Saving ===
    
    /**
     * Initialize the saved project repository with context.
     * Deprecated: Repository is now injected.
     */
    fun initializeSavedProjectRepository(context: Context) {
        // No-op
    }
    
    /**
     * Check if current session is from a restored project.
     */
    fun getCurrentProjectId(): String? = R2PipeManager.currentProjectId

    suspend fun getAllSavedProjects(): List<SavedProject> {
        return savedProjectRepository.getAllProjects()
    }
    
    /**
     * Save current analysis as a new project.
     * 
     * @param name Display name for the project
     * @param analysisLevel The analysis level used
     */
    fun saveProject(
        name: String,
        analysisLevel: String = "",
        copyBinary: Boolean = false,
        ownsCurrentBinaryCopy: Boolean = false,
        currentOwnedBinaryPath: String? = null,
        expectedSession: R2PipeManager.R2Session? = null,
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        val repo = savedProjectRepository
        val session = R2PipeManager.activeSession()?.takeIf {
            expectedSession == null || it.pipe === expectedSession.pipe
        } ?: run {
            onFinished?.invoke(false)
            return
        }
        
        viewModelScope.launch {
            _saveProjectState.value = SaveProjectState.Saving
            
            val result = repo.saveCurrentProject(
                session = session,
                name = name,
                analysisLevel = analysisLevel,
                copyBinary = copyBinary,
                ownsCurrentBinaryCopy = ownsCurrentBinaryCopy,
                currentOwnedBinaryPath = currentOwnedBinaryPath
            )
            if (R2PipeManager.activeSessionPipe !== session.pipe) {
                onFinished?.invoke(false)
                return@launch
            }

            R2PipeManager.pendingAutoSaveProject = null
            val saved = result.getOrNull()
            if (saved != null) {
                if (saved.attachedToSession) functionIndex.value = session.analysisIndex
                val message = when {
                    !saved.attachedToSession && saved.writeCacheEnabled -> top.wsdx233.r2droid.R.string.project_save_separate_cached_success
                    !saved.attachedToSession -> top.wsdx233.r2droid.R.string.project_save_separate_success
                    saved.writeCacheEnabled -> top.wsdx233.r2droid.R.string.project_save_cached_success
                    else -> top.wsdx233.r2droid.R.string.project_save_success
                }
                _saveProjectState.value = SaveProjectState.Success(context.getString(message))
            } else {
                _saveProjectState.value = SaveProjectState.Error(
                    result.exceptionOrNull()?.message ?: context.getString(top.wsdx233.r2droid.R.string.project_save_error)
                )
            }
            onFinished?.invoke(saved != null)
        }
    }
    
    internal fun changeProjectMode(session: R2PipeManager.R2Session, mode: ProjectMode) {
        if (session.pipe !== R2PipeManager.activeSessionPipe || !session.supportsProjectDatabase ||
            mode == session.projectMode.value || _saveProjectState.value is SaveProjectState.Saving ||
            _reconnectState.value is ReconnectState.Reconnecting) return
        val id = session.currentProjectId
        if (id == null) session.projectMode.value = mode
        else updateProject(id, expectedSession = session, newMode = mode)
    }

    /**
     * Update an existing saved project with current analysis.
     * 
     * @param projectId The ID of the project to update
     */
    fun updateProject(
        projectId: String,
        expectedSession: R2PipeManager.R2Session? = null,
        newMode: ProjectMode? = null,
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        val repo = savedProjectRepository
        val session = R2PipeManager.activeSession()?.takeIf {
            expectedSession == null || it.pipe === expectedSession.pipe
        } ?: run {
            onFinished?.invoke(false)
            return
        }
        
        viewModelScope.launch {
            _saveProjectState.value = SaveProjectState.Saving
            
            val result = repo.updateProject(session, projectId, newMode)
            if (R2PipeManager.activeSessionPipe !== session.pipe) {
                onFinished?.invoke(false)
                return@launch
            }

            if (result.isSuccess) {
                val wasIndexed = functionIndex.value != null
                functionIndex.value = session.analysisIndex?.takeIf { it.directPages }
                if (wasIndexed && functionIndex.value == null) loadFunctions(forceRefresh = true)
                refreshLegacyScriptAvailability(projectId)
                val message = if (session.writeCacheEnabled) {
                    top.wsdx233.r2droid.R.string.project_save_cached_success
                } else {
                    top.wsdx233.r2droid.R.string.project_update_success
                }
                _saveProjectState.value = SaveProjectState.Success(context.getString(message))
            } else {
                _saveProjectState.value = SaveProjectState.Error(
                    result.exceptionOrNull()?.message ?: context.getString(top.wsdx233.r2droid.R.string.project_save_error)
                )
            }
            onFinished?.invoke(result.isSuccess)
        }
    }
    
    /**
     * Reset save state (call after showing success/error message)
     */
    fun resetSaveState() {
        _saveProjectState.value = SaveProjectState.Idle
    }

    fun resetReconnectState() {
        _reconnectState.value = ReconnectState.Idle
    }

    fun resetExportBinaryState() {
        _exportBinaryState.value = ExportBinaryState.Idle
    }

    fun resetExportLegacyScriptState() {
        _exportLegacyScriptState.value = ExportBinaryState.Idle
    }

    fun dismissLegacyRestoreNotice() {
        _legacyRestoreNotice.value = null
    }

    fun refreshLegacyScriptAvailability(projectId: String? = R2PipeManager.currentProjectId) {
        val targetId = projectId
        if (targetId.isNullOrBlank()) {
            _hasLegacyScript.value = false
            return
        }
        val expectedPipe = R2PipeManager.activeSessionPipe
        viewModelScope.launch {
            val available = savedProjectRepository.hasOriginalLegacyScript(targetId)
            if (R2PipeManager.activeSessionPipe === expectedPipe && R2PipeManager.currentProjectId == targetId) {
                _hasLegacyScript.value = available
            }
        }
    }

    fun exportLegacyProjectScript(uri: android.net.Uri, projectId: String? = R2PipeManager.currentProjectId) {
        val targetId = projectId ?: R2PipeManager.currentProjectId
        if (targetId.isNullOrBlank()) {
            _exportLegacyScriptState.value = ExportBinaryState.Error(
                context.getString(top.wsdx233.r2droid.R.string.project_legacy_export_unavailable)
            )
            return
        }

        viewModelScope.launch {
            _exportLegacyScriptState.value = ExportBinaryState.Exporting
            val result = savedProjectRepository.exportOriginalLegacyScript(targetId) {
                context.contentResolver.openOutputStream(uri, "wt")
                    ?: context.contentResolver.openOutputStream(uri)
            }
            _exportLegacyScriptState.value = if (result.isSuccess) {
                ExportBinaryState.Success(
                    context.getString(top.wsdx233.r2droid.R.string.project_legacy_export_success)
                )
            } else {
                ExportBinaryState.Error(
                    result.exceptionOrNull()?.message
                        ?: context.getString(top.wsdx233.r2droid.R.string.project_legacy_export_error)
                )
            }
        }
    }

    fun exportBinaryCopy(uri: android.net.Uri) {
        val sourcePath = R2PipeManager.currentFilePath
        if (sourcePath.isNullOrBlank()) {
            _exportBinaryState.value = ExportBinaryState.Error(
                context.getString(top.wsdx233.r2droid.R.string.proj_export_binary_no_file)
            )
            return
        }

        viewModelScope.launch {
            _exportBinaryState.value = ExportBinaryState.Exporting
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val srcFile = java.io.File(sourcePath).canonicalFile
                    val resolvedDest = runCatching {
                        top.wsdx233.r2droid.util.UriUtils.getPath(context, uri)?.let { java.io.File(it).canonicalFile }
                    }.getOrNull()
                    require(resolvedDest == null || resolvedDest != srcFile) {
                        "Cannot overwrite the currently open source binary"
                    }
                    val stream = context.contentResolver.openOutputStream(uri, "wt")
                        ?: context.contentResolver.openOutputStream(uri)
                    stream?.use { output ->
                        srcFile.inputStream().use { input -> input.copyTo(output) }
                    } ?: throw IllegalStateException(context.getString(top.wsdx233.r2droid.R.string.proj_export_binary_error_write))
                }
            }
            _exportBinaryState.value = if (result.isSuccess) {
                ExportBinaryState.Success(context.getString(top.wsdx233.r2droid.R.string.proj_export_binary_success))
            } else {
                ExportBinaryState.Error(
                    result.exceptionOrNull()?.message
                        ?: context.getString(top.wsdx233.r2droid.R.string.proj_export_binary_error_write)
                )
            }
        }
    }

}
