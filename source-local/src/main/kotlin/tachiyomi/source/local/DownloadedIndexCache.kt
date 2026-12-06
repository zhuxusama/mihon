package tachiyomi.source.local

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import logcat.LogPriority
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class CachedDownloadedManga(
    val url: String,
    val sourceDirName: String,
    val mangaDirName: String,
    val title: String,
    val coverUri: String?,
    val lastModified: Long,
    val chapterCount: Int,
    val sizeBytes: Long = UNKNOWN_SIZE,
    val coverChecked: Boolean = true,
) {
    companion object {
        const val UNKNOWN_SIZE = -1L
    }
}

data class DownloadedIndexSnapshot(
    val baseDirUri: String? = null,
    val baseDisplayPath: String? = null,
    val watermarkTimestamp: Long = 0L,
    val lastScanAt: Long = 0L,
    val entries: List<CachedDownloadedManga> = emptyList(),
)

data class DownloadedScanSummary(
    val isFullScan: Boolean,
    val totalCount: Int,
    val addedCount: Int,
    val updatedCount: Int,
    val removedCount: Int,
    val skippedByWatermarkCount: Int,
    val errorCount: Int,
    val watermarkTimestamp: Long,
    val cancelled: Boolean = false,
)

enum class DownloadedTaskKind {
    None,
    IncrementalScan,
    FullScan,
    CoverBackfill,
    StorageAnalysis,
    CleanupTmp,
}

data class DownloadedScanProgress(
    val taskKind: DownloadedTaskKind = DownloadedTaskKind.None,
    val isRunning: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0,
    val skippedByWatermark: Int = 0,
    val currentSourceName: String? = null,
)

data class StorageAnalysisSummary(
    val analyzedCount: Int,
    val totalCount: Int,
    val totalSizeBytes: Long,
    val cancelled: Boolean = false,
)

data class ResidualTmpEntry(
    val displayName: String,
    val sourceDirName: String,
    val isEmptyDir: Boolean,
    val sizeBytes: Long,
    val entry: FastChildEntry,
)

data class TmpCleanupScanResult(
    val items: List<ResidualTmpEntry>,
    val totalSizeBytes: Long,
)

data class TmpCleanupSummary(
    val deletedCount: Int,
    val freedBytes: Long,
)

typealias FastDownloadedMangaInspector = suspend (
    root: FastDownloadsScanner.RootHandle,
    sourceDirName: String,
    mangaDir: FastChildEntry,
) -> CachedDownloadedManga?

typealias CbzCoverBackfiller = suspend (
    root: FastDownloadsScanner.RootHandle,
    entry: CachedDownloadedManga,
    targetCacheFile: File,
) -> String?

/**
 * Everything-inspired persistent streaming index cache with watermark support for [DownloadedSource].
 *
 * - Reads directly from memory/disk cache for instant browsing, search, source filtering, and sorting.
 * - Uses [FastDownloadsScanner] single-projection batched SAF/File queries with bounded parallelism.
 * - Streams live updates to [snapshotFlow] while scanning ("边遍历边展示") and checkpoints to disk
 *   periodically so interrupted scans resume cleanly.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadedIndexCache(
    private val context: Context,
    private val storageManager: StorageManager,
    private val scanner: FastDownloadsScanner,
) {

    private val mutex = Mutex()
    private val snapshotWriteLock = Any()

    private val _snapshotFlow = MutableStateFlow(DownloadedIndexSnapshot())
    val snapshotFlow: StateFlow<DownloadedIndexSnapshot> = _snapshotFlow.asStateFlow()

    @Volatile
    private var diskLoaded = false

    private val cacheFileV2: File
        get() = File(context.cacheDir, CACHE_FILE_NAME_V2)

    private val legacyCacheFileV1: File
        get() = File(context.cacheDir, CACHE_FILE_NAME_V1)

    val coverCacheDir: File
        get() = File(context.cacheDir, COVER_CACHE_DIR_NAME).apply { mkdirs() }

    fun internalCoverFileFor(mangaUrl: String): File {
        return File(coverCacheDir, "${Hash.md5(mangaUrl)}.jpg")
    }

    /**
     * Loads persisted cache from disk if not yet loaded, without performing any filesystem traversal.
     */
    suspend fun ensureLoaded(): DownloadedIndexSnapshot = withContext(Dispatchers.IO) {
        if (diskLoaded) {
            return@withContext _snapshotFlow.value
        }
        mutex.withLock {
            if (!diskLoaded) {
                val loaded = readFromDisk()
                if (loaded != null) {
                    _snapshotFlow.value = loaded
                }
                diskLoaded = true
            }
            _snapshotFlow.value
        }
    }

    /**
     * Returns whether the current cached snapshot is stale or uninitialized for the active downloads directory.
     */
    suspend fun needsInitialScan(): Boolean = withContext(Dispatchers.IO) {
        val loaded = ensureLoaded()
        val currentBaseUri = storageManager.getDownloadsDirectory()?.uri?.toString()
        loaded.lastScanAt <= 0L || loaded.baseDirUri != currentBaseUri
    }

    suspend fun getOrInitSnapshot(
        inspectManga: FastDownloadedMangaInspector,
    ): DownloadedIndexSnapshot = withContext(Dispatchers.IO) {
        val currentBaseDir = storageManager.getDownloadsDirectory()
        val currentBaseUri = currentBaseDir?.uri?.toString()
        val loaded = ensureLoaded()

        if (loaded.lastScanAt > 0L && loaded.baseDirUri == currentBaseUri) {
            return@withContext loaded
        }

        val _ = scanStreaming(
            fullScan = true,
            inspectManga = inspectManga,
            onProgress = {},
        )
        _snapshotFlow.value
    }

    suspend fun getCurrentStatus(): DownloadedIndexSnapshot = withContext(Dispatchers.IO) {
        val current = ensureLoaded()
        val downloadsDir = storageManager.getDownloadsDirectory()
        val displayPath = downloadsDir?.displayablePath ?: current.baseDisplayPath
        if (displayPath != current.baseDisplayPath) {
            current.copy(baseDisplayPath = displayPath)
        } else {
            current
        }
    }

    suspend fun scanStreaming(
        fullScan: Boolean,
        inspectManga: FastDownloadedMangaInspector,
        onProgress: (DownloadedScanProgress) -> Unit,
    ): DownloadedScanSummary = withContext(Dispatchers.IO) {
        val _ = ensureLoaded()
        mutex.withLock {
            scanLocked(
                downloadsDir = storageManager.getDownloadsDirectory(),
                fullScan = fullScan,
                inspectManga = inspectManga,
                onProgress = onProgress,
            )
        }
    }

    /**
     * Stage 2 background cover backfill for archive-only (e.g. `.cbz`) manga that have no `cover.*` file.
     * Extracts thumbnails exclusively into internal app cache ([coverCacheDir]), performing zero SAF writes.
     */
    suspend fun backfillMissingCovers(
        backfillCover: CbzCoverBackfiller,
        onProgress: (DownloadedScanProgress) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        val _ = ensureLoaded()
        val downloadsDir = storageManager.getDownloadsDirectory() ?: return@withContext 0
        val currentBaseUri = downloadsDir.uri.toString()

        val targets = _snapshotFlow.value.let { snap ->
            if (snap.baseDirUri != currentBaseUri) return@withContext 0
            snap.entries.filter { !it.coverChecked && it.coverUri.isNullOrBlank() }
        }
        if (targets.isEmpty()) return@withContext 0

        val root = scanner.openRoot(downloadsDir)
        val total = targets.size
        val processed = AtomicInteger(0)
        val updatedCount = AtomicInteger(0)
        val updatedByUrl = ConcurrentHashMap<String, CachedDownloadedManga>()
        val lastFlushAt = AtomicLong(System.currentTimeMillis())
        val dirtySinceFlush = AtomicInteger(0)
        val semaphore = Semaphore(COVER_BACKFILL_PARALLELISM)

        onProgress(
            DownloadedScanProgress(
                taskKind = DownloadedTaskKind.CoverBackfill,
                isRunning = true,
                processed = 0,
                total = total,
            ),
        )

        fun applyUpdates(persist: Boolean) {
            if (updatedByUrl.isEmpty()) return
            val delta = HashMap(updatedByUrl)
            updatedByUrl.clear()
            synchronized(snapshotWriteLock) {
                val cur = _snapshotFlow.value
                if (cur.baseDirUri != currentBaseUri) return
                val merged = cur.entries.map { entry -> delta[entry.url] ?: entry }
                val next = cur.copy(entries = merged)
                _snapshotFlow.value = next
                if (persist) {
                    writeToDisk(next)
                }
            }
        }

        try {
            coroutineScope {
                targets.forEach { entry ->
                    launch(Dispatchers.IO) {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val targetFile = internalCoverFileFor(entry.url)
                            val coverUri = try {
                                if (targetFile.exists() && targetFile.length() > 0L) {
                                    Uri.fromFile(targetFile).toString()
                                } else {
                                    backfillCover(root, entry, targetFile)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                logcat(LogPriority.WARN, e) { "Cover backfill failed for ${entry.url}" }
                                null
                            }

                            updatedByUrl[entry.url] = entry.copy(
                                coverUri = coverUri ?: entry.coverUri,
                                coverChecked = true,
                            )
                            if (coverUri != null) {
                                val _ = updatedCount.incrementAndGet()
                            }

                            val done = processed.incrementAndGet()
                            val dirty = dirtySinceFlush.incrementAndGet()
                            val now = System.currentTimeMillis()
                            if (dirty >= COVER_FLUSH_BATCH || now - lastFlushAt.get() >= STREAM_FLUSH_INTERVAL_MS) {
                                lastFlushAt.set(now)
                                dirtySinceFlush.set(0)
                                applyUpdates(persist = done % CHECKPOINT_INTERVAL == 0)
                                onProgress(
                                    DownloadedScanProgress(
                                        taskKind = DownloadedTaskKind.CoverBackfill,
                                        isRunning = true,
                                        processed = done,
                                        total = total,
                                        currentSourceName = entry.sourceDirName,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                applyUpdates(persist = true)
            }
        }

        updatedCount.get()
    }

    /**
     * Fast single-manga upsert called automatically when a chapter finishes downloading.
     */
    suspend fun upsertSingleManga(
        sourceDirName: String,
        mangaDirName: String,
        inspectManga: FastDownloadedMangaInspector,
    ) = withContext(Dispatchers.IO) {
        val _ = ensureLoaded()
        val downloadsDir = storageManager.getDownloadsDirectory() ?: return@withContext
        val currentBaseUri = downloadsDir.uri.toString()
        val root = scanner.openRoot(downloadsDir)
        val sourceEntry = scanner.findChild(root, null, sourceDirName)?.takeIf { it.isDirectory }
            ?: return@withContext
        val mangaEntry = scanner.findChild(root, sourceEntry, mangaDirName)?.takeIf { it.isDirectory }
            ?: return@withContext

        val inspected = try {
            inspectManga(root, sourceDirName, mangaEntry)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Failed to upsert downloaded manga $sourceDirName/$mangaDirName" }
            null
        } ?: return@withContext

        val now = System.currentTimeMillis()
        synchronized(snapshotWriteLock) {
            val current = _snapshotFlow.value
            val baseEntries = if (current.baseDirUri == currentBaseUri) current.entries else emptyList()
            val updatedEntries = baseEntries.filterNot { it.url == inspected.url } + inspected
            val next = current.copy(
                baseDirUri = currentBaseUri,
                baseDisplayPath = downloadsDir.displayablePath,
                watermarkTimestamp = maxOf(current.watermarkTimestamp, inspected.lastModified, now),
                lastScanAt = if (current.lastScanAt > 0L) current.lastScanAt else now,
                entries = updatedEntries,
            )
            _snapshotFlow.value = next
            writeToDisk(next)
        }
    }

    suspend fun removeEntries(mangaUrls: Collection<String>) = withContext(Dispatchers.IO) {
        if (mangaUrls.isEmpty()) return@withContext
        val urlSet = mangaUrls.toHashSet()
        val _ = ensureLoaded()

        for (url in urlSet) {
            val coverFile = internalCoverFileFor(url)
            if (coverFile.exists()) {
                val _ = coverFile.delete()
            }
        }

        synchronized(snapshotWriteLock) {
            val current = _snapshotFlow.value
            val updated = current.copy(entries = current.entries.filterNot { it.url in urlSet })
            _snapshotFlow.value = updated
            writeToDisk(updated)
        }
    }

    suspend fun removeEntry(mangaUrl: String) {
        removeEntries(listOf(mangaUrl))
    }

    /**
     * Manual storage size analysis using batched SAF/File queries.
     * Streams calculated byte sizes into [snapshotFlow] and checkpoints to disk.
     */
    suspend fun analyzeStorageSizes(
        onProgress: (DownloadedScanProgress) -> Unit,
    ): StorageAnalysisSummary = withContext(Dispatchers.IO) {
        val _ = ensureLoaded()
        mutex.withLock {
            val downloadsDir = storageManager.getDownloadsDirectory()
                ?: return@withContext StorageAnalysisSummary(0, 0, 0L)
            val currentBaseUri = downloadsDir.uri.toString()
            val snapshot = _snapshotFlow.value
            if (snapshot.entries.isEmpty()) {
                return@withContext StorageAnalysisSummary(0, 0, 0L)
            }

            val root = scanner.openRoot(downloadsDir)
            val discoveredByUrl = discoverMangaEntries(root).associateBy { "${it.first}/${it.second.name}" }
            val allEntries = snapshot.entries
            val missingSizeEntries = allEntries.filter { it.sizeBytes < 0L }
            val entries = if (missingSizeEntries.isNotEmpty()) missingSizeEntries else allEntries
            val total = entries.size
            val sizesByUrl = ConcurrentHashMap<String, Long>(allEntries.size)
            allEntries.forEach { if (it.sizeBytes >= 0L) sizesByUrl[it.url] = it.sizeBytes }

            val processed = AtomicInteger(0)
            val analyzedCount = AtomicInteger(0)
            val dirtyCount = AtomicInteger(0)
            val lastFlushAt = AtomicLong(System.currentTimeMillis())
            val semaphore = Semaphore(SCAN_PARALLELISM)
            var cancelled = false

            onProgress(
                DownloadedScanProgress(
                    taskKind = DownloadedTaskKind.StorageAnalysis,
                    isRunning = true,
                    processed = 0,
                    total = total,
                ),
            )

            fun flushSizes(persist: Boolean) {
                synchronized(snapshotWriteLock) {
                    val cur = _snapshotFlow.value
                    if (cur.baseDirUri != currentBaseUri) return
                    val merged = cur.entries.map { entry ->
                        val size = sizesByUrl[entry.url]
                        if (size != null && size != entry.sizeBytes) entry.copy(sizeBytes = size) else entry
                    }
                    val next = cur.copy(entries = merged)
                    _snapshotFlow.value = next
                    if (persist) {
                        writeToDisk(next)
                    }
                }
            }

            try {
                coroutineScope {
                    entries.forEach { entry ->
                        launch(Dispatchers.IO) {
                            semaphore.withPermit {
                                currentCoroutineContext().ensureActive()
                                val diskPair = discoveredByUrl[entry.url]
                                if (diskPair != null) {
                                    val size = try {
                                        scanner.computeSizeBytes(root, diskPair.second)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        logcat(LogPriority.WARN, e) { "Size analysis failed for ${entry.url}" }
                                        entry.sizeBytes
                                    }
                                    if (size >= 0L) {
                                        sizesByUrl[entry.url] = size
                                        val _ = analyzedCount.incrementAndGet()
                                    }
                                }

                                val done = processed.incrementAndGet()
                                val dirty = dirtyCount.incrementAndGet()
                                val now = System.currentTimeMillis()
                                if (dirty >= SIZE_FLUSH_BATCH || now - lastFlushAt.get() >= STREAM_FLUSH_INTERVAL_MS) {
                                    lastFlushAt.set(now)
                                    dirtyCount.set(0)
                                    flushSizes(persist = done % CHECKPOINT_INTERVAL == 0)
                                    onProgress(
                                        DownloadedScanProgress(
                                            taskKind = DownloadedTaskKind.StorageAnalysis,
                                            isRunning = true,
                                            processed = done,
                                            total = total,
                                            currentSourceName = entry.sourceDirName,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                cancelled = true
            } finally {
                withContext(NonCancellable) {
                    flushSizes(persist = true)
                }
            }

            val totalBytes = _snapshotFlow.value.entries.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            StorageAnalysisSummary(
                analyzedCount = analyzedCount.get(),
                totalCount = total,
                totalSizeBytes = totalBytes,
                cancelled = cancelled,
            )
        }
    }

    /**
     * Scans `downloads/` for residual `*_tmp` folders/files and empty manga folders.
     */
    suspend fun scanResidualTmpAndEmpty(): TmpCleanupScanResult = withContext(Dispatchers.IO) {
        val downloadsDir = storageManager.getDownloadsDirectory()
            ?: return@withContext TmpCleanupScanResult(emptyList(), 0L)
        val root = scanner.openRoot(downloadsDir)
        val sourceEntries = scanner.listRootChildren(root)
            .filter { it.isDirectory && it.name.isNotBlank() && !it.name.startsWith('.') }

        val items = mutableListOf<ResidualTmpEntry>()
        for (sourceDir in sourceEntries) {
            currentCoroutineContext().ensureActive()
            if (sourceDir.name.endsWith(TMP_SUFFIX)) {
                val size = scanner.computeSizeBytes(root, sourceDir)
                items.add(
                    ResidualTmpEntry(
                        displayName = sourceDir.name,
                        sourceDirName = sourceDir.name,
                        isEmptyDir = false,
                        sizeBytes = size,
                        entry = sourceDir,
                    ),
                )
                continue
            }

            val children = scanner.listChildren(root, sourceDir)
            if (children.none { !it.name.startsWith('.') }) {
                items.add(
                    ResidualTmpEntry(
                        displayName = sourceDir.name,
                        sourceDirName = sourceDir.name,
                        isEmptyDir = true,
                        sizeBytes = 0L,
                        entry = sourceDir,
                    ),
                )
                continue
            }

            for (mangaChild in children) {
                currentCoroutineContext().ensureActive()
                if (mangaChild.name.startsWith('.')) continue
                if (mangaChild.name.endsWith(TMP_SUFFIX)) {
                    val size = scanner.computeSizeBytes(root, mangaChild)
                    items.add(
                        ResidualTmpEntry(
                            displayName = "${sourceDir.name}/${mangaChild.name}",
                            sourceDirName = sourceDir.name,
                            isEmptyDir = false,
                            sizeBytes = size,
                            entry = mangaChild,
                        ),
                    )
                    continue
                }
                if (!mangaChild.isDirectory) continue

                val mangaContents = scanner.listChildren(root, mangaChild)
                var hasCompletedChapter = false
                var hasTmp = false
                for (item in mangaContents) {
                    if (item.name.startsWith('.')) continue
                    if (item.name.endsWith(TMP_SUFFIX)) {
                        hasTmp = true
                        val size = scanner.computeSizeBytes(root, item)
                        items.add(
                            ResidualTmpEntry(
                                displayName = "${mangaChild.name}/${item.name}",
                                sourceDirName = sourceDir.name,
                                isEmptyDir = false,
                                sizeBytes = size,
                                entry = item,
                            ),
                        )
                    } else if (
                        item.isDirectory ||
                        FastDownloadsScanner.isArchiveFileName(item.name) ||
                        FastDownloadsScanner.isEpubFileName(item.name)
                    ) {
                        hasCompletedChapter = true
                    }
                }

                if (!hasCompletedChapter && !hasTmp) {
                    val size = scanner.computeSizeBytes(root, mangaChild)
                    items.add(
                        ResidualTmpEntry(
                            displayName = "${sourceDir.name}/${mangaChild.name}",
                            sourceDirName = sourceDir.name,
                            isEmptyDir = true,
                            sizeBytes = size,
                            entry = mangaChild,
                        ),
                    )
                }
            }
        }

        val sorted = items.sortedByDescending { it.sizeBytes }
        TmpCleanupScanResult(
            items = sorted,
            totalSizeBytes = sorted.sumOf { it.sizeBytes },
        )
    }

    suspend fun cleanupResidualEntries(items: List<ResidualTmpEntry>): TmpCleanupSummary = withContext(Dispatchers.IO) {
        var deletedCount = 0
        var freedBytes = 0L
        for (item in items) {
            currentCoroutineContext().ensureActive()
            if (scanner.deleteEntry(item.entry)) {
                deletedCount++
                freedBytes += item.sizeBytes
            }
        }
        TmpCleanupSummary(deletedCount = deletedCount, freedBytes = freedBytes)
    }

    private suspend fun scanLocked(
        downloadsDir: UniFile?,
        fullScan: Boolean,
        inspectManga: FastDownloadedMangaInspector,
        onProgress: (DownloadedScanProgress) -> Unit,
    ): DownloadedScanSummary {
        val currentBaseUri = downloadsDir?.uri?.toString()
        val currentDisplayPath = downloadsDir?.displayablePath
        val now = System.currentTimeMillis()
        val previous = _snapshotFlow.value
        val incrementalBase = previous.takeIf {
            !fullScan && it.lastScanAt > 0L && it.baseDirUri == currentBaseUri
        }
        val canUseIncremental = incrementalBase != null
        val effectiveFullScan = !canUseIncremental
        val taskKind = if (effectiveFullScan) DownloadedTaskKind.FullScan else DownloadedTaskKind.IncrementalScan
        val watermark = incrementalBase?.watermarkTimestamp ?: 0L
        val existingByUrl = previous.takeIf { it.baseDirUri == currentBaseUri }
            ?.entries
            ?.associateBy { it.url }
            .orEmpty()

        if (downloadsDir == null) {
            val emptySnapshot = DownloadedIndexSnapshot(
                baseDirUri = null,
                baseDisplayPath = null,
                watermarkTimestamp = now,
                lastScanAt = now,
                entries = emptyList(),
            )
            synchronized(snapshotWriteLock) {
                _snapshotFlow.value = emptySnapshot
                writeToDisk(emptySnapshot)
            }
            return DownloadedScanSummary(
                isFullScan = effectiveFullScan,
                totalCount = 0,
                addedCount = 0,
                updatedCount = 0,
                removedCount = previous.entries.size,
                skippedByWatermarkCount = 0,
                errorCount = 0,
                watermarkTimestamp = now,
            )
        }

        onProgress(
            DownloadedScanProgress(
                taskKind = taskKind,
                isRunning = true,
                processed = 0,
                total = 0,
            ),
        )

        val root = scanner.openRoot(downloadsDir)
        val discoveredDirs = discoverMangaEntries(root)
        val totalDirs = discoveredDirs.size

        val resultByUrl = ConcurrentHashMap<String, CachedDownloadedManga>(totalDirs)
        val seenUrls = HashSet<String>(totalDirs)
        val toInspect = ArrayList<Pair<String, FastChildEntry>>(totalDirs)

        val skippedCount = AtomicInteger(0)
        val addedCount = AtomicInteger(0)
        val updatedCount = AtomicInteger(0)
        val errorCount = AtomicInteger(0)
        val maxObservedModified = AtomicLong(watermark)

        for ((sourceDirName, mangaDir) in discoveredDirs) {
            val url = "$sourceDirName/${mangaDir.name}"
            if (!seenUrls.add(url)) continue

            val dirModified = mangaDir.lastModified
            val _ = maxObservedModified.accumulateAndGet(dirModified, ::maxOf)

            val cached = existingByUrl[url]
            val watermarkMatched = if (watermark > 0L) {
                dirModified <= watermark && dirModified == cached?.lastModified
            } else {
                dirModified > 0L && dirModified == cached?.lastModified
            }
            val coverValid = cached?.let { isCachedCoverStillUsable(it) } ?: false

            if (canUseIncremental && cached != null && watermarkMatched && cached.coverChecked && coverValid) {
                resultByUrl[url] = cached
                val _ = skippedCount.incrementAndGet()
            } else {
                toInspect.add(sourceDirName to mangaDir)
            }
        }

        val initialProcessed = skippedCount.get()
        if (resultByUrl.isNotEmpty() || toInspect.isEmpty()) {
            publishLiveSnapshot(
                baseDirUri = currentBaseUri,
                baseDisplayPath = currentDisplayPath,
                watermarkTimestamp = watermark,
                lastScanAt = maxOf(previous.lastScanAt, now),
                entries = resultByUrl.values.toList(),
                persist = false,
            )
        }

        onProgress(
            DownloadedScanProgress(
                taskKind = taskKind,
                isRunning = true,
                processed = initialProcessed,
                total = totalDirs,
                skippedByWatermark = initialProcessed,
            ),
        )

        val processedCount = AtomicInteger(initialProcessed)
        val inspectedCount = AtomicInteger(0)
        val dirtyCount = AtomicInteger(0)
        val lastFlushAt = AtomicLong(System.currentTimeMillis())
        val semaphore = Semaphore(SCAN_PARALLELISM)
        var cancelled = false

        try {
            coroutineScope {
                toInspect.forEach { (sourceDirName, mangaDir) ->
                    launch(Dispatchers.IO) {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val url = "$sourceDirName/${mangaDir.name}"
                            val cached = existingByUrl[url]
                            val inspected = try {
                                inspectManga(root, sourceDirName, mangaDir)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                val _ = errorCount.incrementAndGet()
                                logcat(LogPriority.WARN, e) { "Error inspecting downloaded manga: $url" }
                                null
                            }

                            if (inspected != null) {
                                val merged = mergeWithExistingMetadata(inspected, cached)
                                val _ = maxObservedModified.accumulateAndGet(merged.lastModified, ::maxOf)
                                resultByUrl[url] = merged
                                if (cached == null) {
                                    val _ = addedCount.incrementAndGet()
                                } else {
                                    val _ = updatedCount.incrementAndGet()
                                }
                            }

                            val done = processedCount.incrementAndGet()
                            val inspectedNow = inspectedCount.incrementAndGet()
                            val dirty = dirtyCount.incrementAndGet()
                            val nowMs = System.currentTimeMillis()
                            if (dirty >= STREAM_FLUSH_BATCH || nowMs - lastFlushAt.get() >= STREAM_FLUSH_INTERVAL_MS) {
                                lastFlushAt.set(nowMs)
                                dirtyCount.set(0)
                                val shouldPersist = inspectedNow % CHECKPOINT_INTERVAL < STREAM_FLUSH_BATCH
                                publishLiveSnapshot(
                                    baseDirUri = currentBaseUri,
                                    baseDisplayPath = currentDisplayPath,
                                    watermarkTimestamp = watermark,
                                    lastScanAt = nowMs,
                                    entries = resultByUrl.values.toList(),
                                    persist = shouldPersist,
                                )
                                onProgress(
                                    DownloadedScanProgress(
                                        taskKind = taskKind,
                                        isRunning = true,
                                        processed = done,
                                        total = totalDirs,
                                        skippedByWatermark = initialProcessed,
                                        currentSourceName = sourceDirName,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        } catch (_: CancellationException) {
            cancelled = true
        }

        val finalEntries = resultByUrl.values.toList()
        val finalNow = System.currentTimeMillis()
        // Only advance the watermark when the scan finishes cleanly; keep previous watermark on cancel so resume works.
        val finalWatermark = if (cancelled) {
            watermark
        } else {
            maxOf(maxObservedModified.get(), finalNow)
        }

        withContext(NonCancellable) {
            publishLiveSnapshot(
                baseDirUri = currentBaseUri,
                baseDisplayPath = currentDisplayPath,
                watermarkTimestamp = finalWatermark,
                lastScanAt = finalNow,
                entries = finalEntries,
                persist = true,
            )
        }

        val removedCount = if (cancelled) {
            0
        } else if (canUseIncremental) {
            existingByUrl.keys.count { it !in seenUrls }
        } else {
            val prevUrls = previous.entries.mapTo(HashSet()) { it.url }
            val newUrls = finalEntries.mapTo(HashSet()) { it.url }
            prevUrls.count { it !in newUrls }
        }

        return DownloadedScanSummary(
            isFullScan = effectiveFullScan,
            totalCount = finalEntries.size,
            addedCount = addedCount.get(),
            updatedCount = updatedCount.get(),
            removedCount = removedCount,
            skippedByWatermarkCount = skippedCount.get(),
            errorCount = errorCount.get(),
            watermarkTimestamp = finalWatermark,
            cancelled = cancelled,
        )
    }

    private suspend fun discoverMangaEntries(
        root: FastDownloadsScanner.RootHandle,
    ): List<Pair<String, FastChildEntry>> {
        val sourceDirs = scanner.listRootChildren(root)
            .filter {
                it.isDirectory &&
                    it.name.isNotBlank() &&
                    !it.name.startsWith('.') &&
                    !it.name.endsWith(TMP_SUFFIX)
            }

        if (sourceDirs.isEmpty()) return emptyList()

        return coroutineScope {
            sourceDirs.map { sourceDir ->
                async(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    val sourceDirName = sourceDir.name
                    scanner.listChildren(root, sourceDir)
                        .filter {
                            it.isDirectory &&
                                it.name.isNotBlank() &&
                                !it.name.startsWith('.') &&
                                !it.name.endsWith(TMP_SUFFIX)
                        }
                        .map { mangaDir -> sourceDirName to mangaDir }
                }
            }.awaitAll().flatten()
        }
    }

    private fun mergeWithExistingMetadata(
        inspected: CachedDownloadedManga,
        cached: CachedDownloadedManga?,
    ): CachedDownloadedManga {
        if (cached == null) return inspected
        val sameModified = inspected.lastModified == cached.lastModified
        val preservedSize = if (sameModified && cached.sizeBytes >= 0L) {
            cached.sizeBytes
        } else {
            inspected.sizeBytes
        }
        val preservedCover = inspected.coverUri
            ?: cached.coverUri?.takeIf { sameModified && isCachedCoverStillUsable(cached) }
        val coverChecked = inspected.coverChecked || (preservedCover != null)
        return inspected.copy(
            coverUri = preservedCover,
            sizeBytes = preservedSize,
            coverChecked = coverChecked,
        )
    }

    private fun isCachedCoverStillUsable(entry: CachedDownloadedManga): Boolean {
        val uri = entry.coverUri ?: return true
        if (!uri.startsWith("file://")) return true
        val path = uri.substringAfter("file://")
        return File(path).let { it.exists() && it.length() > 0L }
    }

    private fun publishLiveSnapshot(
        baseDirUri: String?,
        baseDisplayPath: String?,
        watermarkTimestamp: Long,
        lastScanAt: Long,
        entries: List<CachedDownloadedManga>,
        persist: Boolean,
    ) {
        val snapshot = DownloadedIndexSnapshot(
            baseDirUri = baseDirUri,
            baseDisplayPath = baseDisplayPath,
            watermarkTimestamp = watermarkTimestamp,
            lastScanAt = lastScanAt,
            entries = entries,
        )
        synchronized(snapshotWriteLock) {
            _snapshotFlow.value = snapshot
            if (persist) {
                writeToDisk(snapshot)
            }
        }
    }

    private fun readFromDisk(): DownloadedIndexSnapshot? {
        val file = when {
            cacheFileV2.exists() -> cacheFileV2
            legacyCacheFileV1.exists() -> legacyCacheFileV1
            else -> return null
        }
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val version = root.optInt(KEY_VERSION, 0)
            if (version !in 1..CACHE_VERSION) return null
            val baseDirUri = root.optString(KEY_BASE_DIR_URI, "").takeIf { it.isNotEmpty() }
            val baseDisplayPath = root.optString(KEY_BASE_DISPLAY_PATH, "").takeIf { it.isNotEmpty() }
            val watermark = root.optLong(KEY_WATERMARK, 0L)
            val lastScanAt = root.optLong(KEY_LAST_SCAN_AT, 0L)
            val array = root.optJSONArray(KEY_ENTRIES) ?: JSONArray()
            val entries = buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val url = item.optString(KEY_URL, "")
                    val sourceDirName = item.optString(KEY_SOURCE_DIR, "")
                    val mangaDirName = item.optString(KEY_MANGA_DIR, "")
                    if (url.isEmpty() || sourceDirName.isEmpty() || mangaDirName.isEmpty()) continue
                    val coverUri = item.optString(KEY_COVER_URI, "").takeIf { it.isNotEmpty() }
                    add(
                        CachedDownloadedManga(
                            url = url,
                            sourceDirName = sourceDirName,
                            mangaDirName = mangaDirName,
                            title = item.optString(KEY_TITLE, mangaDirName).ifBlank { mangaDirName },
                            coverUri = coverUri,
                            lastModified = item.optLong(KEY_LAST_MODIFIED, 0L),
                            chapterCount = item.optInt(KEY_CHAPTER_COUNT, 0),
                            sizeBytes = item.optLong(KEY_SIZE_BYTES, CachedDownloadedManga.UNKNOWN_SIZE),
                            coverChecked = item.optBoolean(KEY_COVER_CHECKED, coverUri != null),
                        ),
                    )
                }
            }
            DownloadedIndexSnapshot(
                baseDirUri = baseDirUri,
                baseDisplayPath = baseDisplayPath,
                watermarkTimestamp = watermark,
                lastScanAt = lastScanAt,
                entries = entries,
            )
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to read downloaded source index cache" }
            null
        }
    }

    private fun writeToDisk(snapshot: DownloadedIndexSnapshot) {
        try {
            val array = JSONArray()
            snapshot.entries.forEach { entry ->
                val obj = JSONObject()
                obj.put(KEY_URL, entry.url)
                obj.put(KEY_SOURCE_DIR, entry.sourceDirName)
                obj.put(KEY_MANGA_DIR, entry.mangaDirName)
                obj.put(KEY_TITLE, entry.title)
                obj.put(KEY_COVER_URI, entry.coverUri.orEmpty())
                obj.put(KEY_LAST_MODIFIED, entry.lastModified)
                obj.put(KEY_CHAPTER_COUNT, entry.chapterCount)
                obj.put(KEY_SIZE_BYTES, entry.sizeBytes)
                obj.put(KEY_COVER_CHECKED, entry.coverChecked)
                array.put(obj)
            }
            val root = JSONObject()
            root.put(KEY_VERSION, CACHE_VERSION)
            root.put(KEY_BASE_DIR_URI, snapshot.baseDirUri.orEmpty())
            root.put(KEY_BASE_DISPLAY_PATH, snapshot.baseDisplayPath.orEmpty())
            root.put(KEY_WATERMARK, snapshot.watermarkTimestamp)
            root.put(KEY_LAST_SCAN_AT, snapshot.lastScanAt)
            root.put(KEY_ENTRIES, array)

            val target = cacheFileV2
            val temp = File(target.parentFile, "$CACHE_FILE_NAME_V2.tmp")
            temp.writeText(root.toString(), Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                target.writeText(root.toString(), Charsets.UTF_8)
                val _ = temp.delete()
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to write downloaded source index cache" }
        }
    }

    companion object {
        private const val CACHE_FILE_NAME_V1 = "downloaded_source_index_v1.json"
        private const val CACHE_FILE_NAME_V2 = "downloaded_source_index_v2.json"
        private const val COVER_CACHE_DIR_NAME = "downloaded_covers"
        private const val CACHE_VERSION = 2
        private const val TMP_SUFFIX = "_tmp"

        private const val SCAN_PARALLELISM = 6
        private const val COVER_BACKFILL_PARALLELISM = 3
        private const val STREAM_FLUSH_BATCH = 20
        private const val COVER_FLUSH_BATCH = 12
        private const val SIZE_FLUSH_BATCH = 15
        private const val CHECKPOINT_INTERVAL = 80
        private const val STREAM_FLUSH_INTERVAL_MS = 600L

        private const val KEY_VERSION = "version"
        private const val KEY_BASE_DIR_URI = "baseDirUri"
        private const val KEY_BASE_DISPLAY_PATH = "baseDisplayPath"
        private const val KEY_WATERMARK = "watermark"
        private const val KEY_LAST_SCAN_AT = "lastScanAt"
        private const val KEY_ENTRIES = "entries"

        private const val KEY_URL = "url"
        private const val KEY_SOURCE_DIR = "sourceDir"
        private const val KEY_MANGA_DIR = "mangaDir"
        private const val KEY_TITLE = "title"
        private const val KEY_COVER_URI = "coverUri"
        private const val KEY_LAST_MODIFIED = "lastModified"
        private const val KEY_CHAPTER_COUNT = "chapterCount"
        private const val KEY_SIZE_BYTES = "sizeBytes"
        private const val KEY_COVER_CHECKED = "coverChecked"
    }
}
