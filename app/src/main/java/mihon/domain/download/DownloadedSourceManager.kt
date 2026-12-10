package mihon.domain.download

import android.content.Context
import android.text.format.Formatter
import androidx.compose.runtime.Immutable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.domain.manga.model.toDomainManga
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.CachedDownloadedManga
import tachiyomi.source.local.DownloadedIndexSnapshot
import tachiyomi.source.local.DownloadedScanProgress
import tachiyomi.source.local.DownloadedSource
import tachiyomi.source.local.DownloadedTaskKind
import tachiyomi.source.local.ResidualTmpEntry
import tachiyomi.source.local.TmpCleanupScanResult
import java.text.Normalizer

enum class DownloadedReadStatus {
    Unread,
    Reading,
    Completed,
}

data class DownloadedReadInfo(
    val mangaId: Long,
    val status: DownloadedReadStatus,
    val readCount: Int,
    val unreadCount: Int,
    val isFavorite: Boolean,
)

data class DownloadedDuplicateGroup(
    val normalizedKey: String,
    val displayTitle: String,
    val entries: List<CachedDownloadedManga>,
)

@Immutable
data class SourceDownloadedLookup(
    val byDirName: Map<String, Int> = emptyMap(),
    val byTitle: Map<String, Int> = emptyMap(),
    val disallowNonAscii: Boolean = false,
) {
    fun getChapterCount(mangaTitle: String): Int {
        if (byDirName.isEmpty() && byTitle.isEmpty()) return 0
        val dirKey = DiskUtil.buildValidFilename(
            mangaTitle,
            disallowNonAscii = disallowNonAscii,
        ).lowercase()
        val titleKey = mangaTitle.trim().lowercase()
        return maxOf(
            byDirName[dirKey] ?: 0,
            byTitle[titleKey] ?: 0,
        )
    }

    companion object {
        val Empty = SourceDownloadedLookup()
    }
}

/**
 * Coordinates background streaming traversal, manual storage size analysis, tmp cleanup,
 * duplicate detection, read-status lookup, and single/batch deletion (with optional history cleanup)
 * for [DownloadedSource].
 */
@Inject
@SingleIn(AppScope::class)
class DownloadedSourceManager(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val downloadedSource: DownloadedSource,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val downloadCache: DownloadCache,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val networkToLocalManga: NetworkToLocalManga,
    private val removeHistory: RemoveHistory,
    private val updateChapter: UpdateChapter,
) {

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    val snapshotFlow: StateFlow<DownloadedIndexSnapshot>
        get() = downloadedSource.snapshotFlow

    private val _progress = MutableStateFlow(DownloadedScanProgress())
    val progress: StateFlow<DownloadedScanProgress> = _progress.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private val _clearHistoryOnDelete = MutableStateFlow(true)
    val clearHistoryOnDelete: StateFlow<Boolean> = _clearHistoryOnDelete.asStateFlow()

    private val taskLock = Any()

    @Volatile
    private var activeJob: Job? = null

    init {
        _clearHistoryOnDelete.value = prefs.getBoolean(KEY_CLEAR_HISTORY_ON_DELETE, true)
    }

    fun setClearHistoryOnDelete(enabled: Boolean) {
        _clearHistoryOnDelete.value = enabled
        prefs.edit().putBoolean(KEY_CLEAR_HISTORY_ON_DELETE, enabled).apply()
    }

    /**
     * Loads persisted cache from internal storage without kicking off any filesystem scan.
     */
    fun ensureCacheLoadedOnly() {
        appScope.launch(Dispatchers.IO) {
            val _ = downloadedSource.ensureCacheLoaded()
        }
    }

    /**
     * Loads persisted cache immediately; starts a background streaming scan automatically if
     * the cache has never been initialized or the storage directory changed.
     */
    fun ensureInitialized() {
        appScope.launch(Dispatchers.IO) {
            val _ = downloadedSource.ensureCacheLoaded()
            if (downloadedSource.needsInitialScan() && activeJob?.isActive != true) {
                scanIncremental(silentStart = true)
            }
        }
    }

    fun scanIncremental(silentStart: Boolean = false) {
        launchScanTask(fullScan = false, silentStart = silentStart)
    }

    fun scanFull() {
        launchScanTask(fullScan = true, silentStart = false)
    }

    fun analyzeStorageSizes() {
        val job = synchronized(taskLock) {
            if (activeJob?.isActive == true) {
                val _ = _events.tryEmit(context.getString(R.string.downloaded_source_task_already_running))
                return
            }
            appScope.launch(Dispatchers.IO) {
                try {
                    _progress.value = DownloadedScanProgress(
                        taskKind = DownloadedTaskKind.StorageAnalysis,
                        isRunning = true,
                    )
                    val summary = downloadedSource.analyzeStorageSizes { progress ->
                        _progress.value = progress
                    }
                    val sizeText = Formatter.formatShortFileSize(context, summary.totalSizeBytes)
                    val msg = if (summary.cancelled) {
                        context.getString(
                            R.string.downloaded_source_storage_analysis_stopped,
                            summary.analyzedCount,
                            sizeText,
                        )
                    } else {
                        context.getString(
                            R.string.downloaded_source_storage_analysis_done,
                            summary.analyzedCount,
                            sizeText,
                        )
                    }
                    _events.emit(msg)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Storage analysis failed" }
                    _events.emit(
                        context.getString(
                            R.string.downloaded_source_scan_error,
                            e.message ?: e.javaClass.simpleName,
                        ),
                    )
                } finally {
                    _progress.value = DownloadedScanProgress()
                }
            }.also { activeJob = it }
        }
        val _ = job
    }

    fun stopActiveTask() {
        synchronized(taskLock) {
            activeJob?.cancel()
        }
    }

    suspend fun getIndexStatus(): DownloadedIndexSnapshot {
        return downloadedSource.getIndexStatus()
    }

    suspend fun scanResidualTmpAndEmpty(): TmpCleanupScanResult {
        return downloadedSource.scanResidualTmpAndEmpty()
    }

    suspend fun cleanupResidualEntries(items: List<ResidualTmpEntry>): Boolean {
        return try {
            val summary = downloadedSource.cleanupResidualEntries(items)
            val sizeText = Formatter.formatShortFileSize(context, summary.freedBytes)
            _events.emit(
                context.getString(
                    R.string.downloaded_source_cleanup_done,
                    summary.deletedCount,
                    sizeText,
                ),
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to clean residual tmp entries" }
            _events.emit(
                context.getString(
                    R.string.downloaded_source_scan_error,
                    e.message ?: e.javaClass.simpleName,
                ),
            )
            false
        }
    }

    suspend fun ensureDbManga(entry: CachedDownloadedManga): Manga = withContext(Dispatchers.IO) {
        val existing = mangaRepository.getMangaByUrlAndSourceId(entry.url, DownloadedSource.ID)
        if (existing != null) {
            return@withContext existing
        }
        val smanga = SManga.create().apply {
            title = entry.title
            url = entry.url
            entry.coverUri?.let { thumbnail_url = it }
        }
        networkToLocalManga(smanga.toDomainManga(DownloadedSource.ID))
    }

    /**
     * Deletes one or more downloaded manga entries from disk, cancels any queued downloads for them,
     * removes them from the index cache, invalidates global [DownloadCache], and optionally clears
     * reading history and chapter read progress ONLY for the [DownloadedSource] manga record itself.
     */
    suspend fun deleteEntries(
        entries: Collection<CachedDownloadedManga>,
        clearHistory: Boolean,
    ): Set<String> = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext emptySet()
        setClearHistoryOnDelete(clearHistory)

        try {
            val urlPairs = entries.map { it.sourceDirName to it.mangaDirName }.toHashSet()
            val matchingQueued = downloadManager.queueState.value.filter { download ->
                val pair = downloadProvider.getSourceDirName(download.source) to
                    downloadProvider.getMangaDirName(download.manga.title)
                pair in urlPairs
            }
            if (matchingQueued.isNotEmpty()) {
                downloadManager.cancelQueuedDownloads(matchingQueued)
            }

            val deletedUrls = downloadedSource.deleteMangas(entries.map { it.url })

            if (clearHistory && deletedUrls.isNotEmpty()) {
                clearDownloadedSourceHistory(deletedUrls)
            }

            if (deletedUrls.isNotEmpty()) {
                val deletedPairs = entries
                    .filter { it.url in deletedUrls }
                    .map { it.sourceDirName to it.mangaDirName }
                downloadCache.removeMangaByDirNames(deletedPairs)
            }

            val msg = when {
                deletedUrls.isEmpty() -> {
                    context.getString(
                        R.string.downloaded_source_delete_failed,
                        entries.first().title,
                    )
                }
                entries.size == 1 -> {
                    context.getString(R.string.downloaded_source_deleted, entries.first().title)
                }
                else -> {
                    context.getString(R.string.downloaded_source_batch_deleted, deletedUrls.size)
                }
            }
            _events.emit(msg)
            deletedUrls
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to delete downloaded manga entries" }
            _events.emit(
                context.getString(
                    R.string.downloaded_source_delete_failed,
                    entries.first().title,
                ),
            )
            emptySet()
        }
    }

    /**
     * Loads read status and unread counts for [DownloadedSource] manga in a single batched DB lookup.
     */
    suspend fun loadReadStatuses(
        entries: List<CachedDownloadedManga>,
    ): Map<String, DownloadedReadInfo> = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext emptyMap()
        try {
            val readNonLibrary = mangaRepository.getReadMangaNotInLibrary()
                .filter { it.source == DownloadedSource.ID }
            val favoriteDownloaded = mangaRepository.getFavorites()
                .filter { it.source == DownloadedSource.ID }

            val trackedByUrl = LinkedHashMap<String, Manga>(readNonLibrary.size + favoriteDownloaded.size)
            readNonLibrary.forEach { trackedByUrl[it.url] = it }
            favoriteDownloaded.forEach { trackedByUrl[it.url] = it }
            if (trackedByUrl.isEmpty()) return@withContext emptyMap()

            val chaptersByMangaId = chapterRepository.getChaptersByMangaIds(
                trackedByUrl.values.map { it.id },
            )
            val entriesByUrl = entries.associateBy { it.url }

            buildMap(trackedByUrl.size) {
                for ((url, manga) in trackedByUrl) {
                    val chapters = chaptersByMangaId[manga.id].orEmpty()
                    val cachedChapters = entriesByUrl[url]?.chapterCount ?: 0
                    val totalChapters = maxOf(chapters.size, cachedChapters)
                    val readCount = chapters.count { it.read }
                    val hasProgress = readCount > 0 || chapters.any { it.lastPageRead > 0 }
                    val unreadCount = (totalChapters - readCount).coerceAtLeast(0)
                    val status = when {
                        totalChapters > 0 && readCount >= totalChapters -> DownloadedReadStatus.Completed
                        hasProgress -> DownloadedReadStatus.Reading
                        else -> DownloadedReadStatus.Unread
                    }
                    put(
                        url,
                        DownloadedReadInfo(
                            mangaId = manga.id,
                            status = status,
                            readCount = readCount,
                            unreadCount = unreadCount,
                            isFavorite = manga.favorite,
                        ),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to load read statuses for DownloadedSource" }
            emptyMap()
        }
    }

    fun findDuplicateGroups(entries: List<CachedDownloadedManga>): List<DownloadedDuplicateGroup> {
        return entries
            .groupBy { normalizeTitleForDuplicateCheck(it.title) }
            .filter { (key, list) -> key.length >= 2 && list.size >= 2 }
            .map { (key, list) ->
                val sorted = list.sortedWith(
                    compareByDescending<CachedDownloadedManga> { it.sizeBytes }
                        .thenByDescending { it.chapterCount }
                        .thenByDescending { it.lastModified },
                )
                DownloadedDuplicateGroup(
                    normalizedKey = key,
                    displayTitle = sorted.first().title,
                    entries = sorted,
                )
            }
            .sortedByDescending { it.entries.size }
    }

    private suspend fun clearDownloadedSourceHistory(urls: Set<String>) {
        for (url in urls) {
            try {
                val manga = mangaRepository.getMangaByUrlAndSourceId(url, DownloadedSource.ID) ?: continue
                removeHistory.await(manga.id)
                val chapters = chapterRepository.getChapterByMangaId(manga.id, applyScanlatorFilter = false)
                if (chapters.isNotEmpty()) {
                    val updates = chapters
                        .filter { it.read || it.lastPageRead != 0 }
                        .map { chapter ->
                            ChapterUpdate(chapter.id) {
                                read = false
                                lastPageRead = 0
                            }
                        }
                    if (updates.isNotEmpty()) {
                        updateChapter.awaitAll(updates)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed clearing DownloadedSource history for $url" }
            }
        }
    }

    private fun launchScanTask(fullScan: Boolean, silentStart: Boolean) {
        val job = synchronized(taskLock) {
            if (activeJob?.isActive == true) {
                if (!silentStart) {
                    val _ = _events.tryEmit(context.getString(R.string.downloaded_source_task_already_running))
                }
                return
            }
            appScope.launch(Dispatchers.IO) {
                try {
                    val taskKind = if (fullScan) {
                        DownloadedTaskKind.FullScan
                    } else {
                        DownloadedTaskKind.IncrementalScan
                    }
                    _progress.value = DownloadedScanProgress(
                        taskKind = taskKind,
                        isRunning = true,
                    )
                    if (!silentStart) {
                        _events.emit(context.getString(R.string.downloaded_source_scanning))
                    }

                    val summary = downloadedSource.scanStreaming(fullScan = fullScan) { progress ->
                        _progress.value = progress
                    }

                    val message = when {
                        summary.cancelled -> {
                            context.getString(R.string.downloaded_source_scan_stopped, summary.totalCount)
                        }
                        summary.isFullScan -> {
                            context.getString(R.string.downloaded_source_scan_full_done, summary.totalCount)
                        }
                        else -> {
                            context.getString(
                                R.string.downloaded_source_scan_incremental_done,
                                summary.addedCount,
                                summary.updatedCount,
                                summary.removedCount,
                                summary.skippedByWatermarkCount,
                                summary.totalCount,
                            )
                        }
                    }
                    _events.emit(message)

                    if (!summary.cancelled) {
                        val _ = downloadedSource.backfillMissingCovers { progress ->
                            _progress.value = progress
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to scan downloads directory" }
                    _events.emit(
                        context.getString(
                            R.string.downloaded_source_scan_error,
                            e.message ?: e.javaClass.simpleName,
                        ),
                    )
                } finally {
                    _progress.value = DownloadedScanProgress()
                }
            }.also { activeJob = it }
        }
        val _ = job
    }

    companion object {
        private const val PREFS_NAME = "downloaded_source_prefs"
        private const val KEY_CLEAR_HISTORY_ON_DELETE = "clear_history_on_delete"

        private val BRACKET_TAG_REGEX = Regex("""(\[[^\[\]]*]|\([^()]*\)|【[^【】]*】|（[^（）]*）)""")
        private val NON_WORD_REGEX = Regex("""[^\p{L}\p{N}]+""")

        internal fun normalizeTitleForDuplicateCheck(title: String): String {
            val nfkc = Normalizer.normalize(title, Normalizer.Form.NFKC).lowercase()
            val strippedBrackets = BRACKET_TAG_REGEX.replace(nfkc, " ")
            val strippedKey = NON_WORD_REGEX.replace(strippedBrackets, "")
            if (strippedKey.length >= 4) {
                return strippedKey
            }
            return NON_WORD_REGEX.replace(nfkc, "")
        }

        fun compactSourceLabel(sourceDirName: String): String {
            val idx = sourceDirName.lastIndexOf(" (")
            return if (idx > 0 && sourceDirName.endsWith(')')) {
                sourceDirName.substring(0, idx)
            } else {
                sourceDirName
            }
        }
    }
}
