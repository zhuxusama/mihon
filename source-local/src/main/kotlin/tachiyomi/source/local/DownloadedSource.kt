package tachiyomi.source.local

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import logcat.LogPriority
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import nl.adaptivity.xmlutil.core.AndroidXmlReader
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.core.metadata.comicinfo.copyFromComicInfo
import tachiyomi.domain.chapter.service.ChapterRecognition
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.filter.OrderBy
import tachiyomi.source.local.io.Archive
import tachiyomi.source.local.io.Format
import tachiyomi.source.local.metadata.fillMetadata
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Built-in local-like source that reads downloaded manga directly from `<baseDir>/downloads/<source>/<manga>/`
 * with an Everything-inspired batched SAF/File scanner, streaming watermark index cache, manual storage size
 * analysis, tmp cleanup, and batch deletion.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadedSource(
    private val context: Context,
    private val storageManager: StorageManager,
    private val indexCache: DownloadedIndexCache,
    private val scanner: FastDownloadsScanner,
    private val xml: XML,
) : Source, UnmeteredSource {

    @Suppress("PrivatePropertyName")
    private val DefaultFilters = FilterList(OrderBy.Latest(context))

    val snapshotFlow: StateFlow<DownloadedIndexSnapshot>
        get() = indexCache.snapshotFlow

    override val name: String
        get() = context.getString(R.string.downloaded_source)

    override val id: Long = ID

    override val lang: String = "other"

    override fun toString() = name

    override val supportsLatest: Boolean = true

    override suspend fun getPopularManga(page: Int) = getSearchManga(page, "", DefaultFilters)

    override suspend fun getLatestUpdates(page: Int) = getSearchManga(page, "", DefaultFilters)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        withContext(Dispatchers.IO) {
            val snapshot = indexCache.getOrInitSnapshot(::inspectMangaDirFast)

            var entries = snapshot.entries.filter { entry ->
                query.isBlank() ||
                    entry.title.contains(query, ignoreCase = true) ||
                    entry.mangaDirName.contains(query, ignoreCase = true) ||
                    entry.sourceDirName.contains(query, ignoreCase = true)
            }

            val sortState = filters.filterIsInstance<OrderBy>().firstOrNull()?.state
            entries = when {
                sortState != null && sortState.index == 0 -> {
                    if (sortState.ascending) {
                        entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
                    } else {
                        entries.sortedWith(compareByDescending(String.CASE_INSENSITIVE_ORDER) { it.title })
                    }
                }
                else -> {
                    if (sortState?.ascending == true) {
                        entries.sortedBy { it.lastModified }
                    } else {
                        entries.sortedByDescending { it.lastModified }
                    }
                }
            }

            val mangas = entries.map { entry ->
                SManga.create().apply {
                    title = entry.title
                    url = entry.url
                    entry.coverUri?.let { thumbnail_url = it }
                }
            }

            MangasPage(mangas, false)
        }

    suspend fun ensureCacheLoaded(): DownloadedIndexSnapshot = indexCache.ensureLoaded()

    suspend fun needsInitialScan(): Boolean = indexCache.needsInitialScan()

    suspend fun scanStreaming(
        fullScan: Boolean,
        onProgress: (DownloadedScanProgress) -> Unit,
    ): DownloadedScanSummary = indexCache.scanStreaming(
        fullScan = fullScan,
        inspectManga = ::inspectMangaDirFast,
        onProgress = onProgress,
    )

    suspend fun backfillMissingCovers(
        onProgress: (DownloadedScanProgress) -> Unit,
    ): Int = indexCache.backfillMissingCovers(
        backfillCover = ::extractArchiveCoverToCacheFile,
        onProgress = onProgress,
    )

    suspend fun upsertSingleManga(sourceDirName: String, mangaDirName: String) {
        indexCache.upsertSingleManga(
            sourceDirName = sourceDirName,
            mangaDirName = mangaDirName,
            inspectManga = ::inspectMangaDirFast,
        )
    }

    suspend fun analyzeStorageSizes(
        onProgress: (DownloadedScanProgress) -> Unit,
    ): StorageAnalysisSummary = indexCache.analyzeStorageSizes(onProgress)

    suspend fun scanResidualTmpAndEmpty(): TmpCleanupScanResult = indexCache.scanResidualTmpAndEmpty()

    suspend fun cleanupResidualEntries(items: List<ResidualTmpEntry>): TmpCleanupSummary =
        indexCache.cleanupResidualEntries(items)

    suspend fun getIndexStatus(): DownloadedIndexSnapshot = indexCache.getCurrentStatus()

    /**
     * Deletes one or more downloaded manga directories from disk and removes them from the index cache.
     * Returns the set of manga URLs successfully deleted (or already absent on disk).
     */
    suspend fun deleteMangas(mangaUrls: Collection<String>): Set<String> = withContext(Dispatchers.IO) {
        if (mangaUrls.isEmpty()) return@withContext emptySet()
        val downloadsDir = storageManager.getDownloadsDirectory() ?: return@withContext emptySet()
        val deletedUrls = HashSet<String>(mangaUrls.size)
        val touchedSourceDirs = HashMap<String, UniFile>()

        for (mangaUrl in mangaUrls) {
            val parts = mangaUrl.split('/', limit = 2)
            if (parts.size != 2) continue
            val (sourceDirName, mangaDirName) = parts
            val sourceDir = if (sourceDirName in touchedSourceDirs) {
                touchedSourceDirs[sourceDirName]
            } else {
                downloadsDir.findFile(sourceDirName)?.also { found ->
                    touchedSourceDirs[sourceDirName] = found
                }
            }
            val mangaDir = sourceDir?.findFile(mangaDirName)
            val deleted = mangaDir?.delete() ?: true
            if (deleted) {
                val _ = deletedUrls.add(mangaUrl)
            }
        }

        for (sourceDir in touchedSourceDirs.values) {
            val remaining = sourceDir.listFiles().orEmpty()
                .filterNot { it.name.orEmpty().startsWith('.') }
            if (remaining.isEmpty()) {
                val _ = sourceDir.delete()
            }
        }

        if (deletedUrls.isNotEmpty()) {
            indexCache.removeEntries(deletedUrls)
        }
        deletedUrls
    }

    suspend fun deleteManga(mangaUrl: String): Boolean {
        return mangaUrl in deleteMangas(listOf(mangaUrl))
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = supervisorScope {
        val asyncManga = if (fetchDetails) async { getMangaDetails(manga) } else null
        val asyncChapters = if (fetchChapters) async { getChapterList(manga) } else null
        SMangaUpdate(asyncManga?.await() ?: manga, asyncChapters?.await() ?: chapters)
    }

    /**
     * Zero-write fast inspection using batched [FastDownloadsScanner] directory queries.
     * Directory chapters resolve their first image URI directly without copying `cover.jpg` to SAF.
     * Archive-only chapters defer cover extraction to Stage 2 internal cache backfill.
     */
    private fun inspectMangaDirFast(
        root: FastDownloadsScanner.RootHandle,
        sourceDirName: String,
        mangaDir: FastChildEntry,
    ): CachedDownloadedManga? {
        val children = scanner.listChildren(root, mangaDir)
        val completedChapters = children.filter { child ->
            val name = child.name
            if (name.startsWith('.') || name.endsWith(TMP_DIR_SUFFIX)) return@filter false
            child.isDirectory ||
                FastDownloadsScanner.isArchiveFileName(name) ||
                FastDownloadsScanner.isEpubFileName(name)
        }
        if (completedChapters.isEmpty()) return null

        val url = "$sourceDirName/${mangaDir.name}"
        val explicitCover = children.firstOrNull { child ->
            !child.isDirectory &&
                FastDownloadsScanner.nameWithoutExtensionOf(child.name).equals("cover", ignoreCase = true) &&
                FastDownloadsScanner.isImageFileName(child.name)
        }

        var coverUri: String? = explicitCover?.uriString
        var coverChecked = explicitCover != null

        if (coverUri == null) {
            val internalCover = indexCache.internalCoverFileFor(url)
            if (internalCover.exists() && internalCover.length() > 0L) {
                coverUri = Uri.fromFile(internalCover).toString()
                coverChecked = true
            }
        }

        if (coverUri == null) {
            val firstChapter = completedChapters
                .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                .firstOrNull()

            if (firstChapter != null && firstChapter.isDirectory) {
                val firstImage = scanner.listChildren(root, firstChapter)
                    .asSequence()
                    .filter { !it.isDirectory && FastDownloadsScanner.isImageFileName(it.name) }
                    .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                    .firstOrNull()
                coverUri = firstImage?.uriString
                coverChecked = true
            } else {
                // Archive/EPUB chapter: let Stage 2 extract thumbnail to internal cache without blocking scan.
                coverChecked = false
            }
        }

        val comicInfoEntry = children.firstOrNull { !it.isDirectory && it.name == COMIC_INFO_FILE }
        val title = comicInfoEntry?.let { readSeriesTitleFromUri(it.uriString) } ?: mangaDir.name

        return CachedDownloadedManga(
            url = url,
            sourceDirName = sourceDirName,
            mangaDirName = mangaDir.name,
            title = title,
            coverUri = coverUri,
            lastModified = mangaDir.lastModified,
            chapterCount = completedChapters.size,
            sizeBytes = CachedDownloadedManga.UNKNOWN_SIZE,
            coverChecked = coverChecked,
        )
    }

    private fun extractArchiveCoverToCacheFile(
        root: FastDownloadsScanner.RootHandle,
        entry: CachedDownloadedManga,
        targetCacheFile: File,
    ): String? {
        val sourceEntry = scanner.findChild(root, null, entry.sourceDirName)?.takeIf { it.isDirectory }
            ?: return null
        val mangaEntry = scanner.findChild(root, sourceEntry, entry.mangaDirName)?.takeIf { it.isDirectory }
            ?: return null
        val firstChapter = scanner.listChildren(root, mangaEntry)
            .filter { child ->
                val name = child.name
                !name.startsWith('.') &&
                    !name.endsWith(TMP_DIR_SUFFIX) &&
                    (
                        child.isDirectory ||
                            FastDownloadsScanner.isArchiveFileName(name) ||
                            FastDownloadsScanner.isEpubFileName(name)
                        )
            }
            .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
            .firstOrNull()
            ?: return null

        if (firstChapter.isDirectory) {
            return scanner.listChildren(root, firstChapter)
                .asSequence()
                .filter { !it.isDirectory && FastDownloadsScanner.isImageFileName(it.name) }
                .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                .firstOrNull()
                ?.uriString
        }

        val chapterUniFile = UniFile.fromUri(context, firstChapter.uriString.toUri()) ?: return null
        return extractCoverToInternalFile(chapterUniFile, targetCacheFile)
    }

    private fun extractCoverToInternalFile(chapterFile: UniFile, targetFile: File): String? {
        return try {
            when (val format = Format.valueOf(chapterFile)) {
                is Format.Directory -> {
                    val entry = format.file.listFiles()
                        ?.sortedWith { f1, f2 ->
                            f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
                        }
                        ?.find { !it.isDirectory && FastDownloadsScanner.isImageFileName(it.name.orEmpty()) }
                    entry?.uri?.toString()
                }
                is Format.Archive -> {
                    format.file.archiveReader(context).use { reader ->
                        val entry = reader.useEntries { entries ->
                            entries
                                .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                                .find { it.isFile && FastDownloadsScanner.isImageFileName(it.name) }
                        }
                        entry?.let {
                            reader.getInputStream(it.name)?.let { stream ->
                                writeInternalCoverFile(targetFile, stream)
                            }
                        }
                    }
                }
                is Format.Epub -> {
                    format.file.epubReader(context).use { epub ->
                        val entry = epub.getImagesFromPages().firstOrNull()
                        entry?.let {
                            epub.getInputStream(it)?.let { stream ->
                                writeInternalCoverFile(targetFile, stream)
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Error extracting cover from ${chapterFile.name}" }
            null
        }
    }

    private fun writeInternalCoverFile(targetFile: File, inputStream: InputStream): String? {
        targetFile.parentFile?.mkdirs()
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        return try {
            inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val _ = input.copyTo(output)
                }
            }
            if (!tempFile.renameTo(targetFile)) {
                val _ = tempFile.copyTo(targetFile, overwrite = true)
                val _ = tempFile.delete()
            }
            Uri.fromFile(targetFile).toString()
        } catch (e: Throwable) {
            val _ = tempFile.delete()
            logcat(LogPriority.WARN, e) { "Failed writing internal cached cover ${targetFile.name}" }
            null
        }
    }

    private fun readSeriesTitleFromUri(uriString: String): String? {
        return try {
            val file = UniFile.fromUri(context, uriString.toUri()) ?: return null
            file.openInputStream().use { stream ->
                parseComicInfo(stream).series?.value?.takeIf { it.isNotBlank() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val mangaDir = getMangaDirectory(manga.url) ?: return@withContext manga
        val mangaDirFiles = mangaDir.listFiles().orEmpty()
        val completedChapters = getCompletedChapterFiles(mangaDirFiles)
        (findCoverInFiles(mangaDirFiles)?.uri?.toString() ?: ensureCoverFromChapters(manga.url, completedChapters))
            ?.let { manga.thumbnail_url = it }

        try {
            val comicInfoFile = mangaDirFiles.firstOrNull { it.name == COMIC_INFO_FILE }
            if (comicInfoFile != null) {
                comicInfoFile.openInputStream().use { setMangaDetailsFromComicInfoFile(it, manga) }
            } else {
                for (chapter in completedChapters) {
                    val parsed = getComicInfoForChapter(chapter) { stream ->
                        setMangaDetailsFromComicInfoFile(stream, manga)
                        true
                    }
                    if (parsed == true) break
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Error reading downloaded manga metadata for ${manga.title}" }
        }

        manga
    }

    private suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val mangaDir = getMangaDirectory(manga.url) ?: return@withContext emptyList()
        val completedChapters = getCompletedChapterFiles(mangaDir.listFiles().orEmpty())
        val chapters = completedChapters
            .map { chapterFile ->
                SChapter.create().apply {
                    url = "${manga.url}/${chapterFile.name}"
                    name = if (chapterFile.isDirectory) {
                        chapterFile.name
                    } else {
                        chapterFile.nameWithoutExtension
                    }.orEmpty()
                    date_upload = chapterFile.lastModified()
                    chapter_number = ChapterRecognition
                        .parseChapterNumber(manga.title, this.name, this.chapter_number.toDouble())
                        .toFloat()

                    try {
                        val format = Format.valueOf(chapterFile)
                        if (format is Format.Epub) {
                            format.file.epubReader(context).use { epub ->
                                epub.fillMetadata(manga, this)
                            }
                        } else {
                            val _ = getComicInfoForChapter(chapterFile) { stream ->
                                setChapterDetailsFromComicInfoFile(stream, this)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.ERROR, e) { "Failed to read metadata for ${chapterFile.name}" }
                    }
                }
            }
            .sortedWith { c1, c2 ->
                c2.name.compareToCaseInsensitiveNaturalOrder(c1.name)
            }

        if (manga.thumbnail_url.isNullOrBlank()) {
            ensureCoverFromChapters(manga.url, completedChapters)?.let {
                manga.thumbnail_url = it
            }
        }

        chapters
    }

    override fun getFilterList() = FilterList(OrderBy.Latest(context))

    override suspend fun getPageList(chapter: SChapter): List<Page> = throw UnsupportedOperationException("Unused")

    fun getFormat(chapter: SChapter): Format {
        try {
            val parts = chapter.url.split('/', limit = 3)
            if (parts.size != 3) {
                throw Exception(context.stringResource(MR.strings.chapter_not_found))
            }
            val (sourceDirName, mangaDirName, chapterName) = parts
            return storageManager.getDownloadsDirectory()
                ?.findFile(sourceDirName)
                ?.findFile(mangaDirName)
                ?.findFile(chapterName)
                ?.let(Format.Companion::valueOf)
                ?: throw Exception(context.stringResource(MR.strings.chapter_not_found))
        } catch (e: Format.UnknownFormatException) {
            throw Exception(context.stringResource(MR.strings.local_invalid_format))
        } catch (e: Exception) {
            throw e
        }
    }

    private fun getMangaDirectory(mangaUrl: String): UniFile? {
        val parts = mangaUrl.split('/', limit = 2)
        if (parts.size != 2) return null
        val (sourceDirName, mangaDirName) = parts
        return storageManager.getDownloadsDirectory()
            ?.findFile(sourceDirName)
            ?.findFile(mangaDirName)
            ?.takeIf { it.isDirectory }
    }

    private fun getCompletedChapterFiles(files: Array<out UniFile>): List<UniFile> {
        return files
            .filterNot { file ->
                val name = file.name.orEmpty()
                name.startsWith('.') || name.endsWith(TMP_DIR_SUFFIX)
            }
            .filter { it.isDirectory || Archive.isSupported(it) || it.extension.equals("epub", true) }
    }

    private fun findCoverInFiles(files: Array<out UniFile>): UniFile? {
        return files
            .filter { it.isFile && it.nameWithoutExtension.equals("cover", ignoreCase = true) }
            .firstOrNull { ImageUtil.isImage(it.name) { it.openInputStream() } }
    }

    private fun ensureCoverFromChapters(mangaUrl: String, completedChapters: List<UniFile>): String? {
        val internalCover = indexCache.internalCoverFileFor(mangaUrl)
        if (internalCover.exists() && internalCover.length() > 0L) {
            return Uri.fromFile(internalCover).toString()
        }
        val firstChapter = completedChapters
            .sortedWith { f1, f2 ->
                f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
            }
            .firstOrNull()
            ?: return null
        return extractCoverToInternalFile(firstChapter, internalCover)
    }

    private fun <T> getComicInfoForChapter(chapter: UniFile, block: (InputStream) -> T): T? {
        return if (chapter.isDirectory) {
            chapter.findFile(COMIC_INFO_FILE)?.openInputStream()?.use(block)
        } else {
            chapter.archiveReader(context).use { reader ->
                reader.getInputStream(COMIC_INFO_FILE)?.use(block)
            }
        }
    }

    private fun parseComicInfo(stream: InputStream): ComicInfo {
        return AndroidXmlReader(stream, StandardCharsets.UTF_8.name()).use {
            xml.decodeFromReader<ComicInfo>(it)
        }
    }

    private fun setMangaDetailsFromComicInfoFile(stream: InputStream, manga: SManga) {
        manga.copyFromComicInfo(parseComicInfo(stream))
    }

    private fun setChapterDetailsFromComicInfoFile(stream: InputStream, chapter: SChapter) {
        val comicInfo = parseComicInfo(stream)

        comicInfo.title?.let { chapter.name = it.value }
        comicInfo.number?.value?.toFloatOrNull()?.let { chapter.chapter_number = it }
        comicInfo.translator?.let { chapter.scanlator = it.value }

        val year = comicInfo.year?.value?.takeIf { it > 0 }?.toString()?.padStart(4, '0') ?: return
        val month = (comicInfo.month?.value?.coerceIn(1, 12) ?: 1).toString().padStart(2, '0')
        val day = (comicInfo.day?.value?.coerceIn(1, 31) ?: 1).toString().padStart(2, '0')

        val dateInstant = try {
            LocalDate.parse("$year-$month-$day").atStartOfDayIn(TimeZone.currentSystemDefault())
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
        dateInstant?.let { chapter.date_upload = it.toEpochMilliseconds() }
    }

    companion object {
        const val ID = -100L
        private const val TMP_DIR_SUFFIX = "_tmp"
    }
}
