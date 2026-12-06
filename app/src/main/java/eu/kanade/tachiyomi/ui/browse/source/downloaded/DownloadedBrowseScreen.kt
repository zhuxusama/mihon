package eu.kanade.tachiyomi.ui.browse.source.downloaded

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.browse.downloaded.DeleteDownloadedEntriesDialog
import eu.kanade.presentation.browse.downloaded.DownloadedCacheInfoDialog
import eu.kanade.presentation.browse.downloaded.DownloadedDuplicatesDialog
import eu.kanade.presentation.browse.downloaded.DownloadedFilterBar
import eu.kanade.presentation.browse.downloaded.DownloadedMangaCollection
import eu.kanade.presentation.browse.downloaded.DownloadedSourceTopBar
import eu.kanade.presentation.browse.downloaded.DownloadedTaskProgressBanner
import eu.kanade.presentation.browse.downloaded.DownloadedTmpCleanupDialog
import eu.kanade.tachiyomi.R
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.MangaRoute
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Refresh
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen
import androidx.compose.ui.res.stringResource as androidStringResource
import tachiyomi.source.local.R as LocalSourceR

@Composable
fun DownloadedBrowseScreen(
    initialQuery: String?,
) {
    val viewModel = metroViewModel<DownloadedBrowseViewModel>()
    val state by viewModel.state.collectAsState()
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(initialQuery) {
        viewModel.applyInitialQuery(initialQuery)
    }

    DisposableEffect(lifecycleOwner.lifecycle) {
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                viewModel.refreshReadStatuses()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.events.collectLatest { message ->
            snackbarHostState.currentSnackbarData?.dismiss()
            val _ = snackbarHostState.showSnackbar(message)
        }
    }

    BackHandler(enabled = state.isSelectionMode) {
        viewModel.clearSelection()
    }

    val navigateUp: () -> Unit = {
        when {
            state.isSelectionMode -> viewModel.clearSelection()
            state.searchQuery != null -> viewModel.setSearchQuery(null)
            else -> navigator.pop()
        }
    }

    val filteredEntries = state.filteredEntries
    val totalCount = state.snapshot.entries.size
    val totalAnalyzedBytes = state.totalAnalyzedBytes
    val subtitle = remember(filteredEntries.size, totalCount, totalAnalyzedBytes) {
        if (totalCount == 0) {
            null
        } else {
            val countPart = if (filteredEntries.size != totalCount) {
                context.getString(
                    R.string.downloaded_source_subtitle_filtered,
                    filteredEntries.size,
                    totalCount,
                )
            } else {
                context.getString(R.string.downloaded_source_subtitle_total, totalCount)
            }
            if (totalAnalyzedBytes > 0L) {
                "$countPart · ${Formatter.formatShortFileSize(context, totalAnalyzedBytes)}"
            } else {
                countPart
            }
        }
    }

    Scaffold(
        topBar = {
            Column(
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surface)
                    .pointerInput(Unit) {},
            ) {
                DownloadedSourceTopBar(
                    title = androidStringResource(LocalSourceR.string.downloaded_source),
                    subtitle = subtitle,
                    searchQuery = state.searchQuery,
                    onSearchQueryChange = viewModel::setSearchQuery,
                    displayMode = viewModel.displayMode,
                    onDisplayModeChange = { viewModel.displayMode = it },
                    isTaskRunning = state.progress.isRunning,
                    isSelectionMode = state.isSelectionMode,
                    selectedCount = state.selectedUrls.size,
                    selectedEstimatedBytes = state.selectedEstimatedBytes,
                    navigateUp = navigateUp,
                    onRandomPick = {
                        viewModel.openRandomManga(
                            onReady = { mangaId -> navigator.push(MangaRoute(mangaId, true)) },
                            onEmpty = {
                                scope.launch {
                                    snackbarHostState.currentSnackbarData?.dismiss()
                                    val _ = snackbarHostState.showSnackbar(
                                        context.getString(R.string.downloaded_source_random_empty),
                                    )
                                }
                            },
                        )
                    },
                    onScanIncremental = viewModel::scanIncremental,
                    onScanFull = viewModel::scanFull,
                    onAnalyzeStorage = viewModel::analyzeStorageSizes,
                    onEnterSelectionMode = viewModel::enterSelectionMode,
                    onFindDuplicates = viewModel::openDuplicatesDialog,
                    onCleanupTmp = viewModel::openTmpCleanupDialog,
                    onShowCacheInfo = viewModel::openCacheInfoDialog,
                    onClearSelection = viewModel::clearSelection,
                    onSelectAllVisible = viewModel::selectAllVisible,
                    onSelectAllCompleted = viewModel::selectAllCompletedVisible,
                    onDeleteSelected = viewModel::requestDeleteSelected,
                )

                DownloadedTaskProgressBanner(
                    progress = state.progress,
                    onStop = viewModel::stopActiveTask,
                )

                DownloadedFilterBar(
                    totalCount = totalCount,
                    sourceFacets = state.sourceFacets,
                    selectedSource = state.selectedSource,
                    onSelectSource = viewModel::selectSource,
                    readFilter = state.readFilter,
                    onSelectReadFilter = viewModel::selectReadFilter,
                    sortMode = state.sortMode,
                    sortAscending = state.sortAscending,
                    onSelectSortMode = viewModel::selectSortMode,
                )

                HorizontalDivider()
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { paddingValues ->
        when {
            filteredEntries.isEmpty() && state.progress.isRunning -> {
                LoadingScreen(Modifier.padding(paddingValues))
            }
            filteredEntries.isEmpty() && totalCount > 0 -> {
                EmptyScreen(
                    modifier = Modifier.padding(paddingValues),
                    message = androidStringResource(R.string.downloaded_source_filter_empty),
                    actions = listOf(
                        EmptyScreenAction(
                            stringRes = MR.strings.action_reset,
                            icon = MaterialSymbols.Rounded.Refresh,
                            onClick = {
                                viewModel.setSearchQuery(null)
                                viewModel.selectSource(null)
                                viewModel.selectReadFilter(DownloadedReadFilter.All)
                            },
                        ),
                    ),
                )
            }
            filteredEntries.isEmpty() -> {
                val emptyText = state.snapshot.baseDisplayPath?.let { path ->
                    androidStringResource(R.string.downloaded_source_empty_with_path, path)
                } ?: androidStringResource(R.string.downloaded_source_empty)
                EmptyScreen(
                    modifier = Modifier.padding(paddingValues),
                    message = emptyText,
                    actions = listOf(
                        EmptyScreenAction(
                            stringRes = MR.strings.action_retry,
                            icon = MaterialSymbols.Rounded.Refresh,
                            onClick = viewModel::scanFull,
                        ),
                    ),
                )
            }
            else -> {
                DownloadedMangaCollection(
                    entries = filteredEntries,
                    columns = viewModel.getColumnsPreference(LocalConfiguration.current.orientation),
                    displayMode = viewModel.displayMode,
                    contentPadding = paddingValues,
                    showSourceBadge = state.selectedSource == null,
                    readInfoByUrl = state.readInfoByUrl,
                    selectedUrls = state.selectedUrls,
                    isSelectionMode = state.isSelectionMode,
                    onClickEntry = { entry ->
                        if (state.isSelectionMode) {
                            viewModel.toggleSelection(entry.url)
                        } else {
                            viewModel.openManga(entry) { mangaId ->
                                navigator.push(MangaRoute(mangaId, true))
                            }
                        }
                    },
                    onLongClickEntry = { entry ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.toggleSelection(entry.url)
                    },
                    onDeleteEntry = viewModel::requestDeleteSingle,
                )
            }
        }
    }

    when (val dialog = state.dialog) {
        is DownloadedDialog.DeleteConfirm -> {
            DeleteDownloadedEntriesDialog(
                entries = dialog.entries,
                initialClearHistory = state.clearHistoryOnDelete,
                onDismissRequest = viewModel::dismissDialog,
                onConfirm = { clearHistory ->
                    viewModel.confirmDelete(dialog.entries, clearHistory)
                },
            )
        }
        is DownloadedDialog.Duplicates -> {
            DownloadedDuplicatesDialog(
                groups = dialog.groups,
                onOpenEntry = { entry ->
                    viewModel.dismissDialog()
                    viewModel.openManga(entry) { mangaId ->
                        navigator.push(MangaRoute(mangaId, true))
                    }
                },
                onDeleteEntry = { entry ->
                    viewModel.requestDeleteSingle(entry)
                },
                onDismissRequest = viewModel::dismissDialog,
            )
        }
        is DownloadedDialog.TmpCleanup -> {
            DownloadedTmpCleanupDialog(
                isLoading = dialog.isLoading,
                result = dialog.result,
                onConfirmCleanup = viewModel::confirmCleanupTmp,
                onDismissRequest = viewModel::dismissDialog,
            )
        }
        is DownloadedDialog.CacheInfo -> {
            DownloadedCacheInfoDialog(
                snapshot = dialog.snapshot,
                onScanIncremental = viewModel::scanIncremental,
                onAnalyzeStorage = viewModel::analyzeStorageSizes,
                onDismissRequest = viewModel::dismissDialog,
            )
        }
        null -> {}
    }
}
