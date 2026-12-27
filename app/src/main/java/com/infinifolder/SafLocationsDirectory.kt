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
