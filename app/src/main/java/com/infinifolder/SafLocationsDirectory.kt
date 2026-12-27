package com.infinifolder

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceMetadata
import com.infinifolder.model.ProviderResult
import com.infinifolder.storage.StorageRuntime
import io.github.gretchycat.infiniselect.DocumentAccess
import io.github.gretchycat.infiniselect.StorageAccess
import java.util.Locale

/** Live virtual directory containing the provider-backed folders this app can still access. */
internal object SafLocationsDirectory {
    private const val DIRECTORY_MIME = DocumentsContract.Document.MIME_TYPE_DIR

    /** Canonical SAF route shared by the main and hosted browsers. */
    fun breadcrumbRoute(
        context: Context,
        runtime: StorageRuntime,
        target: Uri,
        fallbackName: String,
    ): List<Pair<Uri, String>>? {
        if (!target.scheme.equals("content", true) || target.authority == StorageDocumentsProvider.AUTHORITY) return null
        val targetId = runCatching { DocumentAccess.getDocumentId(target) }.getOrNull()
            ?: runCatching { DocumentAccess.getTreeDocumentId(target) }.getOrNull()
            ?: return null
        val permissions = runCatching { StorageAccess.persistedPermissions(context) }.getOrDefault(emptyList())
        for (permission in permissions) {
            val tree = permission.uri
            if (!permission.isReadPermission || tree.authority != target.authority || !DocumentAccess.isTreeUri(tree)) continue
            val rootId = runCatching { DocumentAccess.getTreeDocumentId(tree) }.getOrNull() ?: continue
            val authorized = runCatching { DocumentAccess.buildDocumentUriUsingTree(tree, targetId) }.getOrNull() ?: continue
            if (!runCatching { DocumentAccess.documentExists(context, authorized) }.getOrDefault(false)) continue
            val rootUri = runCatching { DocumentAccess.buildDocumentUriUsingTree(tree, rootId) }.getOrNull() ?: continue
            val reversed = mutableListOf<Pair<Uri, String>>()
            val seen = mutableSetOf<String>()
            var ref = runtime.provider.refForUri(authorized) ?: continue
            var cursor = authorized
            var reachedGrantRoot = false
            var depth = 0
            while (depth++ < 128) {
                if (!seen.add("${ref.providerId}:${ref.documentId}")) break
                val documentId = runCatching { DocumentAccess.getDocumentId(cursor) }.getOrNull()
                    ?: runCatching { DocumentAccess.getTreeDocumentId(cursor) }.getOrNull()
                val entry = (runtime.provider.stat(ref) as? ProviderResult.Success)?.value
                val name = if (documentId == targetId) fallbackName
                    else entry?.metadata?.name?.takeIf(String::isNotBlank)
                        ?: documentId?.substringAfter(':')?.substringAfterLast('/')?.ifBlank { documentId }
                        ?: "Folder"
                reversed += cursor to name
                if (documentId == rootId) {
                    reachedGrantRoot = true
                    break
                }
                val parent = (runtime.provider.parent(ref) as? ProviderResult.Success)?.value ?: break
                val parentEntry = (runtime.provider.stat(parent) as? ProviderResult.Success)?.value ?: break
                ref = parent
                cursor = parentEntry.uri
            }

            var path = if (reachedGrantRoot) reversed.asReversed() else emptyList()
            if (path.isEmpty()) {
                // Providers that support Android's path query can still supply a deep-link route
                // when no visited parent chain is available in the storage provider.
                val ids = runCatching { DocumentAccess.findDocumentPath(context.contentResolver, authorized)?.path }
                    .getOrNull().orEmpty()
                if (ids.isNotEmpty()) path = ids.mapNotNull { id ->
                    val document = runCatching { DocumentAccess.buildDocumentUriUsingTree(tree, id) }.getOrNull()
                        ?: return@mapNotNull null
                    val name = runCatching { DocumentAccess.displayName(context, document) }.getOrNull()
                        ?.takeIf(String::isNotBlank)
                        ?: if (id == targetId) fallbackName else id.substringAfter(':').substringAfterLast('/').ifBlank { id }
                    document to name
                }
            }
            if (path.isEmpty()) path = listOf(target to fallbackName)
            if (path.none { runCatching { DocumentAccess.getDocumentId(it.first) == rootId }.getOrDefault(false) }) {
                val rootName = context.getSharedPreferences("browser", Context.MODE_PRIVATE)
                    .getString("source_name_$tree", null)?.takeIf(String::isNotBlank)
                    ?: runCatching { DocumentAccess.displayName(context, rootUri) }.getOrNull()
                        ?.takeIf(String::isNotBlank)
                    ?: rootId.substringAfter(':').substringAfterLast('/').ifBlank { "SAF folder" }
                path = listOf(rootUri to rootName) + path
            }
            path = path.toMutableList().also { items -> items[items.lastIndex] = target to fallbackName }
            val safLocations = BrowserLocations.uri("saf_locations") ?: return null
            return listOf(safLocations to "SAF locations") + path
        }
        return null
    }

    fun entries(context: Context, runtime: StorageRuntime): List<ResourceEntry> {
        val prefs = context.getSharedPreferences("browser", Context.MODE_PRIVATE)
        val grants = runCatching { StorageAccess.persistedPermissions(context) }
            .getOrDefault(emptyList())
            .asSequence()
            .filter { it.isReadPermission && DocumentAccess.isTreeUri(it.uri) }
            .filterNot { it.uri.authority == StorageDocumentsProvider.AUTHORITY }
            .distinctBy { permission ->
                val treeId = runCatching { DocumentAccess.getTreeDocumentId(permission.uri) }.getOrNull()
                "${permission.uri.authority}|$treeId"
            }
            .toList()

        return grants.mapNotNull { permission ->
            val tree = permission.uri
            val rootId = runCatching { DocumentAccess.getTreeDocumentId(tree) }.getOrNull()
                ?: return@mapNotNull null
            val ref = runtime.provider.refForUri(tree) ?: return@mapNotNull null
            val document = runCatching { DocumentAccess.buildDocumentUriUsingTree(tree, rootId) }.getOrNull()
            val fallbackName = tree.authority?.substringBefore('.')?.replaceFirstChar { it.uppercase(Locale.ROOT) }
                ?.let { "$it folder" } ?: "SAF folder"
            val name = prefs.getString("source_name_$tree", null)?.takeIf(String::isNotBlank)
                ?: document?.let { runCatching { DocumentAccess.displayName(context, it) }.getOrNull() }
                    ?.takeIf(String::isNotBlank)
                ?: fallbackName
            val stat = runCatching { runtime.provider.stat(ref) as? ProviderResult.Success }
                .getOrNull()?.value
            val metadata = stat?.metadata?.copy(name = name, mimeType = DIRECTORY_MIME, isDirectory = true)
                ?: ResourceMetadata(name, DIRECTORY_MIME, null, null, true, canWrite = false)
            ResourceEntry(ref, metadata, tree)
        }.sortedBy { it.metadata.name.lowercase(Locale.ROOT) }
    }
}
