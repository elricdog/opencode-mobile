package ai.opencode.feature.session

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.files.ComposerFileStaging
import ai.opencode.core.files.PhoneFolderGrant
import ai.opencode.feature.media.WorkspaceResourceSource
import ai.opencode.server.model.AgentFileReference
import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlin.coroutines.CoroutineContext

/** One document in a user-granted phone folder. [path] is relative to the granted tree root. */
data class PhoneFileEntry(
    val documentID: String,
    val contentUri: String,
    val displayName: String,
    val path: String,
    val isDirectory: Boolean,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
)

/** The direct children of [directory], with no recursive or server-side listing. */
data class PhoneDirectoryListing(
    val directory: PhoneFileEntry,
    val entries: List<PhoneFileEntry> = emptyList(),
) {
    val path: String get() = directory.path
    val documentID: String get() = directory.documentID
    val contentUri: String get() = directory.contentUri
    val displayName: String get() = directory.displayName
    val isDirectory: Boolean get() = directory.isDirectory
    val mimeType: String? get() = directory.mimeType
    val sizeBytes: Long? get() = directory.sizeBytes
}

/** Canonical virtual-path operations shared by the SAF client and browser reducer. */
object PhoneFiles {
    const val ROOT_PATH: String = ""
    const val STAGING_DIRECTORY_NAME: String = "LocalFiles"

    /** Returns a canonical root-relative path, or null for absolute/traversing/ambiguous input. */
    fun normalizeVirtualPath(path: String): String? {
        if (path.isEmpty()) return ROOT_PATH
        if (path.startsWith('/') || path.endsWith('/') || path.contains('\\') || path.contains('\u0000')) return null
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return segments.joinToString("/")
    }

    /** The parent of a non-root canonical path; null for the root or an invalid path. */
    fun parentVirtualPath(path: String): String? {
        val normalized = normalizeVirtualPath(path) ?: return null
        if (normalized.isEmpty()) return null
        val slash = normalized.lastIndexOf('/')
        return if (slash < 0) ROOT_PATH else normalized.substring(0, slash)
    }

    /** Appends one safe display-name segment to a canonical parent path. */
    fun childVirtualPath(parent: String, displayName: String): String? {
        val normalizedParent = normalizeVirtualPath(parent) ?: return null
        if (!isSafeVirtualSegment(displayName)) return null
        return if (normalizedParent.isEmpty()) displayName else "$normalizedParent/$displayName"
    }

    /** The root directory entry; its content URI is the granted tree URI itself. */
    fun rootEntry(grant: PhoneFolderGrant): PhoneFileEntry {
        val fallbackName = grant.rootDocumentID.substringAfterLast('/').ifEmpty { grant.rootDocumentID }
        return PhoneFileEntry(
            documentID = grant.rootDocumentID,
            contentUri = grant.uri,
            displayName = grant.displayName?.takeIf { it.isNotBlank() } ?: fallbackName,
            path = ROOT_PATH,
            isDirectory = true,
            mimeType = Document.MIME_TYPE_DIR,
            sizeBytes = null,
        )
    }

    internal fun isSafeVirtualSegment(segment: String): Boolean =
        segment.isNotEmpty() && segment != "." && segment != ".." &&
            !segment.contains('/') && !segment.contains('\\') && !segment.contains('\u0000')
}

/**
 * Phone-local SAF operations. The default handlers are inert test values; live handlers resolve
 * [AppContext] and perform provider and cache I/O on [Dispatchers.IO].
 */
class PhoneFileClient(
    val createGrantHandler: suspend (resultCode: Int, data: Intent?) -> PhoneFolderGrant? = { _, _ -> null },
    val listHandler: suspend (grant: PhoneFolderGrant, path: String) -> PhoneDirectoryListing? = { _, _ -> null },
    val resolveHandler: suspend (grant: PhoneFolderGrant, path: String) -> PhoneFileEntry? = { _, _ -> null },
    val readHandler: suspend (
        grant: PhoneFolderGrant,
        path: String,
        block: (InputStream) -> Unit,
    ) -> Boolean = { _, _, _ -> false },
    val stageHandler: suspend (
        grant: PhoneFolderGrant,
        path: String,
        maximumBytes: Long,
        isCancelled: () -> Boolean,
    ) -> ComposerFileStaging.BoundedStageResult = { _, _, _, _ ->
        ComposerFileStaging.BoundedStageResult.Unavailable
    },
    val readEntryHandler: suspend (
        grant: PhoneFolderGrant,
        entry: PhoneFileEntry,
        block: (InputStream) -> Unit,
    ) -> Boolean = { _, _, _ -> false },
    val stageEntryHandler: suspend (
        grant: PhoneFolderGrant,
        entry: PhoneFileEntry,
        maximumBytes: Long,
        isCancelled: () -> Boolean,
    ) -> ComposerFileStaging.BoundedStageResult = { _, _, _, _ ->
        ComposerFileStaging.BoundedStageResult.Unavailable
    },
) {
    /** Persists only an offered, persistable read grant from an ACTION_OPEN_DOCUMENT_TREE result. */
    suspend fun createGrant(resultCode: Int, data: Intent?): PhoneFolderGrant? = createGrantHandler(resultCode, data)

    /** Lists direct children, or returns null when the grant/path/document is unavailable. */
    suspend fun list(grant: PhoneFolderGrant, path: String): PhoneDirectoryListing? = listHandler(grant, path)

    /** Resolves a canonical path by walking direct children from the granted root. */
    suspend fun resolve(grant: PhoneFolderGrant, path: String): PhoneFileEntry? = resolveHandler(grant, path)

    /** Opens a resolved document and runs [block] on the live client's IO dispatcher. */
    suspend fun read(grant: PhoneFolderGrant, path: String, block: (InputStream) -> Unit): Boolean =
        readHandler(grant, path, block)

    /** Opens the exact listed document, rather than resolving its name again. */
    suspend fun read(grant: PhoneFolderGrant, entry: PhoneFileEntry, block: (InputStream) -> Unit): Boolean =
        readEntryHandler(grant, entry, block)

    /** Stages a resolved file into cacheDir/LocalFiles through [ComposerFileStaging.stageBounded]. */
    suspend fun stage(
        grant: PhoneFolderGrant,
        path: String,
        maximumBytes: Long,
        isCancelled: () -> Boolean = { false },
    ): ComposerFileStaging.BoundedStageResult = stageHandler(grant, path, maximumBytes, isCancelled)

    /** Stages the exact listed document into private cache storage. */
    suspend fun stage(
        grant: PhoneFolderGrant,
        entry: PhoneFileEntry,
        maximumBytes: Long,
        isCancelled: () -> Boolean = { false },
    ): ComposerFileStaging.BoundedStageResult = stageEntryHandler(grant, entry, maximumBytes, isCancelled)

    /** Reads at most [maximumBytes], returning null for an unavailable file, cancellation, or overflow. */
    suspend fun readBytes(grant: PhoneFolderGrant, path: String, maximumBytes: Long): ByteArray? =
        readBytes(maximumBytes) { block -> read(grant, path, block) }

    /** Reads the exact listed document, bounded by [maximumBytes]. */
    suspend fun readBytes(grant: PhoneFolderGrant, entry: PhoneFileEntry, maximumBytes: Long): ByteArray? =
        readBytes(maximumBytes) { block -> read(grant, entry, block) }

    private suspend fun readBytes(
        maximumBytes: Long,
        open: suspend ((InputStream) -> Unit) -> Boolean,
    ): ByteArray? {
        require(maximumBytes >= 0)
        val coroutine = currentCoroutineContext()
        var bytes: ByteArray? = null
        var tooLarge = false
        val opened = open { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (coroutine.isActive && !tooLarge) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                total += count
                if (total > maximumBytes) {
                    tooLarge = true
                    break
                }
                output.write(buffer, 0, count)
            }
            if (coroutine.isActive && !tooLarge) bytes = output.toByteArray()
        }
        return if (opened && !tooLarge && coroutine.isActive) bytes else null
    }

    companion object Key : DependencyKey<PhoneFileClient> {
        override val liveValue: PhoneFileClient by lazy {
            val context = dependency(AppContext).applicationContext
            PhoneFileClient(
                createGrantHandler = { resultCode, data ->
                    withContext(Dispatchers.IO) { grantFromDocumentTreeResult(context, resultCode, data) }
                },
                listHandler = { grant, path ->
                    withContext(Dispatchers.IO) { listPhoneDirectory(context, grant, path) }
                },
                resolveHandler = { grant, path ->
                    withContext(Dispatchers.IO) { resolvePhoneFile(context, grant, path) }
                },
                readHandler = { grant, path, block ->
                    withContext(Dispatchers.IO) { readPhoneFile(context, grant, path, block) }
                },
                stageHandler = { grant, path, maximumBytes, isCancelled ->
                    val coroutine = currentCoroutineContext()
                    val outcome = withContext(Dispatchers.IO) {
                        stagePhoneFile(context, grant, path, maximumBytes, isCancelled, coroutine)
                    }
                    if (outcome is ComposerFileStaging.BoundedStageResult.Staged && !coroutine.isActive) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            ComposerFileStaging.discard(
                                outcome.file.url,
                                File(context.cacheDir, PhoneFiles.STAGING_DIRECTORY_NAME),
                            )
                        }
                        ComposerFileStaging.BoundedStageResult.Cancelled
                    } else {
                        outcome
                    }
                },
                readEntryHandler = { grant, entry, block ->
                    withContext(Dispatchers.IO) { readPhoneEntry(context, grant, entry, block) }
                },
                stageEntryHandler = { grant, entry, maximumBytes, isCancelled ->
                    val coroutine = currentCoroutineContext()
                    val outcome = withContext(Dispatchers.IO) {
                        stagePhoneEntry(context, grant, entry, maximumBytes, isCancelled, coroutine)
                    }
                    if (outcome is ComposerFileStaging.BoundedStageResult.Staged && !coroutine.isActive) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            ComposerFileStaging.discard(
                                outcome.file.url,
                                File(context.cacheDir, PhoneFiles.STAGING_DIRECTORY_NAME),
                            )
                        }
                        ComposerFileStaging.BoundedStageResult.Cancelled
                    } else {
                        outcome
                    }
                },
            )
        }

        override val testValue: PhoneFileClient = PhoneFileClient()
    }
}

/** Reads HTML resources only below one granted tree, never through a server workspace path. */
class PhoneWorkspaceResourceSource(
    private val grant: PhoneFolderGrant,
    private val initialDocument: PhoneFileEntry? = null,
    private val client: PhoneFileClient = dependency(PhoneFileClient),
) : WorkspaceResourceSource {
    override suspend fun read(relativePath: String): ByteArray? {
        val path = PhoneFiles.normalizeVirtualPath(relativePath) ?: return null
        val initial = initialDocument?.takeIf { it.path == path }
        return if (initial != null) {
            client.readBytes(grant, initial, MAX_RESOURCE_BYTES)
        } else {
            client.readBytes(grant, path, MAX_RESOURCE_BYTES)
        }
    }

    override fun mimeType(relativePath: String): String = AgentFileReference(relativePath).mime

    private companion object {
        const val MAX_RESOURCE_BYTES = 16L * 1024 * 1024
    }
}

private fun grantFromDocumentTreeResult(
    context: Context,
    resultCode: Int,
    data: Intent?,
): PhoneFolderGrant? {
    if (resultCode != Activity.RESULT_OK) return null
    val intent = data ?: return null
    val treeUri = intent.data ?: return null
    if (treeUri.scheme != ContentResolver.SCHEME_CONTENT || !DocumentsContract.isTreeUri(treeUri)) return null
    val offered = intent.flags
    if (offered and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0 ||
        offered and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0
    ) return null
    val rootID = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        ?.takeIf { it.isNotEmpty() } ?: return null
    val persisted = runCatching {
        context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.isSuccess
    if (!persisted) return null
    val documentUri = runCatching { DocumentsContract.buildDocumentUriUsingTree(treeUri, rootID) }.getOrNull()
        ?: return null
    val fallbackName = rootID.substringAfterLast('/').ifEmpty { rootID }
    val displayName = queryPhoneDisplayName(context.contentResolver, documentUri) ?: fallbackName
    return PhoneFolderGrant(treeUri.toString(), rootID, displayName)
}

private fun listPhoneDirectory(
    context: Context,
    grant: PhoneFolderGrant,
    path: String,
): PhoneDirectoryListing? {
    val tree = grantedTree(grant) ?: return null
    val normalized = PhoneFiles.normalizeVirtualPath(path) ?: return null
    val directory = resolvePhoneFile(context, tree, grant, normalized) ?: return null
    if (!directory.isDirectory) return null
    val entries = listPhoneChildren(context, tree, directory) ?: return null
    return PhoneDirectoryListing(directory, entries)
}

private fun resolvePhoneFile(
    context: Context,
    grant: PhoneFolderGrant,
    path: String,
): PhoneFileEntry? {
    val tree = grantedTree(grant) ?: return null
    return resolvePhoneFile(context, tree, grant, path)
}

private fun resolvePhoneFile(
    context: Context,
    tree: Uri,
    grant: PhoneFolderGrant,
    path: String,
): PhoneFileEntry? {
    val normalized = PhoneFiles.normalizeVirtualPath(path) ?: return null
    var current = PhoneFiles.rootEntry(grant)
    if (normalized.isEmpty()) return current
    for (segment in normalized.split('/')) {
        val children = listPhoneChildren(context, tree, current) ?: return null
        val match = children.filter { it.displayName == segment }
        if (match.size != 1) return null
        current = match.single()
    }
    return current
}

private fun listPhoneChildren(
    context: Context,
    tree: Uri,
    parent: PhoneFileEntry,
): List<PhoneFileEntry>? {
    val childrenUri = runCatching { DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.documentID) }.getOrNull()
        ?: return null
    val projection = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE,
    )
    val candidates = context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
        val result = mutableListOf<PhoneFileEntry>()
        while (cursor.moveToNext()) {
            val documentID = cursor.string(Document.COLUMN_DOCUMENT_ID)?.takeIf { it.isNotEmpty() } ?: continue
            val displayName = cursor.string(Document.COLUMN_DISPLAY_NAME)
                ?: documentID.substringAfterLast('/')
            if (!PhoneFiles.isSafeVirtualSegment(displayName)) continue
            val path = PhoneFiles.childVirtualPath(parent.path, displayName) ?: continue
            val contentUri = runCatching {
                DocumentsContract.buildDocumentUriUsingTree(tree, documentID).toString()
            }.getOrNull() ?: continue
            val mimeType = cursor.string(Document.COLUMN_MIME_TYPE)
            val size = cursor.long(Document.COLUMN_SIZE)?.takeIf { it >= 0 }
            result += PhoneFileEntry(
                documentID = documentID,
                contentUri = contentUri,
                displayName = displayName,
                path = path,
                isDirectory = mimeType == Document.MIME_TYPE_DIR,
                mimeType = mimeType,
                sizeBytes = size,
            )
        }
        result
    } ?: return null
    val pathCounts = candidates.groupingBy { it.path }.eachCount()
    return candidates.filter { pathCounts.getValue(it.path) == 1 }.sortedWith(
        compareBy<PhoneFileEntry> { if (it.isDirectory) 0 else 1 }.thenBy { it.displayName },
    )
}

private fun readPhoneFile(
    context: Context,
    grant: PhoneFolderGrant,
    path: String,
    block: (InputStream) -> Unit,
): Boolean {
    val entry = resolvePhoneFile(context, grant, path) ?: return false
    if (entry.isDirectory) return false
    val uri = readableDocumentUri(entry) ?: return false
    val input = context.contentResolver.openInputStream(uri) ?: return false
    input.use { block(it) }
    return true
}

private fun readPhoneEntry(
    context: Context,
    grant: PhoneFolderGrant,
    entry: PhoneFileEntry,
    block: (InputStream) -> Unit,
): Boolean {
    if (!isEntryInGrant(context, grant, entry)) return false
    val uri = readableDocumentUri(entry) ?: return false
    val input = context.contentResolver.openInputStream(uri) ?: return false
    input.use { block(it) }
    return true
}

private fun canonicalDocumentInGrant(grant: PhoneFolderGrant, entry: PhoneFileEntry): Boolean {
    if (entry.isDirectory || entry.documentID.isEmpty()) return false
    val tree = grantedTree(grant) ?: return false
    val expected = runCatching {
        DocumentsContract.buildDocumentUriUsingTree(tree, entry.documentID).toString()
    }.getOrNull() ?: return false
    return entry.contentUri == expected && readableDocumentUri(entry) != null
}

private fun isEntryInGrant(context: Context, grant: PhoneFolderGrant, entry: PhoneFileEntry): Boolean {
    val path = PhoneFiles.normalizeVirtualPath(entry.path) ?: return false
    if (path != entry.path || PhoneFiles.parentVirtualPath(path) == null || !canonicalDocumentInGrant(grant, entry)) return false
    val resolved = resolvePhoneFile(context, grant, path) ?: return false
    return !resolved.isDirectory && resolved.documentID == entry.documentID && resolved.contentUri == entry.contentUri
}

private fun stagePhoneFile(
    context: Context,
    grant: PhoneFolderGrant,
    path: String,
    maximumBytes: Long,
    isCancelled: () -> Boolean,
    coroutine: CoroutineContext,
): ComposerFileStaging.BoundedStageResult {
    if (maximumBytes < 0 || PhoneFiles.normalizeVirtualPath(path) == null) {
        return ComposerFileStaging.BoundedStageResult.Rejected
    }
    val entry = resolvePhoneFile(context, grant, path) ?: return ComposerFileStaging.BoundedStageResult.Unavailable
    if (entry.isDirectory) return ComposerFileStaging.BoundedStageResult.Rejected
    val uri = readableDocumentUri(entry) ?: return ComposerFileStaging.BoundedStageResult.Rejected
    return stagePhoneDocument(context, entry, uri, maximumBytes, isCancelled, coroutine)
}

private fun stagePhoneEntry(
    context: Context,
    grant: PhoneFolderGrant,
    entry: PhoneFileEntry,
    maximumBytes: Long,
    isCancelled: () -> Boolean,
    coroutine: CoroutineContext,
): ComposerFileStaging.BoundedStageResult {
    if (maximumBytes < 0) return ComposerFileStaging.BoundedStageResult.Rejected
    if (!isEntryInGrant(context, grant, entry)) return ComposerFileStaging.BoundedStageResult.Unavailable
    val uri = readableDocumentUri(entry) ?: return ComposerFileStaging.BoundedStageResult.Rejected
    return stagePhoneDocument(context, entry, uri, maximumBytes, isCancelled, coroutine)
}

private fun stagePhoneDocument(
    context: Context,
    entry: PhoneFileEntry,
    uri: Uri,
    maximumBytes: Long,
    isCancelled: () -> Boolean,
    coroutine: CoroutineContext,
): ComposerFileStaging.BoundedStageResult {
    val directory = File(context.cacheDir, PhoneFiles.STAGING_DIRECTORY_NAME)
    val outcome = ComposerFileStaging.stageBounded(
        context.contentResolver,
        uri,
        entry.displayName,
        maximumBytes = maximumBytes,
        isCancelled = { !coroutine.isActive || isCancelled() },
        directory = directory,
    )
    if (outcome is ComposerFileStaging.BoundedStageResult.Staged && (!coroutine.isActive || isCancelled())) {
        ComposerFileStaging.discard(outcome.file.url, directory)
        return ComposerFileStaging.BoundedStageResult.Cancelled
    }
    return outcome
}

private fun readableDocumentUri(entry: PhoneFileEntry): Uri? {
    val uri = runCatching { Uri.parse(entry.contentUri) }.getOrNull() ?: return null
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
    val documentID = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
    return uri.takeIf { documentID == entry.documentID }
}

private fun grantedTree(grant: PhoneFolderGrant): Uri? {
    if (grant.rootDocumentID.isEmpty()) return null
    val uri = runCatching { Uri.parse(grant.uri) }.getOrNull() ?: return null
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || !DocumentsContract.isTreeUri(uri)) return null
    val rootID = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    return uri.takeIf { rootID == grant.rootDocumentID }
}

private fun queryPhoneDisplayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
    resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
        cursor.string(Document.COLUMN_DISPLAY_NAME)?.takeIf { it.isNotBlank() }
    }
}.getOrNull()

private fun Cursor.string(column: String): String? = runCatching {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) null else getString(index)
}.getOrNull()

private fun Cursor.long(column: String): Long? = runCatching {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) null else getLong(index)
}.getOrNull()
