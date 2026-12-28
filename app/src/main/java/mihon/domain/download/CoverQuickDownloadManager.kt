package mihon.domain.download

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.domain.source.interactor.UpdateMangaFromRemote
import okhttp3.Request
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal
import java.io.File

/**
 * Coordinates one-tap full-manga cover downloads from Browse and Library screens without adding
 * the manga to the library. Also saves the manga cover into the downloads folder so it appears
 * with proper artwork in the built-in Downloaded Manga source.
 */
@Inject
@SingleIn(AppScope::class)
class CoverQuickDownloadManager(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val sourceManager: SourceManager,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val downloadedSourceManager: DownloadedSourceManager,
    private val coverCache: CoverCache,
) {

    private val _fetchingMangaIds = MutableStateFlow<Set<Long>>(emptySet())
    val fetchingMangaIds: StateFlow<Set<Long>> = _fetchingMangaIds.asStateFlow()

    val queuedMangaIds: StateFlow<Set<Long>> = downloadManager.queueState
        .map { queue ->
            queue.asSequence()
                .filter { it.status != Download.State.DOWNLOADED }
                .mapTo(HashSet()) { it.manga.id }
        }
        .stateIn(appScope, SharingStarted.Eagerly, emptySet())

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 16)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    fun downloadAllChapters(
        manga: Manga,
        screenTag: String,
        refreshFromRemote: Boolean,
        forceDownload: Boolean = false,
    ) {
        if (manga.isLocal()) return
        if (manga.id in _fetchingMangaIds.value) return

        _fetchingMangaIds.update { it + manga.id }
        appScope.launch(Dispatchers.IO) {
            try {
                val source = sourceManager.get(manga.source) as? HttpSource
                if (source == null) {
                    emitEvent(screenTag, context.getString(R.string.cover_download_source_unavailable))
                    return@launch
                }

                // O(1) click validation: skip re-downloading if exact or fuzzy match already exists locally
                if (!forceDownload) {
                    val localMatch = downloadedSourceManager.findDownloadedMatch(
                        mangaTitle = manga.title,
                        sourceDirName = downloadProvider.getSourceDirName(source),
                    )
                    if (localMatch != null) {
                        val srcLabel = DownloadedSourceManager.compactSourceLabel(localMatch.sourceDirName)
                        val msg = if (localMatch.isFuzzy) {
                            context.getString(
                                R.string.cover_download_duplicate_fuzzy_blocked,
                                localMatch.title,
                                srcLabel,
                            )
                        } else {
                            context.getString(
                                R.string.cover_download_duplicate_exact_blocked,
                                localMatch.title,
                                srcLabel,
                            )
                        }
                        emitEvent(screenTag = screenTag, message = msg, duplicateManga = manga)
                        return@launch
                    }
                }

                var targetManga = manga
                var chapters = getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true)

                val shouldFetch = refreshFromRemote || !manga.initialized || chapters.isEmpty()
                if (shouldFetch) {
                    val remoteResult = updateMangaFromRemote(
                        source = source,
                        manga = manga,
                        fetchDetails = !manga.initialized,
                        fetchChapters = true,
                        manualFetch = false,
                    )
                    if (remoteResult.isSuccess) {
                        targetManga = remoteResult.getOrThrow().manga
                        chapters = getChaptersByMangaId.await(targetManga.id, applyScanlatorFilter = true)
                    } else if (chapters.isEmpty()) {
                        throw remoteResult.exceptionOrNull()!!
                    }
                }

                if (chapters.isEmpty()) {
                    emitEvent(screenTag, context.getString(R.string.cover_download_no_chapters, targetManga.title))
                    return@launch
                }

                val queuedChapterIds = downloadManager.getQueuedDownloadsByChapterId().keys
                val downloadedChapterIds = downloadManager.getDownloadedChapterIds(chapters, targetManga)
                val chaptersToQueue = chapters.filter { chapter ->
                    chapter.id !in downloadedChapterIds && chapter.id !in queuedChapterIds
                }

                // Best-effort save cover to downloads/<source>/<manga>/cover.jpg for DownloadedSource
                saveCoverToDownloadDir(targetManga, source)

                if (chaptersToQueue.isEmpty()) {
                    val hasQueued = chapters.any { it.id in queuedChapterIds }
                    val message = if (hasQueued) {
                        context.getString(R.string.cover_download_already_queued, targetManga.title)
                    } else {
                        context.getString(R.string.cover_download_already_downloaded, targetManga.title)
                    }
                    emitEvent(screenTag, message)
                    return@launch
                }

                downloadManager.downloadChapters(targetManga, chaptersToQueue, autoStart = true)
                emitEvent(
                    screenTag,
                    context.getString(R.string.cover_download_queued, chaptersToQueue.size, targetManga.title),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoChaptersException) {
                emitEvent(screenTag, context.getString(R.string.cover_download_no_chapters, manga.title))
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to quick-download manga: ${manga.title}" }
                val reason = with(context) { e.formattedMessage }
                emitEvent(screenTag, context.getString(R.string.cover_download_failed, manga.title, reason))
            } finally {
                _fetchingMangaIds.update { it - manga.id }
            }
        }
    }

    private suspend fun emitEvent(
        screenTag: String,
        message: String,
        duplicateManga: Manga? = null,
    ) {
        _events.emit(Event(screenTag = screenTag, message = message, duplicateManga = duplicateManga))
    }

    private suspend fun saveCoverToDownloadDir(manga: Manga, source: HttpSource) {
        try {
            val mangaDir = downloadProvider.getMangaDir(manga.title, source).getOrNull() ?: return
            val existingCover = mangaDir.listFiles().orEmpty().firstOrNull { file ->
                file.isFile && file.nameWithoutExtension.equals("cover", ignoreCase = true)
            }
            if (existingCover != null) return

            val cachedCover = when {
                coverCache.hasCustomCover(manga.id) -> coverCache.getCustomCoverFile(manga.id)
                else -> coverCache.getCoverFile(manga.thumbnailUrl)?.takeIf(File::exists)
            }

            if (cachedCover != null && cachedCover.exists()) {
                val targetFile = mangaDir.createFile(COVER_FILE_NAME) ?: return
                cachedCover.inputStream().use { input ->
                    targetFile.openOutputStream().use { output ->
                        val _ = input.copyTo(output)
                    }
                }
                DiskUtil.createNoMediaFile(mangaDir, context)
                return
            }

            val thumbnailUrl = manga.thumbnailUrl?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return
            val request = Request.Builder()
                .url(thumbnailUrl)
                .headers(source.headers)
                .build()

            source.client.newCall(request).await().use { response ->
                if (!response.isSuccessful) return
                val targetFile = mangaDir.createFile(COVER_FILE_NAME) ?: return
                response.body.byteStream().use { input ->
                    targetFile.openOutputStream().use { output ->
                        val _ = input.copyTo(output)
                    }
                }
                DiskUtil.createNoMediaFile(mangaDir, context)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to save cover into downloads directory for ${manga.title}" }
        }
    }

    data class Event(
        val screenTag: String,
        val message: String,
        val duplicateManga: Manga? = null,
    )

    companion object {
        const val SCREEN_BROWSE = "browse"
        const val SCREEN_LIBRARY = "library"
        private const val COVER_FILE_NAME = "cover.jpg"
    }
}
