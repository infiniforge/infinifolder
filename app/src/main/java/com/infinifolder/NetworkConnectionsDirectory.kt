package com.infinifolder

import android.net.Uri
import android.provider.DocumentsContract
import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceMetadata
import com.infinifolder.model.ResourceRef
import com.infinifolder.shortcut.ShortcutInfo
import com.infinifolder.storage.ContainerUris
import com.infinifolder.storage.ProviderConnection
import com.infinifolder.storage.StorageRuntime
import java.io.File
import java.io.IOException
import java.util.Locale

/** Persisted network entries under /infini/folder/Network, using ordinary .iflink files. */
internal object NetworkConnectionsDirectory {
    const val RELATIVE_PATH = "infini/folder/Network"
    private const val DIRECTORY_MIME = DocumentsContract.Document.MIME_TYPE_DIR
    private const val LINK_MIME = ShortcutInfo.SHORTCUT_MIME
    private const val GENERATED_PREFIX = "connection-"

    fun entries(runtime: StorageRuntime): List<ResourceEntry> {
        if (!runtime.local.hasAccess()) throw SecurityException("Internal storage access is required to open /$RELATIVE_PATH")
        val directoryRef = ensureDirectory(runtime)
        val existing = (runtime.provider.list(directoryRef) as? ProviderResult.Success)?.value
            ?: throw IOException("Could not list /$RELATIVE_PATH")
        val connections = runtime.connections.list().filter { hasAccess(runtime, it) }
        val wantedNames = connections.associateBy(::fileName).keys
        val byName = existing.associateBy { it.metadata.name }

        connections.forEach { connection ->
            val name = fileName(connection)
            val target = rootUri(runtime, connection) ?: return@forEach
            val shortcut = ShortcutInfo(
                targetUri = target.toString(),
                displayNameOverride = connection.displayName,
                targetMimeType = DIRECTORY_MIME,
                targetIsDirectory = true,
            )
            val old = byName[name]
            val unchanged = old?.let { entry ->
                readShortcut(runtime, entry)?.let {
                    it.targetUri == shortcut.targetUri && it.displayNameOverride == shortcut.displayNameOverride && it.targetIsDirectory
                }
            } == true
            if (!unchanged) writeShortcut(runtime, directoryRef, old, name, shortcut)
        }

        existing.filter { it.metadata.name.startsWith(GENERATED_PREFIX) && it.metadata.name.endsWith(ShortcutInfo.SHORTCUT_EXTENSION) && it.metadata.name !in wantedNames }
            .forEach { runtime.provider.delete(it.ref) }

        return (runtime.provider.list(directoryRef) as? ProviderResult.Success)?.value.orEmpty()
            .filter { ShortcutInfo.isShortcut(it.metadata.name, it.metadata.mimeType) }
            .sortedBy { it.metadata.name.lowercase(Locale.ROOT) }
    }

    fun isConnectionLink(target: String, connections: List<ProviderConnection>): Boolean = runCatching {
        val uri = Uri.parse(target)
        ContainerUris.networkType(uri) != null && ContainerUris.resolve(uri, connections) != null
    }.getOrDefault(false)

    fun isConnectionLink(runtime: StorageRuntime, entry: ResourceEntry): Boolean = runCatching {
        val shortcut = (runtime.containerLinks.openRead(entry.ref) as? ProviderResult.Success)?.value
            ?.use { ShortcutInfo.fromJson(it.reader(Charsets.UTF_8).readText()) }
        shortcut?.let { isConnectionLink(it.targetUri, runtime.connections.list()) } == true
    }.getOrDefault(false)

    /** Virtual root -> Network -> connection -> each remote path component. */
    fun breadcrumbRoute(runtime: StorageRuntime, uri: Uri, fallbackName: String): List<Pair<Uri, String>>? {
        val bound = ContainerUris.resolve(uri, runtime.connections.list()) ?: return null
        val connection = runtime.connections.list().firstOrNull { it.id == bound.authority } ?: return null
        val root = rootUri(runtime, connection) ?: return null
        val rootPath = remotePath(connection, root) ?: return null
        val targetPath = remotePath(connection, uri) ?: return null
        val normalizedRoot = rootPath.trimEnd('/').ifEmpty { "/" }
        val normalizedTarget = targetPath.trimEnd('/').ifEmpty { "/" }
        val relative = when {
            normalizedTarget == normalizedRoot -> ""
            normalizedRoot == "/" -> normalizedTarget.trimStart('/')
            normalizedTarget.startsWith("$normalizedRoot/") -> normalizedTarget.removePrefix(normalizedRoot).trimStart('/')
            else -> return listOf(BrowserLocations.uri("network")!! to "Network", root to connection.displayName, uri to fallbackName)
        }
        val route = mutableListOf<Pair<Uri, String>>(root to connection.displayName)
        var accumulated = normalizedRoot
        relative.split('/').filter(String::isNotEmpty).forEachIndexed { index, component ->
            accumulated = if (accumulated == "/") "/$component" else "$accumulated/$component"
            val crumbUri = if (index == relative.split('/').count { it.isNotEmpty() } - 1) uri
                else withPath(connection, accumulated) ?: return null
            route += crumbUri to if (crumbUri == uri) fallbackName else component
        }
        val network = BrowserLocations.uri("network") ?: return null
        return listOf(network to "Network") + route
    }

    private fun ensureDirectory(runtime: StorageRuntime): ResourceRef {
        var parent = runtime.provider.refForUri(runtime.local.rootUri)
            ?: throw IOException("Internal storage provider is unavailable")
        var file = runtime.local.store.root
        RELATIVE_PATH.split('/').forEach { name ->
            file = File(file, name)
            val uri = runtime.local.uriFor(file)
            val child = runtime.provider.refForUri(uri) ?: throw IOException("Cannot address /$RELATIVE_PATH")
            val entry = (runtime.provider.stat(child) as? ProviderResult.Success)?.value
                ?: (runtime.provider.createDirectory(parent, name) as? ProviderResult.Success)?.value
                ?: throw IOException("Could not create /$RELATIVE_PATH")
            if (!entry.metadata.isDirectory) throw IOException("/${file.relativeTo(runtime.local.store.root).path} is not a directory")
            parent = entry.ref
        }
        return parent
    }

    private fun hasAccess(runtime: StorageRuntime, connection: ProviderConnection): Boolean = when (connection.sourceTypeId) {
        "sftp" -> runtime.sftp.credentialStore.load(connection.id)?.let {
            !it.password.isNullOrBlank() || !it.privateKey.isNullOrBlank() || !it.certificate.isNullOrBlank()
        } == true
        "ftp" -> connection.options["isAnonymous"] == "true" || connection.options["username"] == "anonymous" || runtime.ftp.credentialStore.load(connection.id) != null
        "smb" -> connection.options["isGuest"] == "true" || runtime.smb.credentialStore.load(connection.id) != null
        "webdav" -> connection.options["username"].isNullOrBlank() || runtime.webdav.credentialStore.load(connection.id) != null
        else -> runtime.registry.rootUri(connection) != null
    }

    private fun rootUri(runtime: StorageRuntime, connection: ProviderConnection): Uri? = when (connection.sourceTypeId) {
        "sftp" -> com.infinifolder.sftp.SftpUri.build(connection.id, connection.options["initialPath"] ?: "/")
        "ftp" -> com.infinifolder.ftp.FtpUri.build(connection.id, connection.options["initialPath"] ?: "/")
        "smb" -> com.infinifolder.smb.SmbUri.build(connection.id,
            com.infinifolder.smb.SmbConfig.rootPath(connection.options["initialShare"], connection.options["initialPath"]))
        "webdav" -> com.infinifolder.webdav.WebDavUri.build(connection.id, connection.options["initialPath"] ?: "/")
        else -> runtime.registry.rootUri(connection)
    }

    private fun remotePath(connection: ProviderConnection, uri: Uri): String? = when (connection.sourceTypeId) {
        "sftp" -> com.infinifolder.sftp.SftpUri.getRemotePath(uri)
        "ftp" -> com.infinifolder.ftp.FtpUri.getRemotePath(uri)
        "smb" -> com.infinifolder.smb.SmbUri.getRemotePath(uri)
        "webdav" -> com.infinifolder.webdav.WebDavUri.path(uri)
        else -> null
    }

    private fun withPath(connection: ProviderConnection, path: String): Uri? = when (connection.sourceTypeId) {
        "sftp" -> com.infinifolder.sftp.SftpUri.build(connection.id, path)
        "ftp" -> com.infinifolder.ftp.FtpUri.build(connection.id, path)
        "smb" -> com.infinifolder.smb.SmbUri.build(connection.id, path)
        "webdav" -> com.infinifolder.webdav.WebDavUri.build(connection.id, path)
        else -> null
    }

    private fun fileName(connection: ProviderConnection): String {
        val safeId = android.util.Base64.encodeToString(
            connection.id.toByteArray(Charsets.UTF_8), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        )
        return "$GENERATED_PREFIX$safeId${ShortcutInfo.SHORTCUT_EXTENSION}"
    }

    private fun writeShortcut(runtime: StorageRuntime, directory: ResourceRef, previous: ResourceEntry?, name: String, shortcut: ShortcutInfo) {
        val entry = previous ?: (runtime.provider.createFile(directory, name, LINK_MIME) as? ProviderResult.Success)?.value
            ?: throw IOException("Could not create network link $name")
        val output = (runtime.provider.openWrite(entry.ref) as? ProviderResult.Success)?.value
            ?: throw IOException("Could not write network link $name")
        output.use { it.write(shortcut.toJson().toByteArray(Charsets.UTF_8)) }
    }

    private fun readShortcut(runtime: StorageRuntime, entry: ResourceEntry): ShortcutInfo? = runCatching {
        (runtime.provider.openRead(entry.ref) as? ProviderResult.Success)?.value?.use {
            ShortcutInfo.fromJson(it.reader(Charsets.UTF_8).readText())
        }
    }.getOrNull()
}
