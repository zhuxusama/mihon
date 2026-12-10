package eu.kanade.presentation.browse.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import eu.kanade.presentation.library.components.CommonMangaItemDefaults
import eu.kanade.presentation.library.components.CoverDownloadState
import eu.kanade.presentation.library.components.MangaListItem
import kotlinx.coroutines.flow.StateFlow
import mihon.domain.download.SourceDownloadedLookup
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.presentation.core.util.plus

@Composable
fun BrowseSourceList(
    mangaList: LazyPagingItems<StateFlow<Manga>>,
    contentPadding: PaddingValues,
    onMangaClick: (Manga) -> Unit,
    onMangaLongClick: (Manga) -> Unit,
    onMangaDownloadClick: ((Manga) -> Unit)? = null,
    fetchingDownloadIds: Set<Long> = emptySet(),
    queuedDownloadIds: Set<Long> = emptySet(),
    downloadedLookup: SourceDownloadedLookup = SourceDownloadedLookup.Empty,
) {
    LazyColumn(
        contentPadding = contentPadding + PaddingValues(vertical = 8.dp),
    ) {
        item {
            if (mangaList.loadState.prepend is LoadState.Loading) {
                BrowseSourceLoadingItem()
            }
        }

        items(count = mangaList.itemCount) { index ->
            val manga by mangaList[index]?.collectAsState() ?: return@items
            val downloadedCount = downloadedLookup.getChapterCount(manga.title)
            val downloadState = when {
                manga.id in fetchingDownloadIds -> CoverDownloadState.Fetching
                manga.id in queuedDownloadIds -> CoverDownloadState.Queued
                downloadedCount > 0 -> CoverDownloadState.Downloaded
                else -> CoverDownloadState.Idle
            }
            BrowseSourceListItem(
                manga = manga,
                downloadedCount = downloadedCount,
                onClick = { onMangaClick(manga) },
                onLongClick = { onMangaLongClick(manga) },
                onClickDownload = onMangaDownloadClick?.let { { it(manga) } },
                coverDownloadState = downloadState,
            )
        }

        item {
            if (mangaList.loadState.refresh is LoadState.Loading || mangaList.loadState.append is LoadState.Loading) {
                BrowseSourceLoadingItem()
            }
        }
    }
}

@Composable
private fun BrowseSourceListItem(
    manga: Manga,
    downloadedCount: Int = 0,
    onClick: () -> Unit = {},
    onLongClick: () -> Unit = onClick,
    onClickDownload: (() -> Unit)? = null,
    coverDownloadState: CoverDownloadState = CoverDownloadState.Idle,
) {
    MangaListItem(
        title = manga.title,
        coverData = MangaCover(
            mangaId = manga.id,
            sourceId = manga.source,
            isMangaFavorite = manga.favorite,
            url = manga.thumbnailUrl,
            lastModified = manga.coverLastModified,
        ),
        coverAlpha = if (manga.favorite) CommonMangaItemDefaults.BrowseFavoriteCoverAlpha else 1f,
        badge = {
            InLibraryBadge(enabled = manga.favorite)
            DownloadedBrowseBadge(count = downloadedCount)
        },
        onLongClick = onLongClick,
        onClick = onClick,
        onClickDownload = onClickDownload,
        coverDownloadState = coverDownloadState,
    )
}
