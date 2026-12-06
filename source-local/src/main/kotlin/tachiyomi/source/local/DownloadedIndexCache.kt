package tachiyomi.source.local

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

data class CachedDownloadedManga(
    val url: String,
    val sourceDirName: String,
    val mangaDirName: String,
    val title: String,
    val coverUri: String?,
    val lastModified: Long,
    val chapterCount: Int,
)

data class DownloadedIndexSnapshot(
    val baseDirUri: String? = null,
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
    val watermarkTimestamp: Long,
)

typealias DownloadedMangaInspector = suspend (
    sourceDirName: String,
    mangaDirName: String,
    mangaDir: UniFile,
) -> CachedDownloadedManga?

/**
 * Persistent index cache with watermark support for [DownloadedSource].
 *
 * - Regular browsing, search, and sorting read directly from the cached snapshot without walking `downloads/`.
 * - Incremental scans check the watermark (`watermarkTimestamp`) and skip unchanged manga folders whose
 *   modification timestamp has not advanced past the watermark.
 * - Full scans rebuild the entire index and reset the watermark.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadedIndexCache(
    private val context: Context,
    private val storageManager: StorageManager,
) {

    private val mutex = Mutex()

    @Volatile
    private var cachedSnapshot: DownloadedIndexSnapshot? = null

    private val cacheFile: File
        get() = File(context.cacheDir, CACHE_FILE_NAME)

    suspend fun getOrInitSnapshot(
        inspectManga: DownloadedMangaInspector,
    ): DownloadedIndexSnapshot = withContext(Dispatchers.IO) {
        val currentBaseDir = storageManager.getDownloadsDirectory()
        val currentBaseUri = currentBaseDir?.uri?.toString()

        cachedSnapshot?.let { existing ->
            if (existing.lastScanAt > 0L && existing.baseDirUri == currentBaseUri) {
                return@withContext existing
            }
        }

        mutex.withLock {
            val loaded = cachedSnapshot ?: readFromDisk().also { cachedSnapshot = it }
            if (loaded != null && loaded.lastScanAt > 0L && loaded.baseDirUri == currentBaseUri) {
                return@withContext loaded
            }

            val _ = scanLocked(
                downloadsDir = currentBaseDir,
                fullScan = true,
                inspectManga = inspectManga,
            )
            cachedSnapshot ?: DownloadedIndexSnapshot(baseDirUri = currentBaseUri)
        }
    }

    suspend fun getCurrentStatus(): DownloadedIndexSnapshot = withContext(Dispatchers.IO) {
        cachedSnapshot?.let { return@withContext it }
        mutex.withLock {
            cachedSnapshot ?: readFromDisk().also { cachedSnapshot = it } ?: DownloadedIndexSnapshot()
        }
    }

    suspend fun scanIncremental(
        inspectManga: DownloadedMangaInspector,
    ): DownloadedScanSummary = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (cachedSnapshot == null) {
                cachedSnapshot = readFromDisk()
            }
            scanLocked(
                downloadsDir = storageManager.getDownloadsDirectory(),
                fullScan = false,
                inspectManga = inspectManga,
            )
        }
    }

    suspend fun scanFull(
        inspectManga: DownloadedMangaInspector,
    ): DownloadedScanSummary = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (cachedSnapshot == null) {
                cachedSnapshot = readFromDisk()
            }
            scanLocked(
                downloadsDir = storageManager.getDownloadsDirectory(),
                fullScan = true,
                inspectManga = inspectManga,
            )
        }
    }

    suspend fun removeEntry(mangaUrl: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = cachedSnapshot ?: readFromDisk() ?: return@withContext
            val updated = current.copy(entries = current.entries.filterNot { it.url == mangaUrl })
            cachedSnapshot = updated
            writeToDisk(updated)
        }
    }

    private suspend fun scanLocked(
        downloadsDir: UniFile?,
        fullScan: Boolean,
        inspectManga: DownloadedMangaInspector,
    ): DownloadedScanSummary {
        val currentBaseUri = downloadsDir?.uri?.toString()
        val now = System.currentTimeMillis()
        val previous = cachedSnapshot
        val incrementalBase = previous?.takeIf {
            !fullScan && it.lastScanAt > 0L && it.baseDirUri == currentBaseUri
        }
        val canUseIncremental = incrementalBase != null
        val effectiveFullScan = !canUseIncremental
        val watermark = incrementalBase?.watermarkTimestamp ?: 0L
        val existingByUrl = incrementalBase?.entries?.associateBy { it.url }.orEmpty()

        if (downloadsDir == null) {
            val emptySnapshot = DownloadedIndexSnapshot(
                baseDirUri = null,
                watermarkTimestamp = now,
                lastScanAt = now,
                entries = emptyList(),
            )
            cachedSnapshot = emptySnapshot
            writeToDisk(emptySnapshot)
            return DownloadedScanSummary(
                isFullScan = effectiveFullScan,
                totalCount = 0,
                addedCount = 0,
                updatedCount = 0,
                removedCount = previous?.entries?.size ?: 0,
                skippedByWatermarkCount = 0,
                watermarkTimestamp = now,
            )
        }

        val discoveredDirs = downloadsDir.listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }
            .flatMap { sourceDir ->
                val sourceDirName = sourceDir.name!!
                sourceDir.listFiles().orEmpty()
                    .filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }
                    .map { mangaDir -> Triple(sourceDirName, mangaDir.name!!, mangaDir) }
            }

        val resultEntries = mutableListOf<CachedDownloadedManga>()
        val seenUrls = HashSet<String>(discoveredDirs.size)
        var addedCount = 0
        var updatedCount = 0
        var skippedCount = 0
        var maxObservedModified = watermark

        for ((sourceDirName, mangaDirName, mangaDir) in discoveredDirs) {
            val url = "$sourceDirName/$mangaDirName"
            if (!seenUrls.add(url)) continue

            val dirModified = mangaDir.lastModified()
            if (dirModified > maxObservedModified) {
                maxObservedModified = dirModified
            }

            val cached = existingByUrl[url]
            if (
                canUseIncremental &&
                cached != null &&
                dirModified <= watermark &&
                dirModified == cached.lastModified &&
                cached.coverUri != null
            ) {
                resultEntries.add(cached)
                skippedCount++
                continue
            }

            val inspected = inspectManga(sourceDirName, mangaDirName, mangaDir)
            if (inspected != null) {
                if (inspected.lastModified > maxObservedModified) {
                    maxObservedModified = inspected.lastModified
                }
                resultEntries.add(inspected)
                if (cached == null) {
                    addedCount++
                } else {
                    updatedCount++
                }
            }
        }

        val removedCount = if (canUseIncremental) {
            existingByUrl.keys.count { it !in seenUrls }
        } else {
            val prevUrls = previous?.entries?.mapTo(HashSet()) { it.url }.orEmpty()
            val newUrls = resultEntries.mapTo(HashSet()) { it.url }
            prevUrls.count { it !in newUrls }
        }

        val newWatermark = maxOf(maxObservedModified, now)
        val newSnapshot = DownloadedIndexSnapshot(
            baseDirUri = currentBaseUri,
            watermarkTimestamp = newWatermark,
            lastScanAt = now,
            entries = resultEntries,
        )
        cachedSnapshot = newSnapshot
        writeToDisk(newSnapshot)

        return DownloadedScanSummary(
            isFullScan = effectiveFullScan,
            totalCount = resultEntries.size,
            addedCount = addedCount,
            updatedCount = updatedCount,
            removedCount = removedCount,
            skippedByWatermarkCount = skippedCount,
            watermarkTimestamp = newWatermark,
        )
    }

    private fun readFromDisk(): DownloadedIndexSnapshot? {
        val file = cacheFile
        if (!file.exists()) return null
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optInt(KEY_VERSION, 0) != CACHE_VERSION) return null
            val baseDirUri = root.optString(KEY_BASE_DIR_URI, "").takeIf { it.isNotEmpty() }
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
                    add(
                        CachedDownloadedManga(
                            url = url,
                            sourceDirName = sourceDirName,
                            mangaDirName = mangaDirName,
                            title = item.optString(KEY_TITLE, mangaDirName).ifBlank { mangaDirName },
                            coverUri = item.optString(KEY_COVER_URI, "").takeIf { it.isNotEmpty() },
                            lastModified = item.optLong(KEY_LAST_MODIFIED, 0L),
                            chapterCount = item.optInt(KEY_CHAPTER_COUNT, 0),
                        ),
                    )
                }
            }
            DownloadedIndexSnapshot(
                baseDirUri = baseDirUri,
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
                array.put(obj)
            }
            val root = JSONObject()
            root.put(KEY_VERSION, CACHE_VERSION)
            root.put(KEY_BASE_DIR_URI, snapshot.baseDirUri.orEmpty())
            root.put(KEY_WATERMARK, snapshot.watermarkTimestamp)
            root.put(KEY_LAST_SCAN_AT, snapshot.lastScanAt)
            root.put(KEY_ENTRIES, array)

            val target = cacheFile
            val temp = File(target.parentFile, "$CACHE_FILE_NAME.tmp")
            temp.writeText(root.toString(), Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                target.writeText(root.toString(), Charsets.UTF_8)
                temp.delete()
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to write downloaded source index cache" }
        }
    }

    companion object {
        private const val CACHE_FILE_NAME = "downloaded_source_index_v1.json"
        private const val CACHE_VERSION = 1

        private const val KEY_VERSION = "version"
        private const val KEY_BASE_DIR_URI = "baseDirUri"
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
    }
}
