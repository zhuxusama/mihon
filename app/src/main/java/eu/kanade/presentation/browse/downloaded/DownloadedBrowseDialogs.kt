package eu.kanade.presentation.browse.downloaded

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.R
import mihon.domain.download.DownloadedDuplicateGroup
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.OpenInNew
import mihon.icons.materialsymbols.rounded.Delete
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.source.local.CachedDownloadedManga
import tachiyomi.source.local.DownloadedIndexSnapshot
import tachiyomi.source.local.ResidualTmpEntry
import tachiyomi.source.local.TmpCleanupScanResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
fun DeleteDownloadedEntriesDialog(
    entries: List<CachedDownloadedManga>,
    initialClearHistory: Boolean,
    onDismissRequest: () -> Unit,
    onConfirm: (clearHistory: Boolean) -> Unit,
) {
    val context = LocalContext.current
    var clearHistory by remember(entries, initialClearHistory) { mutableStateOf(initialClearHistory) }
    val estimatedBytes = remember(entries) { entries.sumOf { it.sizeBytes.coerceAtLeast(0L) } }

    val message = if (entries.size == 1) {
        androidStringResource(R.string.downloaded_source_delete_message, entries.first().title)
    } else if (estimatedBytes > 0L) {
        androidStringResource(
            R.string.downloaded_source_batch_delete_message_with_size,
            entries.size,
            Formatter.formatShortFileSize(context, estimatedBytes),
        )
    } else {
        androidStringResource(R.string.downloaded_source_batch_delete_message, entries.size)
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = if (entries.size == 1) {
                    androidStringResource(R.string.downloaded_source_delete_title)
                } else {
                    androidStringResource(R.string.downloaded_source_batch_delete_title, entries.size)
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text = message)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { clearHistory = !clearHistory }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = clearHistory,
                        onCheckedChange = { clearHistory = it },
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = androidStringResource(R.string.downloaded_source_delete_clear_history),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(clearHistory) }) {
                Text(
                    text = stringResource(MR.strings.action_delete),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
fun DownloadedDuplicatesDialog(
    groups: List<DownloadedDuplicateGroup>,
    onOpenEntry: (CachedDownloadedManga) -> Unit,
    onDeleteEntry: (CachedDownloadedManga) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = androidStringResource(
                    R.string.downloaded_source_duplicates_title,
                    groups.size,
                ),
            )
        },
        text = {
            if (groups.isEmpty()) {
                Text(text = androidStringResource(R.string.downloaded_source_duplicates_empty))
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items = groups, key = { it.normalizedKey }) { group ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = group.displayTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            group.entries.forEach { entry ->
                                val detailParts = buildList {
                                    add(entry.sourceDirName)
                                    add(
                                        androidStringResource(
                                            R.string.downloaded_source_chapter_badge,
                                            entry.chapterCount,
                                        ),
                                    )
                                    if (entry.sizeBytes >= 0L) {
                                        add(Formatter.formatShortFileSize(context, entry.sizeBytes))
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = entry.title,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = detailParts.joinToString(" · "),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    IconButton(
                                        onClick = { onOpenEntry(entry) },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            imageVector = MaterialSymbols.AutoMirroredRounded.OpenInNew,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    IconButton(
                                        onClick = { onDeleteEntry(entry) },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            imageVector = MaterialSymbols.Rounded.Delete,
                                            contentDescription = stringResource(MR.strings.action_delete),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = androidStringResource(R.string.downloaded_source_close))
            }
        },
    )
}

@Composable
fun DownloadedTmpCleanupDialog(
    isLoading: Boolean,
    result: TmpCleanupScanResult?,
    onConfirmCleanup: (List<ResidualTmpEntry>) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val items = result?.items.orEmpty()
    val totalSize = result?.totalSizeBytes ?: 0L

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(text = androidStringResource(R.string.downloaded_source_cleanup_tmp))
        },
        text = {
            when {
                isLoading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(text = androidStringResource(R.string.downloaded_source_cleanup_scanning))
                    }
                }
                items.isEmpty() -> {
                    Text(text = androidStringResource(R.string.downloaded_source_cleanup_empty))
                }
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = androidStringResource(
                                R.string.downloaded_source_cleanup_summary,
                                items.size,
                                Formatter.formatShortFileSize(context, totalSize),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(items = items) { item ->
                                val tag = if (item.isEmptyDir) {
                                    androidStringResource(R.string.downloaded_source_cleanup_tag_empty)
                                } else {
                                    Formatter.formatShortFileSize(context, item.sizeBytes)
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = item.displayName,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = tag,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!isLoading && items.isNotEmpty()) {
                TextButton(onClick = { onConfirmCleanup(items) }) {
                    Text(
                        text = androidStringResource(R.string.downloaded_source_cleanup_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else {
                TextButton(onClick = onDismissRequest) {
                    Text(text = androidStringResource(R.string.downloaded_source_close))
                }
            }
        },
        dismissButton = {
            if (!isLoading && items.isNotEmpty()) {
                TextButton(onClick = onDismissRequest) {
                    Text(text = stringResource(MR.strings.action_cancel))
                }
            }
        },
    )
}

@Composable
fun DownloadedCacheInfoDialog(
    snapshot: DownloadedIndexSnapshot,
    onScanIncremental: () -> Unit,
    onAnalyzeStorage: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val watermarkText = if (snapshot.watermarkTimestamp > 0L) {
        dateFormat.format(Date(snapshot.watermarkTimestamp))
    } else {
        androidStringResource(R.string.downloaded_source_watermark_none)
    }
    val analyzedCount = remember(snapshot) { snapshot.entries.count { it.sizeBytes >= 0L } }
    val totalBytes = remember(snapshot) { snapshot.entries.sumOf { it.sizeBytes.coerceAtLeast(0L) } }
    val pathText = snapshot.baseDisplayPath ?: snapshot.baseDirUri ?: "-"
    val sourceCounts = remember(snapshot) {
        snapshot.entries
            .groupingBy { it.sourceDirName }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(text = androidStringResource(R.string.downloaded_source_cache_info))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = androidStringResource(R.string.downloaded_source_info_path, pathText),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = androidStringResource(
                        R.string.downloaded_source_info_count,
                        snapshot.entries.size,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = if (analyzedCount > 0) {
                        androidStringResource(
                            R.string.downloaded_source_info_size,
                            Formatter.formatShortFileSize(context, totalBytes),
                            analyzedCount,
                            snapshot.entries.size,
                        )
                    } else {
                        androidStringResource(R.string.downloaded_source_info_size_not_analyzed)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = androidStringResource(R.string.downloaded_source_info_watermark, watermarkText),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (sourceCounts.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(items = sourceCounts) { (sourceName, count) ->
                            Text(
                                text = "• $sourceName: $count",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = {
                        onDismissRequest()
                        onAnalyzeStorage()
                    },
                ) {
                    Text(text = androidStringResource(R.string.downloaded_source_storage_analysis_short))
                }
                TextButton(
                    onClick = {
                        onDismissRequest()
                        onScanIncremental()
                    },
                ) {
                    Text(text = androidStringResource(R.string.downloaded_source_scan_incremental_short))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = androidStringResource(R.string.downloaded_source_close))
            }
        },
    )
}
