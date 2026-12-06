package eu.kanade.tachiyomi.ui.browse.source.downloaded

import android.content.res.Configuration
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.core.preference.asState
import eu.kanade.domain.source.service.SourcePreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.domain.download.DownloadedDuplicateGroup
import mihon.domain.download.DownloadedReadInfo
import mihon.domain.download.DownloadedReadStatus
import mihon.domain.download.DownloadedSourceManager
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.source.local.CachedDownloadedManga
import tachiyomi.source.local.DownloadedIndexSnapshot
import tachiyomi.source.local.DownloadedScanProgress
import tachiyomi.source.local.ResidualTmpEntry
import tachiyomi.source.local.TmpCleanupScanResult
import kotlin.random.Random

enum class DownloadedReadFilter {
    All,
    Unread,
    Reading,
    Completed,
}

enum class DownloadedSortMode {
    Date,
    Title,
    Size,
    Chapters,
    Random,
}

sealed interface DownloadedDialog {
    data class DeleteConfirm(val entries: List<CachedDownloadedManga>) : DownloadedDialog
    data class Duplicates(val groups: List<DownloadedDuplicateGroup>) : DownloadedDialog
    data class TmpCleanup(
        val isLoading: Boolean,
        val result: TmpCleanupScanResult? = null,
    ) : DownloadedDialog
    data class CacheInfo(val snapshot: DownloadedIndexSnapshot) : DownloadedDialog
}

@Immutable
data class DownloadedBrowseState(
    val snapshot: DownloadedIndexSnapshot = DownloadedIndexSnapshot(),
    val progress: DownloadedScanProgress = DownloadedScanProgress(),
    val searchQuery: String? = null,
    val selectedSource: String? = null,
    val readFilter: DownloadedReadFilter = DownloadedReadFilter.All,
    val sortMode: DownloadedSortMode = DownloadedSortMode.Date,
    val sortAscending: Boolean = false,
    val shuffleSeed: Long = 0L,
    val readInfoByUrl: Map<String, DownloadedReadInfo> = emptyMap(),
    val selectedUrls: Set<String> = emptySet(),
    val selectionModeForced: Boolean = false,
    val clearHistoryOnDelete: Boolean = true,
    val dialog: DownloadedDialog? = null,
) {
    val isSelectionMode: Boolean
        get() = selectionModeForced || selectedUrls.isNotEmpty()

    val sourceFacets: List<Pair<String, Int>>
        get() = snapshot.entries
            .groupingBy { it.sourceDirName }
            .eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }

    val totalAnalyzedBytes: Long
        get() = snapshot.entries.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    val analyzedEntryCount: Int
        get() = snapshot.entries.count { it.sizeBytes >= 0L }

    val selectedEstimatedBytes: Long
        get() = snapshot.entries
            .asSequence()
            .filter { it.url in selectedUrls && it.sizeBytes >= 0L }
            .sumOf { it.sizeBytes }

    val filteredEntries: List<CachedDownloadedManga>
        get() {
            val query = searchQuery?.trim().orEmpty()
            val filtered = snapshot.entries.filter { entry ->
                val matchesSource = selectedSource == null || entry.sourceDirName == selectedSource
                if (!matchesSource) return@filter false

                val readStatus = readInfoByUrl[entry.url]?.status ?: DownloadedReadStatus.Unread
                val matchesRead = when (readFilter) {
                    DownloadedReadFilter.All -> true
                    DownloadedReadFilter.Unread -> readStatus == DownloadedReadStatus.Unread
                    DownloadedReadFilter.Reading -> readStatus == DownloadedReadStatus.Reading
                    DownloadedReadFilter.Completed -> readStatus == DownloadedReadStatus.Completed
                }
                if (!matchesRead) return@filter false

                query.isEmpty() ||
                    entry.title.contains(query, ignoreCase = true) ||
                    entry.mangaDirName.contains(query, ignoreCase = true) ||
                    entry.sourceDirName.contains(query, ignoreCase = true)
            }

            return when (sortMode) {
                DownloadedSortMode.Date -> {
                    if (sortAscending) {
                        filtered.sortedBy { it.lastModified }
                    } else {
                        filtered.sortedByDescending { it.lastModified }
                    }
                }
                DownloadedSortMode.Title -> {
                    if (sortAscending) {
                        filtered.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
                    } else {
                        filtered.sortedWith(compareByDescending(String.CASE_INSENSITIVE_ORDER) { it.title })
                    }
                }
                DownloadedSortMode.Size -> {
                    if (sortAscending) {
                        filtered.sortedWith(
                            compareBy<CachedDownloadedManga> {
                                if (it.sizeBytes < 0L) Long.MAX_VALUE else it.sizeBytes
                            }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title },
                        )
                    } else {
                        filtered.sortedWith(
                            compareByDescending<CachedDownloadedManga> { it.sizeBytes }
                                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title },
                        )
                    }
                }
                DownloadedSortMode.Chapters -> {
                    if (sortAscending) {
                        filtered.sortedWith(
                            compareBy<CachedDownloadedManga> { it.chapterCount }
                                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title },
                        )
                    } else {
                        filtered.sortedWith(
                            compareByDescending<CachedDownloadedManga> { it.chapterCount }
                                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title },
                        )
                    }
                }
                DownloadedSortMode.Random -> {
                    filtered.sortedBy { entry ->
                        Random(entry.url.hashCode().toLong() * 31L + shuffleSeed).nextLong()
                    }
                }
            }
        }
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class DownloadedBrowseViewModel(
    sourcePreferences: SourcePreferences,
    private val libraryPreferences: LibraryPreferences,
    private val manager: DownloadedSourceManager,
) : ViewModel() {

    private val _state = MutableStateFlow(
        DownloadedBrowseState(
            snapshot = manager.snapshotFlow.value,
            progress = manager.progress.value,
            clearHistoryOnDelete = manager.clearHistoryOnDelete.value,
        ),
    )
    val state: StateFlow<DownloadedBrowseState> = _state.asStateFlow()

    val events get() = manager.events

    var displayMode by sourcePreferences.sourceDisplayMode.asState(viewModelScope)

    init {
        manager.ensureInitialized()

        viewModelScope.launch {
            manager.snapshotFlow.collect { snapshot ->
                _state.update { current ->
                    val validUrls = snapshot.entries.mapTo(HashSet()) { it.url }
                    val cleanedSelected = current.selectedUrls.filterTo(HashSet()) { it in validUrls }
                    val validSource = current.selectedSource?.takeIf { src ->
                        snapshot.entries.any { it.sourceDirName == src }
                    }
                    val updatedDialog = when (val dlg = current.dialog) {
                        is DownloadedDialog.Duplicates -> {
                            DownloadedDialog.Duplicates(manager.findDuplicateGroups(snapshot.entries))
                        }
                        is DownloadedDialog.CacheInfo -> DownloadedDialog.CacheInfo(snapshot)
                        else -> dlg
                    }
                    current.copy(
                        snapshot = snapshot,
                        selectedSource = validSource,
                        selectedUrls = cleanedSelected,
                        dialog = updatedDialog,
                    )
                }
                if (!manager.progress.value.isRunning) {
                    refreshReadStatuses()
                }
            }
        }

        viewModelScope.launch {
            var wasRunning = false
            manager.progress.collect { progress ->
                _state.update { it.copy(progress = progress) }
                if (wasRunning && !progress.isRunning) {
                    refreshReadStatuses()
                }
                wasRunning = progress.isRunning
            }
        }

        viewModelScope.launch {
            manager.clearHistoryOnDelete.collect { clearHistory ->
                _state.update { it.copy(clearHistoryOnDelete = clearHistory) }
            }
        }
    }

    fun applyInitialQuery(listingQuery: String?) {
        if (
            listingQuery.isNullOrBlank() ||
            listingQuery == GetRemoteManga.QUERY_POPULAR ||
            listingQuery == GetRemoteManga.QUERY_LATEST
        ) {
            return
        }
        _state.update { current ->
            if (current.searchQuery == null) {
                current.copy(searchQuery = listingQuery)
            } else {
                current
            }
        }
    }

    fun refreshReadStatuses() {
        val entries = _state.value.snapshot.entries
        viewModelScope.launch {
            val readMap = manager.loadReadStatuses(entries)
            _state.update { it.copy(readInfoByUrl = readMap) }
        }
    }

    fun getColumnsPreference(orientation: Int): GridCells {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (isLandscape) {
            libraryPreferences.landscapeColumns
        } else {
            libraryPreferences.portraitColumns
        }.get()
        return if (columns == 0) GridCells.Adaptive(128.dp) else GridCells.Fixed(columns)
    }

    fun setSearchQuery(query: String?) {
        _state.update { it.copy(searchQuery = query) }
    }

    fun selectSource(sourceDirName: String?) {
        _state.update { it.copy(selectedSource = sourceDirName) }
    }

    fun selectReadFilter(filter: DownloadedReadFilter) {
        _state.update { it.copy(readFilter = filter) }
    }

    fun selectSortMode(mode: DownloadedSortMode) {
        _state.update { current ->
            when {
                mode == DownloadedSortMode.Random -> {
                    current.copy(
                        sortMode = DownloadedSortMode.Random,
                        shuffleSeed = Random.nextLong(),
                    )
                }
                current.sortMode == mode -> {
                    current.copy(sortAscending = !current.sortAscending)
                }
                else -> {
                    current.copy(
                        sortMode = mode,
                        sortAscending = mode == DownloadedSortMode.Title,
                    )
                }
            }
        }
    }

    fun enterSelectionMode() {
        _state.update { it.copy(selectionModeForced = true) }
    }

    fun toggleSelection(url: String) {
        _state.update { current ->
            val next = if (url in current.selectedUrls) {
                current.selectedUrls - url
            } else {
                current.selectedUrls + url
            }
            current.copy(
                selectedUrls = next,
                selectionModeForced = if (next.isEmpty()) false else current.selectionModeForced,
            )
        }
    }

    fun selectAllVisible() {
        _state.update { current ->
            val visibleUrls = current.filteredEntries.mapTo(HashSet()) { it.url }
            current.copy(selectedUrls = visibleUrls, selectionModeForced = visibleUrls.isNotEmpty())
        }
    }

    fun selectAllCompletedVisible() {
        _state.update { current ->
            val completedUrls = current.filteredEntries
                .filter { entry ->
                    current.readInfoByUrl[entry.url]?.status == DownloadedReadStatus.Completed
                }
                .mapTo(HashSet()) { it.url }
            current.copy(
                selectedUrls = completedUrls,
                selectionModeForced = completedUrls.isNotEmpty() || current.selectionModeForced,
            )
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selectedUrls = emptySet(), selectionModeForced = false) }
    }

    fun requestDeleteSingle(entry: CachedDownloadedManga) {
        _state.update { it.copy(dialog = DownloadedDialog.DeleteConfirm(listOf(entry))) }
    }

    fun requestDeleteSelected() {
        val current = _state.value
        val targets = current.snapshot.entries.filter { it.url in current.selectedUrls }
        if (targets.isNotEmpty()) {
            _state.update { it.copy(dialog = DownloadedDialog.DeleteConfirm(targets)) }
        }
    }

    fun confirmDelete(entries: List<CachedDownloadedManga>, clearHistory: Boolean) {
        _state.update { it.copy(dialog = null) }
        viewModelScope.launch {
            val deleted = manager.deleteEntries(entries, clearHistory = clearHistory)
            if (deleted.isNotEmpty()) {
                _state.update { current ->
                    val remainingSelected = current.selectedUrls - deleted
                    current.copy(
                        selectedUrls = remainingSelected,
                        selectionModeForced = if (remainingSelected.isEmpty()) false else current.selectionModeForced,
                    )
                }
                refreshReadStatuses()
            }
        }
    }

    fun openManga(entry: CachedDownloadedManga, onReady: (Long) -> Unit) {
        viewModelScope.launch {
            val dbManga = manager.ensureDbManga(entry)
            withContext(Dispatchers.Main) {
                onReady(dbManga.id)
            }
        }
    }

    fun openRandomManga(onReady: (Long) -> Unit, onEmpty: () -> Unit) {
        val candidates = _state.value.filteredEntries
        if (candidates.isEmpty()) {
            onEmpty()
            return
        }
        val picked = candidates[Random.nextInt(candidates.size)]
        openManga(picked, onReady)
    }

    fun scanIncremental() {
        manager.scanIncremental()
    }

    fun scanFull() {
        manager.scanFull()
    }

    fun analyzeStorageSizes() {
        manager.analyzeStorageSizes()
    }

    fun stopActiveTask() {
        manager.stopActiveTask()
    }

    fun openDuplicatesDialog() {
        val groups = manager.findDuplicateGroups(_state.value.snapshot.entries)
        _state.update { it.copy(dialog = DownloadedDialog.Duplicates(groups)) }
    }

    fun openTmpCleanupDialog() {
        _state.update { it.copy(dialog = DownloadedDialog.TmpCleanup(isLoading = true)) }
        viewModelScope.launch {
            val result = manager.scanResidualTmpAndEmpty()
            _state.update { current ->
                if (current.dialog is DownloadedDialog.TmpCleanup) {
                    current.copy(dialog = DownloadedDialog.TmpCleanup(isLoading = false, result = result))
                } else {
                    current
                }
            }
        }
    }

    fun confirmCleanupTmp(items: List<ResidualTmpEntry>) {
        _state.update { it.copy(dialog = null) }
        viewModelScope.launch {
            val _ = manager.cleanupResidualEntries(items)
        }
    }

    fun openCacheInfoDialog() {
        viewModelScope.launch {
            val status = manager.getIndexStatus()
            _state.update { it.copy(dialog = DownloadedDialog.CacheInfo(status)) }
        }
    }

    fun dismissDialog() {
        _state.update { it.copy(dialog = null) }
    }
}
