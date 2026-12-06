package eu.kanade.presentation.library.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.R
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Download

enum class CoverDownloadState {
    Idle,
    Fetching,
    Queued,
    Downloaded,
}

@Composable
internal fun CoverDownloadButton(
    state: CoverDownloadState,
    size: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = when (state) {
        CoverDownloadState.Downloaded -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.9f)
        CoverDownloadState.Fetching,
        CoverDownloadState.Queued,
        -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f)
        CoverDownloadState.Idle -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)
    }
    val contentColor = when (state) {
        CoverDownloadState.Downloaded -> contentColorFor(MaterialTheme.colorScheme.tertiaryContainer)
        CoverDownloadState.Fetching,
        CoverDownloadState.Queued,
        -> contentColorFor(MaterialTheme.colorScheme.primaryContainer)
        CoverDownloadState.Idle -> contentColorFor(MaterialTheme.colorScheme.secondaryContainer)
    }

    Box(modifier = modifier) {
        FilledIconButton(
            onClick = onClick,
            enabled = state != CoverDownloadState.Fetching,
            shape = MaterialTheme.shapes.small,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = containerColor,
                contentColor = contentColor,
                disabledContainerColor = containerColor,
                disabledContentColor = contentColor,
            ),
            modifier = Modifier.size(size),
        ) {
            when (state) {
                CoverDownloadState.Fetching,
                CoverDownloadState.Queued,
                -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(iconSize - 2.dp),
                        strokeWidth = 2.dp,
                        color = contentColor,
                    )
                }
                CoverDownloadState.Downloaded -> {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Check,
                        contentDescription = stringResource(R.string.cover_download_action),
                        modifier = Modifier.size(iconSize),
                    )
                }
                CoverDownloadState.Idle -> {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Download,
                        contentDescription = stringResource(R.string.cover_download_action),
                        modifier = Modifier.size(iconSize),
                    )
                }
            }
        }
    }
}

@Composable
internal fun CoverDeleteButton(
    size: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        FilledIconButton(
            onClick = onClick,
            shape = MaterialTheme.shapes.small,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.9f),
                contentColor = contentColorFor(MaterialTheme.colorScheme.errorContainer),
            ),
            modifier = Modifier.size(size),
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Delete,
                contentDescription = stringResource(R.string.downloaded_source_delete_action),
                modifier = Modifier.size(iconSize),
            )
        }
    }
}
