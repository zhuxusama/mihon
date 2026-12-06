package mihon.domain.download

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.DownloadedSource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Coordinates manual watermark/full scanning, cache status queries, and on-disk deletion
 * for the built-in [DownloadedSource].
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
) {

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _refreshNonce = MutableStateFlow(0)
    val refreshNonce: StateFlow<Int> = _refreshNonce.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events: SharedFlow<String> = _events.asSharedFlow()

    fun scanIncremental() {
        runScan(fullScan = false)
    }

    fun scanFull() {
        runScan(fullScan = true)
    }

    fun showCacheStatus() {
        appScope.launch(Dispatchers.IO) {
            val status = downloadedSource.getIndexStatus()
            val watermarkText = if (status.watermarkTimestamp > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    .format(Date(status.watermarkTimestamp))
            } else {
                context.getString(R.string.downloaded_source_watermark_none)
            }
            _events.emit(
                context.getString(
                    R.string.downloaded_source_cache_status_msg,
                    status.entries.size,
                    watermarkText,
                ),
            )
        }
    }

    fun deleteManga(manga: Manga) {
        appScope.launch(Dispatchers.IO) {
            try {
                val parts = manga.url.split('/', limit = 2)
                if (parts.size == 2) {
                    val (sourceDirName, mangaDirName) = parts
                    val matchingQueued = downloadManager.queueState.value.filter { download ->
                        downloadProvider.getSourceDirName(download.source) == sourceDirName &&
                            downloadProvider.getMangaDirName(download.manga.title) == mangaDirName
                    }
                    if (matchingQueued.isNotEmpty()) {
                        downloadManager.cancelQueuedDownloads(matchingQueued)
                    }
                }

                val deleted = downloadedSource.deleteManga(manga.url)
                downloadCache.invalidateCache()
                _refreshNonce.update { it + 1 }

                val message = if (deleted) {
                    context.getString(R.string.downloaded_source_deleted, manga.title)
                } else {
                    context.getString(R.string.downloaded_source_delete_failed, manga.title)
                }
                _events.emit(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to delete downloaded manga: ${manga.title}" }
                _events.emit(context.getString(R.string.downloaded_source_delete_failed, manga.title))
            }
        }
    }

    private fun runScan(fullScan: Boolean) {
        if (!_isScanning.compareAndSet(expect = false, update = true)) return

        appScope.launch(Dispatchers.IO) {
            try {
                _events.emit(context.getString(R.string.downloaded_source_scanning))
                val summary = if (fullScan) {
                    downloadedSource.scanFull()
                } else {
                    downloadedSource.scanIncremental()
                }
                _refreshNonce.update { it + 1 }

                val message = if (summary.isFullScan) {
                    context.getString(R.string.downloaded_source_scan_full_done, summary.totalCount)
                } else {
                    context.getString(
                        R.string.downloaded_source_scan_incremental_done,
                        summary.addedCount,
                        summary.updatedCount,
                        summary.removedCount,
                        summary.skippedByWatermarkCount,
                        summary.totalCount,
                    )
                }
                _events.emit(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to scan downloads directory" }
            } finally {
                _isScanning.value = false
            }
        }
    }
}
