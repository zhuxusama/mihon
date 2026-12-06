package eu.kanade.presentation.browse.downloaded

import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.DropdownMenu
import eu.kanade.presentation.components.RadioMenuItem
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.presentation.library.components.CommonMangaItemDefaults
import eu.kanade.presentation.library.components.MangaComfortableGridItem
import eu.kanade.presentation.library.components.MangaCompactGridItem
import eu.kanade.presentation.library.components.MangaListItem
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.browse.source.downloaded.DownloadedReadFilter
import eu.kanade.tachiyomi.ui.browse.source.downloaded.DownloadedSortMode
import mihon.domain.download.DownloadedReadInfo
import mihon.domain.download.DownloadedReadStatus
import mihon.domain.download.DownloadedSourceManager
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Sort
import mihon.icons.materialsymbols.automirroredroundedfilled.ViewList
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.DoneAll
import mihon.icons.materialsymbols.rounded.Explore
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.SelectAll
import mihon.icons.materialsymbols.roundedfilled.ViewCompact
import mihon.icons.materialsymbols.roundedfilled.ViewModule
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.Badge
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.plus
import tachiyomi.source.local.CachedDownloadedManga
import tachiyomi.source.local.DownloadedScanProgress
import tachiyomi.source.local.DownloadedSource
import tachiyomi.source.local.DownloadedTaskKind
import kotlin.time.Instant
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
fun DownloadedSourceTopBar(
    title: String,
    subtitle: String?,
    searchQuery: String?,
    onSearchQueryChange: (String?) -> Unit,
    displayMode: LibraryDisplayMode,
    onDisplayModeChange: (LibraryDisplayMode) -> Unit,
    isTaskRunning: Boolean,
    isSelectionMode: Boolean,
    selectedCount: Int,
    selectedEstimatedBytes: Long,
    navigateUp: () -> Unit,
    onRandomPick: () -> Unit,
    onScanIncremental: () -> Unit,
    onScanFull: () -> Unit,
    onAnalyzeStorage: () -> Unit,
    onEnterSelectionMode: () -> Unit,
    onFindDuplicates: () -> Unit,
    onCleanupTmp: () -> Unit,
    onShowCacheInfo: () -> Unit,
    onClearSelection: () -> Unit,
    onSelectAllVisible: () -> Unit,
    onSelectAllCompleted: () -> Unit,
    onDeleteSelected: () -> Unit,
) {
    val context = LocalContext.current
    if (isSelectionMode) {
        val actionSubtitle = if (selectedEstimatedBytes > 0L) {
            androidStringResource(
                R.string.downloaded_source_selected_size,
                Formatter.formatShortFileSize(context, selectedEstimatedBytes),
            )
        } else {
            null
        }
        AppBar(
            titleContent = {
                AppBarTitle(
                    title = androidStringResource(R.string.downloaded_source_selected_count, selectedCount),
                    subtitle = actionSubtitle,
                )
            },
            isActionMode = true,
            onCancelActionMode = onClearSelection,
            actions = {
                AppBarActions(
                    actions = buildList {
                        add(
                            AppBar.Action(
                                title = androidStringResource(R.string.downloaded_source_select_all),
                                icon = MaterialSymbols.Rounded.SelectAll,
                                onClick = onSelectAllVisible,
                            ),
                        )
                        add(
                            AppBar.Action(
                                title = androidStringResource(R.string.downloaded_source_select_completed),
                                icon = MaterialSymbols.Rounded.DoneAll,
                                onClick = onSelectAllCompleted,
                            ),
                        )
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_delete),
                                icon = MaterialSymbols.Rounded.Delete,
                                enabled = selectedCount > 0,
                                onClick = onDeleteSelected,
                            ),
                        )
                    },
                )
            },
        )
        return
    }

    var selectingDisplayMode by remember { mutableStateOf(false) }

    SearchToolbar(
        navigateUp = navigateUp,
        titleContent = { AppBarTitle(title = title, subtitle = subtitle) },
        searchQuery = searchQuery,
        onChangeSearchQuery = onSearchQueryChange,
        onSearch = onSearchQueryChange,
        onClickCloseSearch = { onSearchQueryChange(null) },
        actions = {
            AppBarActions(
                actions = buildList {
                    add(
                        AppBar.Action(
                            title = androidStringResource(R.string.downloaded_source_random_pick),
                            icon = MaterialSymbols.Rounded.Explore,
                            onClick = onRandomPick,
                        ),
                    )
                    add(
                        AppBar.Action(
                            title = androidStringResource(R.string.downloaded_source_scan_incremental),
                            icon = MaterialSymbols.Rounded.Refresh,
                            enabled = !isTaskRunning,
                            onClick = onScanIncremental,
                        ),
                    )
                    add(
                        AppBar.Action(
                            title = stringResource(MR.strings.action_display_mode),
                            icon = when (displayMode) {
                                LibraryDisplayMode.List -> MaterialSymbols.AutoMirroredRoundedFilled.ViewList
                                LibraryDisplayMode.ComfortableGrid -> MaterialSymbols.RoundedFilled.ViewModule
                                LibraryDisplayMode.CompactGrid,
                                LibraryDisplayMode.CoverOnlyGrid,
                                -> MaterialSymbols.RoundedFilled.ViewCompact
                            },
                            onClick = { selectingDisplayMode = true },
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = androidStringResource(R.string.downloaded_source_scan_incremental),
                            onClick = onScanIncremental,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = androidStringResource(R.string.downloaded_source_scan_full),
                            onClick = onScanFull,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = androidStringResource(R.string.downloaded_source_storage_analysis),
                            onClick = onAnalyzeStorage,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = androidStringResource(R.string.downloaded_source_batch_select),
                            onClick = onEnterSelectionMode,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = androidStringResource(R.string.downloaded_source_find_duplicates),
                            onClick = onFindDuplicates,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = androidStringResource(R.string.downloaded_source_cleanup_tmp),
                            onClick = onCleanupTmp,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = androidStringResource(R.string.downloaded_source_cache_info),
                            onClick = onShowCacheInfo,
                        ),
                    )
                },
            )

            DropdownMenu(
                expanded = selectingDisplayMode,
                onDismissRequest = { selectingDisplayMode = false },
            ) {
                RadioMenuItem(
                    text = { Text(text = stringResource(MR.strings.action_display_comfortable_grid)) },
                    isChecked = displayMode == LibraryDisplayMode.ComfortableGrid,
                ) {
                    selectingDisplayMode = false
                    onDisplayModeChange(LibraryDisplayMode.ComfortableGrid)
                }
                RadioMenuItem(
                    text = { Text(text = stringResource(MR.strings.action_display_grid)) },
                    isChecked = displayMode == LibraryDisplayMode.CompactGrid,
                ) {
                    selectingDisplayMode = false
                    onDisplayModeChange(LibraryDisplayMode.CompactGrid)
                }
                RadioMenuItem(
                    text = { Text(text = stringResource(MR.strings.action_display_list)) },
                    isChecked = displayMode == LibraryDisplayMode.List,
                ) {
                    selectingDisplayMode = false
                    onDisplayModeChange(LibraryDisplayMode.List)
                }
            }
        },
    )
}

@Composable
fun DownloadedTaskProgressBanner(
    progress: DownloadedScanProgress,
    onStop: () -> Unit,
) {
    if (!progress.isRunning) return

    val statusText = when (progress.taskKind) {
        DownloadedTaskKind.StorageAnalysis -> {
            if (progress.total > 0) {
                androidStringResource(
                    R.string.downloaded_source_progress_storage,
                    progress.processed,
                    progress.total,
                )
            } else {
                androidStringResource(R.string.downloaded_source_progress_storage_preparing)
            }
        }
        DownloadedTaskKind.CoverBackfill -> {
            androidStringResource(
                R.string.downloaded_source_progress_covers,
                progress.processed,
                progress.total,
            )
        }
        else -> {
            if (progress.total > 0) {
                androidStringResource(
                    R.string.downloaded_source_progress_scan,
                    progress.processed,
                    progress.total,
                    progress.skippedByWatermark,
                )
            } else {
                androidStringResource(R.string.downloaded_source_progress_discovering)
            }
        }
    }

    Surface(
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onStop,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(text = androidStringResource(R.string.downloaded_source_stop_task))
                }
            }
            if (progress.total > 0) {
                LinearProgressIndicator(
                    progress = { (progress.processed.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
fun DownloadedFilterBar(
    totalCount: Int,
    sourceFacets: List<Pair<String, Int>>,
    selectedSource: String?,
    onSelectSource: (String?) -> Unit,
    readFilter: DownloadedReadFilter,
    onSelectReadFilter: (DownloadedReadFilter) -> Unit,
    sortMode: DownloadedSortMode,
    sortAscending: Boolean,
    onSelectSortMode: (DownloadedSortMode) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (sourceFacets.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = MaterialTheme.padding.small),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                FilterChip(
                    selected = selectedSource == null,
                    onClick = { onSelectSource(null) },
                    label = {
                        Text(
                            text = androidStringResource(R.string.downloaded_source_filter_all_count, totalCount),
                            maxLines = 1,
                        )
                    },
                )
                sourceFacets.forEach { (sourceName, count) ->
                    FilterChip(
                        selected = selectedSource == sourceName,
                        onClick = {
                            onSelectSource(if (selectedSource == sourceName) null else sourceName)
                        },
                        label = {
                            Text(
                                text = "$sourceName ($count)",
                                maxLines = 1,
                            )
                        },
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = MaterialTheme.padding.small),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SortPickerChip(
                sortMode = sortMode,
                sortAscending = sortAscending,
                onSelectSortMode = onSelectSortMode,
            )

            ReadFilterChip(
                selected = readFilter == DownloadedReadFilter.All,
                label = androidStringResource(R.string.downloaded_source_read_all),
                onClick = { onSelectReadFilter(DownloadedReadFilter.All) },
            )
            ReadFilterChip(
                selected = readFilter == DownloadedReadFilter.Unread,
                label = androidStringResource(R.string.downloaded_source_read_unread),
                onClick = { onSelectReadFilter(DownloadedReadFilter.Unread) },
            )
            ReadFilterChip(
                selected = readFilter == DownloadedReadFilter.Reading,
                label = androidStringResource(R.string.downloaded_source_read_reading),
                onClick = { onSelectReadFilter(DownloadedReadFilter.Reading) },
            )
            ReadFilterChip(
                selected = readFilter == DownloadedReadFilter.Completed,
                label = androidStringResource(R.string.downloaded_source_read_completed),
                onClick = { onSelectReadFilter(DownloadedReadFilter.Completed) },
            )
        }
    }
}

@Composable
private fun ReadFilterChip(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(text = label, maxLines = 1) },
    )
}

@Composable
private fun SortPickerChip(
    sortMode: DownloadedSortMode,
    sortAscending: Boolean,
    onSelectSortMode: (DownloadedSortMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val directionIndicator = when {
        sortMode == DownloadedSortMode.Random -> "↻"
        sortAscending -> "↑"
        else -> "↓"
    }
    val currentLabel = when (sortMode) {
        DownloadedSortMode.Date -> androidStringResource(R.string.downloaded_source_sort_date)
        DownloadedSortMode.Title -> androidStringResource(R.string.downloaded_source_sort_title)
        DownloadedSortMode.Size -> androidStringResource(R.string.downloaded_source_sort_size)
        DownloadedSortMode.Chapters -> androidStringResource(R.string.downloaded_source_sort_chapters)
        DownloadedSortMode.Random -> androidStringResource(R.string.downloaded_source_sort_random)
    }

    Box {
        FilterChip(
            selected = true,
            onClick = { expanded = true },
            leadingIcon = {
                Icon(
                    imageVector = MaterialSymbols.AutoMirroredRounded.Sort,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                )
            },
            label = { Text(text = "$currentLabel $directionIndicator", maxLines = 1) },
        )

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            listOf(
                DownloadedSortMode.Date to R.string.downloaded_source_sort_date,
                DownloadedSortMode.Title to R.string.downloaded_source_sort_title,
                DownloadedSortMode.Size to R.string.downloaded_source_sort_size,
                DownloadedSortMode.Chapters to R.string.downloaded_source_sort_chapters,
                DownloadedSortMode.Random to R.string.downloaded_source_sort_random,
            ).forEach { (mode, labelRes) ->
                val isCurrent = sortMode == mode
                val suffix = when {
                    isCurrent && mode == DownloadedSortMode.Random -> " ↻"
                    isCurrent -> " $directionIndicator"
                    else -> ""
                }
                DropdownMenuItem(
                    text = { Text(text = androidStringResource(labelRes) + suffix) },
                    onClick = {
                        expanded = false
                        onSelectSortMode(mode)
                    },
                )
            }
        }
    }
}

@Composable
fun DownloadedMangaCollection(
    entries: List<CachedDownloadedManga>,
    columns: GridCells,
    displayMode: LibraryDisplayMode,
    contentPadding: PaddingValues,
    showSourceBadge: Boolean,
    readInfoByUrl: Map<String, DownloadedReadInfo>,
    selectedUrls: Set<String>,
    isSelectionMode: Boolean,
    onClickEntry: (CachedDownloadedManga) -> Unit,
    onLongClickEntry: (CachedDownloadedManga) -> Unit,
    onDeleteEntry: (CachedDownloadedManga) -> Unit,
) {
    when (displayMode) {
        LibraryDisplayMode.List -> {
            LazyColumn(
                contentPadding = contentPadding + PaddingValues(vertical = 8.dp),
            ) {
                items(items = entries, key = { it.url }) { entry ->
                    val isSelected = entry.url in selectedUrls
                    val readInfo = readInfoByUrl[entry.url]
                    MangaListItem(
                        title = entry.title,
                        coverData = entry.toMangaCover(readInfo),
                        isSelected = isSelected,
                        badge = {
                            DownloadedItemBadges(
                                entry = entry,
                                readInfo = readInfo,
                                showSourceBadge = showSourceBadge,
                                includeEndBadge = true,
                            )
                        },
                        onClick = { onClickEntry(entry) },
                        onLongClick = { onLongClickEntry(entry) },
                        onClickDelete = if (isSelectionMode) null else ({ onDeleteEntry(entry) }),
                    )
                }
            }
        }
        LibraryDisplayMode.ComfortableGrid -> {
            LazyVerticalGrid(
                columns = columns,
                contentPadding = contentPadding + PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridVerticalSpacer),
                horizontalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridHorizontalSpacer),
            ) {
                items(items = entries, key = { it.url }) { entry ->
                    val isSelected = entry.url in selectedUrls
                    val readInfo = readInfoByUrl[entry.url]
                    MangaComfortableGridItem(
                        title = entry.title,
                        coverData = entry.toMangaCover(readInfo),
                        isSelected = isSelected,
                        coverBadgeStart = {
                            DownloadedItemBadges(
                                entry = entry,
                                readInfo = readInfo,
                                showSourceBadge = showSourceBadge,
                                includeEndBadge = false,
                            )
                        },
                        coverBadgeEnd = {
                            DownloadedEndBadge(entry = entry)
                        },
                        onClick = { onClickEntry(entry) },
                        onLongClick = { onLongClickEntry(entry) },
                        onClickDelete = if (isSelectionMode) null else ({ onDeleteEntry(entry) }),
                    )
                }
            }
        }
        LibraryDisplayMode.CompactGrid, LibraryDisplayMode.CoverOnlyGrid -> {
            LazyVerticalGrid(
                columns = columns,
                contentPadding = contentPadding + PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridVerticalSpacer),
                horizontalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridHorizontalSpacer),
            ) {
                items(items = entries, key = { it.url }) { entry ->
                    val isSelected = entry.url in selectedUrls
                    val readInfo = readInfoByUrl[entry.url]
                    MangaCompactGridItem(
                        title = if (displayMode == LibraryDisplayMode.CoverOnlyGrid) null else entry.title,
                        coverData = entry.toMangaCover(readInfo),
                        isSelected = isSelected,
                        coverBadgeStart = {
                            DownloadedItemBadges(
                                entry = entry,
                                readInfo = readInfo,
                                showSourceBadge = showSourceBadge,
                                includeEndBadge = false,
                            )
                        },
                        coverBadgeEnd = {
                            DownloadedEndBadge(entry = entry)
                        },
                        onClick = { onClickEntry(entry) },
                        onLongClick = { onLongClickEntry(entry) },
                        onClickDelete = if (isSelectionMode) null else ({ onDeleteEntry(entry) }),
                    )
                }
            }
        }
    }
}

@Composable
private fun RowScope.DownloadedItemBadges(
    entry: CachedDownloadedManga,
    readInfo: DownloadedReadInfo?,
    showSourceBadge: Boolean,
    includeEndBadge: Boolean,
) {
    if (showSourceBadge) {
        val shortSource = remember(entry.sourceDirName) {
            DownloadedSourceManager.compactSourceLabel(entry.sourceDirName).take(8)
        }
        Badge(
            text = shortSource,
            color = MaterialTheme.colorScheme.surfaceVariant,
            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    when (readInfo?.status) {
        DownloadedReadStatus.Completed -> {
            Badge(
                text = androidStringResource(R.string.downloaded_source_badge_completed),
                color = MaterialTheme.colorScheme.tertiary,
                textColor = MaterialTheme.colorScheme.onTertiary,
            )
        }
        DownloadedReadStatus.Reading -> {
            val unreadText = if (readInfo.unreadCount > 0) {
                readInfo.unreadCount.toString()
            } else {
                androidStringResource(R.string.downloaded_source_read_reading)
            }
            Badge(
                text = unreadText,
                color = MaterialTheme.colorScheme.primary,
                textColor = MaterialTheme.colorScheme.onPrimary,
            )
        }
        else -> {}
    }

    if (includeEndBadge) {
        DownloadedEndBadge(entry = entry)
    }
}

@Composable
private fun RowScope.DownloadedEndBadge(entry: CachedDownloadedManga) {
    val context = LocalContext.current
    val formattedSize = remember(entry.sizeBytes) {
        if (entry.sizeBytes >= 0L) Formatter.formatShortFileSize(context, entry.sizeBytes) else null
    }
    val text = formattedSize ?: if (entry.chapterCount > 0) {
        androidStringResource(R.string.downloaded_source_chapter_badge, entry.chapterCount)
    } else {
        null
    }
    if (text != null) {
        Badge(
            text = text,
            color = MaterialTheme.colorScheme.secondaryContainer,
            textColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

private fun CachedDownloadedManga.toMangaCover(readInfo: DownloadedReadInfo?): MangaCover {
    return MangaCover(
        mangaId = readInfo?.mangaId ?: 0L,
        sourceId = DownloadedSource.ID,
        isMangaFavorite = readInfo?.isFavorite ?: false,
        url = coverUri,
        lastModified = Instant.fromEpochMilliseconds(lastModified),
    )
}
