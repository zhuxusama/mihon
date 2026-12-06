package tachiyomi.source.local

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * Lightweight metadata entry returned by a single batched directory query.
 * Avoids per-property IPC calls (`isDirectory`, `name`, `lastModified`, `length`) on Android SAF.
 */
data class FastChildEntry(
    val name: String,
    val isDirectory: Boolean,
    val lastModified: Long,
    val sizeBytes: Long,
    val uriString: String,
    val documentId: String? = null,
    val rawFile: File? = null,
)

/**
 * Everything-inspired fast directory scanner for Android storage.
 *
 * - On `file://` URIs, uses native [File.listFiles] directly.
 * - On Android SAF (`content://` tree URIs), uses a single [DocumentsContract.buildChildDocumentsUriUsingTree]
 *   query projecting `(DOCUMENT_ID, DISPLAY_NAME, MIME_TYPE, LAST_MODIFIED, SIZE)` so an entire folder's
 *   entries and metadata are fetched in ONE Binder IPC call instead of `N * 4` queries via `UniFile`.
 * - Falls back gracefully to [UniFile.listFiles] if a provider does not support tree queries.
 */
@Inject
@SingleIn(AppScope::class)
class FastDownloadsScanner(
    private val context: Context,
) {

    data class RootHandle(
        val downloadsDir: UniFile,
        val treeUri: Uri?,
        val rootDocumentId: String?,
        val rawRootDir: File?,
    )

    fun openRoot(downloadsDir: UniFile): RootHandle {
        val uri = downloadsDir.uri
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val path = uri.path
            val file = path?.let(::File)?.takeIf { it.isDirectory && it.canRead() }
            if (file != null) {
                return RootHandle(
                    downloadsDir = downloadsDir,
                    treeUri = null,
                    rootDocumentId = null,
                    rawRootDir = file,
                )
            }
        }

        if (uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(uri)) {
            val docId = try {
                if (DocumentsContract.isDocumentUri(context, uri)) {
                    DocumentsContract.getDocumentId(uri)
                } else {
                    DocumentsContract.getTreeDocumentId(uri)
                }
            } catch (_: Exception) {
                null
            }
            if (docId != null) {
                return RootHandle(
                    downloadsDir = downloadsDir,
                    treeUri = uri,
                    rootDocumentId = docId,
                    rawRootDir = null,
                )
            }
        }

        return RootHandle(
            downloadsDir = downloadsDir,
            treeUri = null,
            rootDocumentId = null,
            rawRootDir = null,
        )
    }

    fun listRootChildren(root: RootHandle): List<FastChildEntry> {
        if (root.rawRootDir != null) {
            return listRawDir(root.rawRootDir)
        }
        if (root.treeUri != null && root.rootDocumentId != null) {
            queryDocumentChildren(root.treeUri, root.rootDocumentId)?.let { return it }
        }
        return listUniFileChildren(root.downloadsDir)
    }

    fun listChildren(root: RootHandle, parent: FastChildEntry): List<FastChildEntry> {
        if (!parent.isDirectory) return emptyList()
        if (parent.rawFile != null) {
            return listRawDir(parent.rawFile)
        }
        if (root.treeUri != null && parent.documentId != null) {
            queryDocumentChildren(root.treeUri, parent.documentId)?.let { return it }
        }
        val uniFile = UniFile.fromUri(context, parent.uriString.toUri()) ?: return emptyList()
        return listUniFileChildren(uniFile)
    }

    fun findChild(root: RootHandle, parent: FastChildEntry?, name: String): FastChildEntry? {
        val children = if (parent == null) {
            listRootChildren(root)
        } else {
            listChildren(root, parent)
        }
        return children.firstOrNull { it.name == name }
    }

    /**
     * Recursively calculates total byte size under [entry] using batched queries.
     * Depth is bounded to protect against malformed or cyclic directory trees.
     */
    fun computeSizeBytes(root: RootHandle, entry: FastChildEntry, maxDepth: Int = 4): Long {
        if (!entry.isDirectory) return entry.sizeBytes.coerceAtLeast(0L)
        if (maxDepth <= 0) return 0L

        var total = 0L
        val children = listChildren(root, entry)
        for (child in children) {
            total += if (child.isDirectory) {
                computeSizeBytes(root, child, maxDepth - 1)
            } else {
                child.sizeBytes.coerceAtLeast(0L)
            }
        }
        return total
    }

    fun deleteEntry(entry: FastChildEntry): Boolean {
        return try {
            if (entry.rawFile != null) {
                entry.rawFile.deleteRecursively()
            } else {
                val uri = entry.uriString.toUri()
                UniFile.fromUri(context, uri)?.delete()
                    ?: DocumentsContract.deleteDocument(context.contentResolver, uri)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to delete entry: ${entry.name}" }
            false
        }
    }

    private fun listRawDir(dir: File): List<FastChildEntry> {
        return try {
            val files = dir.listFiles() ?: return emptyList()
            ArrayList<FastChildEntry>(files.size).apply {
                for (file in files) {
                    val isDir = file.isDirectory
                    add(
                        FastChildEntry(
                            name = file.name,
                            isDirectory = isDir,
                            lastModified = file.lastModified(),
                            sizeBytes = if (isDir) 0L else file.length().coerceAtLeast(0L),
                            uriString = Uri.fromFile(file).toString(),
                            documentId = null,
                            rawFile = file,
                        ),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to list raw directory: ${dir.absolutePath}" }
            emptyList()
        }
    }

    private fun queryDocumentChildren(treeUri: Uri, parentDocumentId: String): List<FastChildEntry>? {
        val childrenUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        } catch (_: Exception) {
            return null
        }

        return try {
            context.contentResolver.query(childrenUri, PROJECTION, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

                if (idIdx < 0 || nameIdx < 0) return null

                val results = ArrayList<FastChildEntry>(cursor.count.coerceAtLeast(0))
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idIdx) ?: continue
                    val name = cursor.getString(nameIdx) ?: continue
                    val mime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else null
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val lastMod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    val size = if (!isDir && sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    results.add(
                        FastChildEntry(
                            name = name,
                            isDirectory = isDir,
                            lastModified = lastMod,
                            sizeBytes = size,
                            uriString = docUri.toString(),
                            documentId = docId,
                            rawFile = null,
                        ),
                    )
                }
                results
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "DocumentsContract batch query failed for $parentDocumentId" }
            null
        }
    }

    private fun listUniFileChildren(dir: UniFile): List<FastChildEntry> {
        return try {
            val files = dir.listFiles().orEmpty()
            ArrayList<FastChildEntry>(files.size).apply {
                for (file in files) {
                    val name = file.name ?: continue
                    val isDir = file.isDirectory
                    add(
                        FastChildEntry(
                            name = name,
                            isDirectory = isDir,
                            lastModified = file.lastModified(),
                            sizeBytes = if (isDir) 0L else file.length().coerceAtLeast(0L),
                            uriString = file.uri.toString(),
                            documentId = null,
                            rawFile = null,
                        ),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "UniFile.listFiles failed for ${dir.uri}" }
            emptyList()
        }
    }

    companion object {
        private val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )

        private val IMAGE_EXTENSIONS = setOf(
            "jpg",
            "jpeg",
            "png",
            "webp",
            "gif",
            "avif",
            "heif",
            "heic",
            "bmp",
            "jxl",
        )

        private val ARCHIVE_EXTENSIONS = setOf(
            "zip",
            "cbz",
            "rar",
            "cbr",
            "7z",
            "cb7",
            "tar",
            "cbt",
        )

        fun extensionOf(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot in 1 until name.lastIndex) name.substring(dot + 1).lowercase() else ""
        }

        fun nameWithoutExtensionOf(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0) name.substring(0, dot) else name
        }

        fun isImageFileName(name: String): Boolean = extensionOf(name) in IMAGE_EXTENSIONS

        fun isArchiveFileName(name: String): Boolean = extensionOf(name) in ARCHIVE_EXTENSIONS

        fun isEpubFileName(name: String): Boolean = extensionOf(name) == "epub"
    }
}
