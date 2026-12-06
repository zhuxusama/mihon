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
import kotlinx.coroutines.awaitAll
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
 * without duplicating files into `local/` or requiring the manga to be added to the library.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadedSource(
    private val context: Context,
    private val storageManager: StorageManager,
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
            val downloadsDir = storageManager.getDownloadsDirectory()
                ?: return@withContext MangasPage(emptyList(), false)

            var entries = downloadsDir.listFiles().orEmpty()
                .filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }
                .flatMap { sourceDir ->
                    val sourceDirName = sourceDir.name!!
                    sourceDir.listFiles().orEmpty()
                        .filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }
                        .map { mangaDir ->
                            DownloadedMangaEntry(
                                sourceDirName = sourceDirName,
                                mangaDirName = mangaDir.name!!,
                                mangaDir = mangaDir,
                                lastModified = mangaDir.lastModified(),
                            )
                        }
                }
                .filter { entry ->
                    query.isBlank() ||
                        entry.mangaDirName.contains(query, ignoreCase = true) ||
                        entry.sourceDirName.contains(query, ignoreCase = true)
                }

            val sortState = filters.filterIsInstance<OrderBy>().firstOrNull()?.state
            entries = when {
                sortState != null && sortState.index == 0 -> {
                    if (sortState.ascending) {
                        entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.mangaDirName })
                    } else {
                        entries.sortedWith(compareByDescending(String.CASE_INSENSITIVE_ORDER) { it.mangaDirName })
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

            val mangas = entries
                .map { entry ->
                    async {
                        val coverFile = findCover(entry.mangaDir) ?: ensureCoverFromChapters(entry.mangaDir)
                        SManga.create().apply {
                            title = entry.mangaDirName
                            url = "${entry.sourceDirName}/${entry.mangaDirName}"
                            coverFile?.let { thumbnail_url = it.uri.toString() }
                        }
                    }
                }
                .awaitAll()

            MangasPage(mangas, false)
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

    private suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val mangaDir = getMangaDirectory(manga.url) ?: return@withContext manga
        (findCover(mangaDir) ?: ensureCoverFromChapters(mangaDir))?.let {
            manga.thumbnail_url = it.uri.toString()
        }

        try {
            val mangaDirFiles = mangaDir.listFiles().orEmpty()
            val comicInfoFile = mangaDirFiles.firstOrNull { it.name == COMIC_INFO_FILE }

            if (comicInfoFile != null) {
                comicInfoFile.openInputStream().use { setMangaDetailsFromComicInfoFile(it, manga) }
            } else {
                val chapters = getCompletedChapterFiles(mangaDirFiles)
                val copiedFile = copyComicInfoFileFromChapters(chapters, mangaDir)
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
        val chapters = getCompletedChapterFiles(mangaDir.listFiles().orEmpty())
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
            ensureCoverFromChapters(mangaDir)?.let {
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

    private fun findCover(mangaDir: UniFile): UniFile? {
        return mangaDir.listFiles().orEmpty()
            .filter { it.isFile && it.nameWithoutExtension.equals("cover", ignoreCase = true) }
            .firstOrNull { ImageUtil.isImage(it.name) { it.openInputStream() } }
    }

    private fun ensureCoverFromChapters(mangaDir: UniFile): UniFile? {
        val firstChapter = getCompletedChapterFiles(mangaDir.listFiles().orEmpty())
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

    private data class DownloadedMangaEntry(
        val sourceDirName: String,
        val mangaDirName: String,
        val mangaDir: UniFile,
        val lastModified: Long,
    )

    companion object {
        const val ID = -100L
        private const val DEFAULT_COVER_NAME = "cover.jpg"
        private const val TMP_DIR_SUFFIX = "_tmp"
    }
}
