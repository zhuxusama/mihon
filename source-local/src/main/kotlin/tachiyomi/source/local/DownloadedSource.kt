package tachiyomi.source.local

import android.content.Context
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
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Built-in local-like source that reads downloaded manga directly from `<baseDir>/downloads/<source>/<manga>/`
 * with a persistent watermark index cache ([DownloadedIndexCache]), manual incremental/full scan support,
 * and on-disk deletion.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadedSource(
    private val context: Context,
    private val storageManager: StorageManager,
    private val indexCache: DownloadedIndexCache,
    private val xml: XML,
) : Source, UnmeteredSource {

    @Suppress("PrivatePropertyName")
    private val DefaultFilters = FilterList(OrderBy.Latest(context))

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
            val snapshot = indexCache.getOrInitSnapshot(::inspectMangaDir)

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

    /**
     * Incrementally scans `downloads/` using the stored watermark, skipping unchanged manga folders.
     */
    suspend fun scanIncremental(): DownloadedScanSummary = indexCache.scanIncremental(::inspectMangaDir)

    /**
     * Resets the watermark and performs a full traversal of `downloads/`.
     */
    suspend fun scanFull(): DownloadedScanSummary = indexCache.scanFull(::inspectMangaDir)

    /**
     * Returns the current cached index snapshot (count + watermark timestamp) without scanning disk.
     */
    suspend fun getIndexStatus(): DownloadedIndexSnapshot = indexCache.getCurrentStatus()

    /**
     * Deletes a downloaded manga directory from disk and immediately removes it from the index cache.
     */
    suspend fun deleteManga(mangaUrl: String): Boolean = withContext(Dispatchers.IO) {
        val parts = mangaUrl.split('/', limit = 2)
        if (parts.size != 2) return@withContext false
        val (sourceDirName, mangaDirName) = parts
        val downloadsDir = storageManager.getDownloadsDirectory() ?: return@withContext false
        val sourceDir = downloadsDir.findFile(sourceDirName)
        val mangaDir = sourceDir?.findFile(mangaDirName)

        val deleted = mangaDir?.delete() ?: false
        if (sourceDir != null && sourceDir.listFiles().orEmpty().isEmpty()) {
            sourceDir.delete()
        }
        indexCache.removeEntry(mangaUrl)
        deleted || mangaDir == null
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

    private suspend fun inspectMangaDir(
        sourceDirName: String,
        mangaDirName: String,
        mangaDir: UniFile,
    ): CachedDownloadedManga? {
        val mangaDirFiles = mangaDir.listFiles().orEmpty()
        val completedChapters = getCompletedChapterFiles(mangaDirFiles)
        if (completedChapters.isEmpty()) return null

        val coverFile = findCoverInFiles(mangaDirFiles) ?: ensureCoverFromChapters(mangaDir, completedChapters)
        val title = readSeriesTitle(mangaDirFiles) ?: mangaDirName

        return CachedDownloadedManga(
            url = "$sourceDirName/$mangaDirName",
            sourceDirName = sourceDirName,
            mangaDirName = mangaDirName,
            title = title,
            coverUri = coverFile?.uri?.toString(),
            lastModified = mangaDir.lastModified(),
            chapterCount = completedChapters.size,
        )
    }

    private fun readSeriesTitle(mangaDirFiles: Array<out UniFile>): String? {
        val comicInfoFile = mangaDirFiles.firstOrNull { it.name == COMIC_INFO_FILE } ?: return null
        return try {
            comicInfoFile.openInputStream().use { stream ->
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
        (findCoverInFiles(mangaDirFiles) ?: ensureCoverFromChapters(mangaDir, completedChapters))?.let {
            manga.thumbnail_url = it.uri.toString()
        }

        try {
            val comicInfoFile = mangaDirFiles.firstOrNull { it.name == COMIC_INFO_FILE }

            if (comicInfoFile != null) {
                comicInfoFile.openInputStream().use { setMangaDetailsFromComicInfoFile(it, manga) }
            } else {
                val copiedFile = copyComicInfoFileFromChapters(completedChapters, mangaDir)
                if (copiedFile != null) {
                    copiedFile.openInputStream().use { setMangaDetailsFromComicInfoFile(it, manga) }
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
            ensureCoverFromChapters(mangaDir, completedChapters)?.let {
                manga.thumbnail_url = it.uri.toString()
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

    private fun ensureCoverFromChapters(mangaDir: UniFile, completedChapters: List<UniFile>): UniFile? {
        val firstChapter = completedChapters
            .sortedWith { f1, f2 ->
                f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
            }
            .firstOrNull()
            ?: return null

        return try {
            when (val format = Format.valueOf(firstChapter)) {
                is Format.Directory -> {
                    val entry = format.file.listFiles()
                        ?.sortedWith { f1, f2 ->
                            f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
                        }
                        ?.find { !it.isDirectory && ImageUtil.isImage(it.name) { it.openInputStream() } }
                    entry?.let { writeCoverFile(mangaDir, it.openInputStream()) }
                }
                is Format.Archive -> {
                    format.file.archiveReader(context).use { reader ->
                        val entry = reader.useEntries { entries ->
                            entries
                                .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                                .find { it.isFile && ImageUtil.isImage(it.name) { reader.getInputStream(it.name)!! } }
                        }
                        entry?.let { writeCoverFile(mangaDir, reader.getInputStream(it.name)!!) }
                    }
                }
                is Format.Epub -> {
                    format.file.epubReader(context).use { epub ->
                        val entry = epub.getImagesFromPages().firstOrNull()
                        entry?.let { writeCoverFile(mangaDir, epub.getInputStream(it)!!) }
                    }
                }
            }
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Error extracting cover for downloaded manga in ${mangaDir.name}" }
            null
        }
    }

    private fun writeCoverFile(mangaDir: UniFile, inputStream: InputStream): UniFile? {
        val targetFile = mangaDir.createFile(DEFAULT_COVER_NAME) ?: run {
            inputStream.close()
            return null
        }
        inputStream.use { input ->
            targetFile.openOutputStream().use { output ->
                val _ = input.copyTo(output)
            }
        }
        DiskUtil.createNoMediaFile(mangaDir, context)
        return targetFile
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

    private fun copyComicInfoFileFromChapters(chapters: List<UniFile>, folder: UniFile): UniFile? {
        for (chapter in chapters) {
            val file = getComicInfoForChapter(chapter) f@{ stream ->
                return@f copyComicInfoFile(stream, folder)
            }
            if (file != null) return file
        }
        return null
    }

    private fun copyComicInfoFile(comicInfoFileStream: InputStream, folder: UniFile): UniFile? {
        return folder.createFile(COMIC_INFO_FILE)?.apply {
            openOutputStream().use { outputStream ->
                comicInfoFileStream.use {
                    val _ = it.copyTo(outputStream)
                }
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
        private const val DEFAULT_COVER_NAME = "cover.jpg"
        private const val TMP_DIR_SUFFIX = "_tmp"
    }
}
