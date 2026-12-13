package top.wsdx233.r2droid.feature.project

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState

import androidx.compose.ui.Alignment
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import top.wsdx233.r2droid.R
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import top.wsdx233.r2droid.core.ui.components.ListItemActions
import top.wsdx233.r2droid.util.R2PipeManager
import top.wsdx233.r2droid.feature.annotations.AnnotationAction
import top.wsdx233.r2droid.feature.annotations.AnnotationIndex
import top.wsdx233.r2droid.feature.annotations.AnnotationIndexScreen
import top.wsdx233.r2droid.feature.bininfo.ui.ExportList
import top.wsdx233.r2droid.feature.bininfo.ui.OverviewCard
import top.wsdx233.r2droid.feature.bininfo.ui.PagingSectionList
import top.wsdx233.r2droid.feature.bininfo.ui.PagingSymbolList
import top.wsdx233.r2droid.feature.bininfo.ui.PagingImportList
import top.wsdx233.r2droid.feature.bininfo.ui.PagingRelocationList
import top.wsdx233.r2droid.feature.bininfo.ui.PagingStringList
import top.wsdx233.r2droid.feature.bininfo.ui.PagingFunctionList
import top.wsdx233.r2droid.feature.disasm.DisasmEvent
import top.wsdx233.r2droid.feature.disasm.DisasmViewModel
import top.wsdx233.r2droid.feature.disasm.ui.functionMenuActions
import top.wsdx233.r2droid.feature.search.ui.SearchScreen
import top.wsdx233.r2droid.feature.types.ui.LocalTypesScreen

@Composable
fun ProjectListView(
    viewModel: ProjectViewModel = hiltViewModel(),
    disasmViewModel: DisasmViewModel = hiltViewModel(),
    tabIndex: Int,
    overviewScrollState: ScrollState? = null,
    searchResultListState: LazyListState? = null,
    sectionsListState: LazyListState? = null,
    symbolsListState: LazyListState? = null,
    exportsListState: LazyListState? = null,
    importsListState: LazyListState? = null,
    relocationsListState: LazyListState? = null,
    stringsListState: LazyListState? = null,
    functionsListState: LazyListState? = null,
    onNavigateToDetail: (Long, Int) -> Unit,
    onAnnotate: (AnnotationAction, Long) -> Unit,
    onQuickNavigateToDetail: ((Long) -> Unit)? = null,
    onMarkVisited: ((Long) -> Unit)? = null,
    isVisited: ((Long) -> Boolean)? = null
) {
    val uiState by viewModel.uiState.collectAsState()
    val state = uiState as? ProjectUiState.Success ?: return

    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    
    val listItemActions = remember(viewModel, disasmViewModel, clipboardManager, onAnnotate) {
        ListItemActions(
            onCopy = { text ->
                clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(text))
            },
            onJumpToHex = { addr ->
                onNavigateToDetail(addr, 0)
            },
            onJumpToDisasm = { addr ->
                onNavigateToDetail(addr, 1)
            },
            onQuickJump = onQuickNavigateToDetail,
            onMarkVisited = onMarkVisited,
            isVisited = isVisited,
            onShowXrefs = { addr ->
                disasmViewModel.onEvent(DisasmEvent.FetchXrefs(addr))
            },
            onAnnotate = onAnnotate
        )
    }

    val functionListActions = remember(listItemActions, disasmViewModel) {
        listItemActions.copy(functionActions = disasmViewModel.functionMenuActions())
    }

    androidx.compose.runtime.LaunchedEffect(state.sessionToken, tabIndex, tabIndex == 8 && state.functions == null) {
        when (tabIndex) {
            2 -> viewModel.onEvent(ProjectEvent.LoadSections())
            3 -> viewModel.onEvent(ProjectEvent.LoadSymbols())
            4 -> viewModel.onEvent(ProjectEvent.LoadExports())
            5 -> viewModel.onEvent(ProjectEvent.LoadImports())
            6 -> viewModel.onEvent(ProjectEvent.LoadRelocations())
            7 -> viewModel.onEvent(ProjectEvent.LoadStrings())
            8 -> viewModel.onEvent(ProjectEvent.LoadFunctions())
        }
    }

    when (tabIndex) {
        0 -> state.binInfo?.let {
            OverviewCard(
                info = it,
                actions = listItemActions,
                scrollState = overviewScrollState ?: rememberScrollState()
            )
        }
            ?: if (R2PipeManager.isR2FridaSession) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.r2frida_no_overview),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(32.dp))
                }
            } else Text(stringResource(R.string.hex_no_data), Modifier.fillMaxSize())
        1 -> SearchScreen(actions = listItemActions, resultListState = searchResultListState)
        2 -> {
            val syncing by viewModel.sectionsSyncing.collectAsState()
            val query by viewModel.sectionsSearchQuery.collectAsState()
            if (state.sectionsSyncFailed) {
                ListSyncError { viewModel.onEvent(ProjectEvent.LoadSections(forceRefresh = true)) }
            } else if (state.sections == null || syncing) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else PagingSectionList(viewModel.sectionsPagingData, listItemActions,
                onRefresh = { viewModel.onEvent(ProjectEvent.LoadSections(forceRefresh = true)) },
                searchQuery = query,
                onSearchQueryChange = { viewModel.updateSectionsSearchQuery(it) },
                listState = sectionsListState)
        }
        3 -> {
            val syncing by viewModel.symbolsSyncing.collectAsState()
            val query by viewModel.symbolsSearchQuery.collectAsState()
            if (state.symbols == null || syncing) Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else PagingSymbolList(viewModel.symbolsPagingData, listItemActions,
                onRefresh = { viewModel.onEvent(ProjectEvent.LoadSymbols(forceRefresh = true)) },
                searchQuery = query,
                onSearchQueryChange = { viewModel.updateSymbolsSearchQuery(it) },
                listState = symbolsListState)
        }
        4 -> {
            val loading by viewModel.exportsLoading.collectAsState()
            val query by viewModel.exportsSearchQuery.collectAsState()
            if (state.exports == null || loading) Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else ExportList(
                exports = state.exports,
                actions = listItemActions,
                onRefresh = { viewModel.onEvent(ProjectEvent.LoadExports(forceRefresh = true)) },
                searchQuery = query,
                onSearchQueryChange = { viewModel.updateExportsSearchQuery(it) },
                listState = exportsListState
            )
        }
        5 -> {
            val syncing by viewModel.importsSyncing.collectAsState()
            val query by viewModel.importsSearchQuery.collectAsState()
            if (state.imports == null || syncing) Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else PagingImportList(viewModel.importsPagingData, listItemActions,
                onRefresh = { viewModel.onEvent(ProjectEvent.LoadImports(forceRefresh = true)) },
                searchQuery = query,
                onSearchQueryChange = { viewModel.updateImportsSearchQuery(it) },
                listState = importsListState)
        }
        6 -> {
            val syncing by viewModel.relocationsSyncing.collectAsState()
            val query by viewModel.relocationsSearchQuery.collectAsState()
            if (state.relocations == null || syncing) Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else PagingRelocationList(viewModel.relocationsPagingData, listItemActions,
                onRefresh = { viewModel.onEvent(ProjectEvent.LoadRelocations(forceRefresh = true)) },
                searchQuery = query,
                onSearchQueryChange = { viewModel.updateRelocationsSearchQuery(it) },
                listState = relocationsListState)
        }
        7 -> {
            val stringsSyncing by viewModel.stringsSyncing.collectAsState()
            val stringsSearchQuery by viewModel.stringsSearchQuery.collectAsState()
            if (state.strings == null || stringsSyncing) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                PagingStringList(
                    pagingData = viewModel.stringsPagingData,
                    actions = listItemActions,
                    onRefresh = { viewModel.onEvent(ProjectEvent.LoadStrings(forceRefresh = true)) },
                    searchQuery = stringsSearchQuery,
                    onSearchQueryChange = { viewModel.updateStringsSearchQuery(it) },
                    listState = stringsListState
                )
            }
        }
        8 -> {
            val syncing by viewModel.functionsSyncing.collectAsState()
            val query by viewModel.functionsSearchQuery.collectAsState()
            if (state.functionsSyncFailed) {
                ListSyncError { viewModel.onEvent(ProjectEvent.LoadFunctions(forceRefresh = true)) }
            } else if (state.functions == null || syncing) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else PagingFunctionList(viewModel.functionsPagingData, functionListActions,
                onRefresh = { viewModel.onEvent(ProjectEvent.LoadFunctions(forceRefresh = true)) },
                searchQuery = query,
                onSearchQueryChange = { viewModel.updateFunctionsSearchQuery(it) },
                listState = functionsListState)
        }
        in AnnotationIndex.FIRST_TAB..AnnotationIndex.LAST_TAB -> AnnotationIndexScreen(
            index = AnnotationIndex.entries[tabIndex - AnnotationIndex.FIRST_TAB],
            sessionToken = state.sessionToken,
            projectInvalidation = viewModel.globalDataInvalidated,
            disasmInvalidation = disasmViewModel.dataModifiedEvent,
            actions = listItemActions
        )
        AnnotationIndex.LAST_TAB + 1 -> LocalTypesScreen(
            sessionToken = state.sessionToken,
            cursorAddress = state.cursorAddress,
            projectInvalidation = viewModel.globalDataInvalidated,
            disasmInvalidation = disasmViewModel.dataModifiedEvent,
            onTypesChanged = { viewModel.invalidateBinaryViews() },
            onJumpToHex = { addr -> onNavigateToDetail(addr, 0) },
            onJumpToDisasm = { addr -> onNavigateToDetail(addr, 1) }
        )
    }
}

@Composable
private fun ListSyncError(onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(stringResource(R.string.common_error), color = MaterialTheme.colorScheme.error)
        FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.common_retry)) }
    }
}
