package eu.kanade.presentation.browse.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import eu.kanade.tachiyomi.R
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.CollectionsBookmark
import tachiyomi.presentation.core.components.Badge
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
internal fun InLibraryBadge(enabled: Boolean) {
    if (enabled) {
        Badge(
            imageVector = MaterialSymbols.Rounded.CollectionsBookmark,
        )
    }
}

@Composable
internal fun DownloadedBrowseBadge(count: Int) {
    if (count > 0) {
        val text = if (count == 1) {
            androidStringResource(R.string.browse_downloaded_badge)
        } else {
            androidStringResource(R.string.browse_downloaded_badge_count, count)
        }
        Badge(
            text = text,
            color = MaterialTheme.colorScheme.tertiary,
            textColor = MaterialTheme.colorScheme.onTertiary,
        )
    }
}
