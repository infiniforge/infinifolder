package com.infinifolder

import android.content.Context
import android.graphics.Bitmap
import com.infinifolder.preview.CachedImageCodec
import com.infinifolder.preview.BitmapFrame
import com.infinifolder.preview.ImageEncoding
import android.net.Uri
import com.infinifolder.apps.AppsUri
import com.infinifolder.model.*
import com.infinifolder.storage.DiagnosticLog
import com.infinifolder.storage.StorageRuntime
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Artwork lives beside the resource, as .icon-<full filename>.png. No private PNG index. */
class ResourceArtworkCache(context: Context) {
    private val app = context.applicationContext
    private val runtime = StorageRuntime.get(app)
    // Provenance only: lets refresh distinguish our generated PNG from a user's replacement.
    private val provenance = app.getSharedPreferences("generated_icon_provenance", Context.MODE_PRIVATE)
    data class Saved(
        val bitmap: Bitmap,
        val signature: String,
        val fetched: Long,
        val generated: Boolean = true,
        val sidecarStamp: String? = null,
        val persisted: Boolean = false,
        val sourcePixels: Int = maxOf(bitmap.width, bitmap.height),
        val program: Boolean = false
    )

    fun sidecar(entry: ResourceEntry): ResourceEntry? = sidecar(entry.uri, entry.metadata.name)

    fun sidecar(uri: Uri, name: String = ""): ResourceEntry? {
        ResourceIconSidecars.find(uri)?.let { return it }
        if (ResourceIconSidecars.hasObserved(uri)) return null
        // One parent listing discovers canonical .icon.<filename>.<format> overrides
        // for every sibling at once. The listing is indexed in memory, so later targets
        // and redraws reuse the same association decision.
        val targetRef = runtime.provider.refForUri(uri)
        val parentRef = targetRef?.let { target ->
            (runtime.provider.parent(target) as? ProviderResult.Success)?.value
        }
        if (parentRef != null) {
            val parentUri = (runtime.provider.stat(parentRef) as? ProviderResult.Success)?.value?.uri
            if (parentUri != null) {
                val listing = runtime.provider.list(parentRef)
                if (listing is ProviderResult.Success) {
                    ResourceIconSidecars.observe(listing.value, parentUri,
                        complete = !listing.isLoading, fresh = true)
                    ResourceIconSidecars.find(uri)?.let { return it }
                    if (listing.isLoading) return null
                }
            }
        }
        // Legacy direct checks remain a fallback for providers that cannot list parents.
        if (runtime.local.owns(uri)) {
            val file = runCatching { runtime.local.fileFor(uri) }.getOrNull() ?: return null
            val targetName = name.ifBlank { file.name }
            if (targetName.isEmpty()) return null
            val sibling = file.parentFile?.let { java.io.File(it, ".icon-$targetName.png") }
            if (sibling != null && sibling.isFile) return runtime.local.entry(sibling).also {
                ResourceIconSidecars.record(uri, it)
            }
            return null
        }
        return runCatching {
            when {
                com.infinifolder.archive.ArchiveUri.isArchiveUri(uri) -> {
                    val entryPath = com.infinifolder.archive.ArchiveUri.getEntryPath(uri)
                    val sourceUri = com.infinifolder.archive.ArchiveUri.getSourceUri(uri) ?: return@runCatching null
                    if (entryPath.isEmpty()) {
                        val sourceName = name.ifBlank { runtime.archives.getSourceName(sourceUri) }
                        return@runCatching sidecar(sourceUri, sourceName)?.also {
                            ResourceIconSidecars.record(uri, it)
                        }
                    }
                    ResourceIconSidecars.markObserved(uri)
                    val targetName = name.ifBlank { entryPath.substringAfterLast('/') }
                    if (targetName.isEmpty()) return@runCatching null
                    val parentPath = entryPath.substringBeforeLast('/', "")
                    val siblingName = ".icon-$targetName.png"
                    val siblingPath = if (parentPath.isEmpty()) siblingName else "$parentPath/$siblingName"
                    val siblingUri = com.infinifolder.archive.ArchiveUri.build(
                        sourceUri,
                        siblingPath,
                        deleted = com.infinifolder.archive.ArchiveUri.isDeletedView(uri)
                    )
                    val siblingRef = runtime.provider.refForUri(siblingUri) ?: return@runCatching null
                    (runtime.provider.stat(siblingRef) as? ProviderResult.Success)?.value
                        ?.takeUnless { it.metadata.isDirectory }
                        ?.also { ResourceIconSidecars.record(uri, it) }
                }
                com.infinifolder.sftp.SftpUri.isSftpUri(uri) -> {
                    ResourceIconSidecars.markObserved(uri)
                    val remotePath = com.infinifolder.sftp.SftpUri.getRemotePath(uri).trimEnd('/')
                    if (remotePath.isEmpty() || remotePath == "/") return@runCatching null
                    val targetName = name.ifBlank { remotePath.substringAfterLast('/') }
                    if (targetName.isEmpty()) return@runCatching null
                    val parentPath = remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    val siblingName = ".icon-$targetName.png"
                    val siblingPath = if (parentPath == "/") "/$siblingName" else "$parentPath/$siblingName"
                    val siblingUri = com.infinifolder.sftp.SftpUri.build(com.infinifolder.sftp.SftpUri.getConnectionId(uri), siblingPath)
                    val (size, mtime) = runtime.sftp.getMetadata(siblingUri) ?: return@runCatching null
                    if (size == null) return@runCatching null
                    ResourceEntry(
                        ResourceRef("sftp", siblingUri.toString()),
                        ResourceMetadata(siblingName, "image/png", size, mtime, false),
                        siblingUri
                    ).also { ResourceIconSidecars.record(uri, it) }
                }
                com.infinifolder.ftp.FtpUri.isFtpUri(uri) -> {
                    ResourceIconSidecars.markObserved(uri)
                    val remotePath = com.infinifolder.ftp.FtpUri.getRemotePath(uri).trimEnd('/')
                    if (remotePath.isEmpty() || remotePath == "/") return@runCatching null
                    val targetName = name.ifBlank { remotePath.substringAfterLast('/') }
                    if (targetName.isEmpty()) return@runCatching null
                    val parentPath = remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    val siblingName = ".icon-$targetName.png"
                    val siblingPath = if (parentPath == "/") "/$siblingName" else "$parentPath/$siblingName"
                    val siblingUri = com.infinifolder.ftp.FtpUri.build(com.infinifolder.ftp.FtpUri.getConnectionId(uri), siblingPath)
                    val (size, mtime) = runtime.ftp.getMetadata(siblingUri) ?: return@runCatching null
                    if (size == null) return@runCatching null
                    ResourceEntry(
                        ResourceRef("ftp", siblingUri.toString()),
                        ResourceMetadata(siblingName, "image/png", size, mtime, false),
                        siblingUri
                    ).also { ResourceIconSidecars.record(uri, it) }
                }
                com.infinifolder.smb.SmbUri.isSmbUri(uri) -> {
                    ResourceIconSidecars.markObserved(uri)
                    val remotePath = com.infinifolder.smb.SmbUri.getRemotePath(uri).trimEnd('/')
                    if (remotePath.isEmpty() || remotePath == "/") return@runCatching null
                    val targetName = name.ifBlank { remotePath.substringAfterLast('/') }
                    if (targetName.isEmpty()) return@runCatching null
                    val parentPath = remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    if (parentPath == "/") return@runCatching null
                    val siblingName = ".icon-$targetName.png"
                    val siblingUri = com.infinifolder.smb.SmbUri.build(com.infinifolder.smb.SmbUri.getConnectionId(uri), "$parentPath/$siblingName")
                    val siblingRef = ResourceRef("smb", siblingUri.toString())
                    (runtime.provider.stat(siblingRef) as? ProviderResult.Success)?.value
                        ?.takeUnless { it.metadata.isDirectory }
                        ?.also { ResourceIconSidecars.record(uri, it) }
                }
                com.infinifolder.webdav.WebDavUri.owns(uri) -> {
                    ResourceIconSidecars.markObserved(uri)
                    val remotePath = com.infinifolder.webdav.WebDavUri.path(uri).trimEnd('/')
                    if (remotePath.isEmpty() || remotePath == "/") return@runCatching null
                    val targetName = name.ifBlank { remotePath.substringAfterLast('/') }
                    if (targetName.isEmpty()) return@runCatching null
                    val parentPath = remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    val siblingName = ".icon-$targetName.png"
                    val siblingPath = if (parentPath == "/") "/$siblingName" else "$parentPath/$siblingName"
                    val siblingUri = com.infinifolder.webdav.WebDavUri.build(com.infinifolder.webdav.WebDavUri.id(uri), siblingPath)
                    val siblingRef = ResourceRef("webdav", siblingUri.toString())
                    (runtime.provider.stat(siblingRef) as? ProviderResult.Success)?.value
                        ?.takeUnless { it.metadata.isDirectory }
                        ?.also { ResourceIconSidecars.record(uri, it) }
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun bytes(entry: ResourceEntry): ByteArray {
        val input = (runtime.provider.openRead(entry.ref) as? ProviderResult.Success)?.value
            ?: throw IOException("Cannot read icon ${entry.metadata.name}")
        return input.use {
            io.github.gretchycat.infinistream.readBytes(it, 8 * 1024 * 1024)
        }
    }

    fun load(entry: ResourceEntry, size: Int): Saved? = load(entry,size,true)
    fun load(entry: ResourceEntry, size: Int, includeGenerated:Boolean): Saved? {
        val key = key(entry, size)
        val sidecar = sidecar(entry)
        val stamp = stamp(sidecar)
        memory.get(key)?.let { if (it.sidecarStamp == stamp) return it.takeIf {includeGenerated || !it.generated} }
        if (sidecar == null) return null
        val started = System.nanoTime()
        return runCatching {
            val bytes = bytes(sidecar)
            val readFinished = System.nanoTime()
            val p = sidecar.uri.toString()
            val generated = provenance.getString("$p:source", null) == entry.uri.toString() &&
                provenance.getString("$p:sha256", null) == digest(bytes)
            if(generated && !includeGenerated)return null
            val decoded = CachedImageCodec.decode(bytes, size) ?: return null
            val bitmap = decoded.frame.takeBitmap()
            val decodedAt = System.nanoTime()
            Saved(bitmap, if (generated) provenance.getString("$p:signature", "").orEmpty() else "custom:$stamp",
                if (generated) provenance.getLong("$p:fetched", 0) else System.currentTimeMillis(),
                generated, stamp, persisted = true, sourcePixels = maxOf(decoded.sourceWidth, decoded.sourceHeight),
                program = generated && provenance.getBoolean("$p:program", false)).also {
                    memory.put(key, it)
                    DiagnosticLog.record("artwork.cache.loaded", "name=${sidecar.metadata.name} bytes=${bytes.size} pixels=${bitmap.width}x${bitmap.height} elapsedMs=${(System.nanoTime() - started) / 1_000_000} readMs=${(readFinished - started) / 1_000_000} decodeMs=${(decodedAt - readFinished) / 1_000_000} provenanceMs=${(System.nanoTime() - decodedAt) / 1_000_000} provider=${entry.ref.providerId}")
                }
        }.onFailure { DiagnosticLog.record("artwork.cache.read-failed", "name=${iconName(entry)}", it) }.getOrNull()
    }

    fun invalidate(entry: ResourceEntry, size: Int) { memory.remove(key(entry, size)) }

    /** Called only after display. Source writes are exclusive and never overwrite custom artwork. */
    fun save(entry: ResourceEntry, size: Int, bitmap: Bitmap, signature: String, program: Boolean) {
        if (!program) return
        val key = key(entry, size)
        val now = System.currentTimeMillis()
        val existing = ResourceIconSidecars.find(entry)
        memory.put(key, Saved(bitmap, signature, now, sidecarStamp = stamp(existing), persisted = true, program = true))
        // Never generate cache files for icon files themselves.
        val name = entry.metadata.name.lowercase(java.util.Locale.ROOT)
        if (AppsUri.isAppsUri(entry.uri) || name.startsWith(".icon-") ||
            com.infinifolder.preview.DirectoryIconResolver.isExplicitIconFileName(name) ||
            !pending.add(entry.uri.toString())) return
        try {
            persistence.execute {
                var created: ResourceEntry? = null
                try {
                    val png = BitmapFrame(bitmap).use { frame ->
                        ImageEncoding.png(frame).use { it.takeBytes() }
                    }
                    val provider = runtime.provider
                    val current = sidecar(entry)
                    val published = if (current != null) {
                        val p = current.uri.toString()
                        val originalBytes = bytes(current)
                        if (provenance.getString("$p:source", null) != entry.uri.toString() ||
                            provenance.getString("$p:sha256", null) != digest(originalBytes)) {
                            DiagnosticLog.record("artwork.cache.custom-preserved", "name=${current.metadata.name}")
                            return@execute
                        }
                        val originalSize = CachedImageCodec.dimensions(originalBytes)
                        if (provenance.getString("$p:signature", null) == signature &&
                            maxOf(originalSize.first, originalSize.second) > maxOf(bitmap.width, bitmap.height)) {
                            // A small floating-header image must not downgrade the full grid's cache.
                            memory.put(key, Saved(bitmap, signature, now, sidecarStamp = stamp(current), persisted = true,
                                sourcePixels = maxOf(originalSize.first, originalSize.second), program = true))
                            return@execute
                        }
                        val replaceResult = when (val direct = provider.replaceContent(current.ref, png)) {
                            is ProviderResult.Unsupported -> com.infinifolder.storage.ContentReplacement.replace(
                                provider,
                                current.ref,
                                png,
                                java.io.File(app.filesDir, "save_recovery")
                            )
                            else -> direct
                        }
                        when (replaceResult) {
                            is ProviderResult.Success -> current.copy(metadata = current.metadata.copy(sizeBytes = png.size.toLong(), modifiedAtMillis = now))
                            is ProviderResult.Failure -> throw IOException(replaceResult.message, replaceResult.cause)
                            is ProviderResult.Unsupported -> {
                                DiagnosticLog.record("artwork.cache.refresh-unsupported", "name=${current.metadata.name}")
                                return@execute
                            }
                        }
                    } else {
                        val parent = ResourceIconSidecars.parent(entry)?.let(provider::refForUri)
                            ?: (provider.parent(entry.ref) as? ProviderResult.Success)?.value
                            ?: throw IOException("No writable parent for icon cache")
                        val batchResult = if (parent.providerId == "archive") {
                            provider.beginWriteBatch(parent) { false }
                        } else {
                            ProviderResult.Unsupported(ResourceCapability.BATCH_WRITE)
                        }
                        if (batchResult is ProviderResult.Success) {
                            batchResult.value.use { batch ->
                                val target = when (val result = batch.provider.createFile(parent, iconName(entry), "image/png")) {
                                    is ProviderResult.Success -> result.value
                                    is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                                    is ProviderResult.Unsupported -> throw IOException("Location does not support sibling icon files")
                                }
                                if (target.metadata.name != iconName(entry)) throw IOException("Storage changed the exact icon filename")
                                val output = when (val result = batch.provider.openWrite(target.ref)) {
                                    is ProviderResult.Success -> result.value
                                    is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                                    is ProviderResult.Unsupported -> throw IOException("Icon cache is not writable")
                                }
                                output.use {
                                    it.write(png)
                                    it.flush()
                                }
                                batch.commit()
                                target.copy(metadata = target.metadata.copy(sizeBytes = png.size.toLong(), modifiedAtMillis = now))
                            }
                        } else {
                            val target = when (val result = provider.createFile(parent, iconName(entry), "image/png")) {
                                is ProviderResult.Success -> result.value.also { created = it }
                                is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                                is ProviderResult.Unsupported -> throw IOException("Location does not support sibling icon files")
                            }
                            if (target.metadata.name != iconName(entry)) throw IOException("Storage changed the exact icon filename")
                            val output = when (val result = provider.openWrite(target.ref)) {
                                is ProviderResult.Success -> result.value
                                is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                                is ProviderResult.Unsupported -> throw IOException("Icon cache is not writable")
                            }
                            output.use { it.write(png) }
                            target.copy(metadata = target.metadata.copy(sizeBytes = png.size.toLong(), modifiedAtMillis = now))
                        }
                    }
                    val p = published.uri.toString()
                    provenance.edit().putString("$p:source", entry.uri.toString())
                        .putString("$p:sha256", digest(png)).putString("$p:signature", signature)
                        .putLong("$p:fetched", now).putBoolean("$p:program", true).apply()
                    ResourceIconSidecars.record(entry, published)
                    com.infinifolder.ops.StorageMutationEvents.publish(listOf(entry.uri, published.uri))
                    memory.put(key, Saved(bitmap, signature, now, sidecarStamp = stamp(published), persisted = true, program = true))
                    DiagnosticLog.record("artwork.cache.saved", "name=${published.metadata.name} bytes=${png.size} provider=${published.ref.providerId}")
                } catch (error: Exception) {
                    created?.let { partial ->
                        val cleanup = runtime.provider.delete(partial.ref)
                        if (cleanup !is ProviderResult.Success) DiagnosticLog.record("artwork.cache.cleanup-failed", "name=${partial.metadata.name}")
                    }
                    DiagnosticLog.record("artwork.cache.write-failed", "name=${iconName(entry)} provider=${entry.ref.providerId}", error)
                } finally { pending.remove(entry.uri.toString()) }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            pending.remove(entry.uri.toString())
            DiagnosticLog.record("artwork.cache.write-deferred", "name=${iconName(entry)}", error)
        }
    }

    companion object {
        // Content renders and folder enumeration must not queue ahead of ordinary MIME artwork.
        private fun sourcePool(name:String,count:Int)=java.util.concurrent.ThreadPoolExecutor(count,count,30,
            java.util.concurrent.TimeUnit.SECONDS,java.util.concurrent.LinkedBlockingQueue<Runnable>(),
            java.util.concurrent.ThreadFactory { Thread(it,name).apply {isDaemon=true} }).apply {allowCoreThreadTimeOut(true)}
        private val iconSources=sourcePool("MimeArtwork",4)
        private val directorySources=sourcePool("DirectoryArtwork",2)
        private val contentSources=sourcePool("ContentArtwork",2)
        private val audioSources=sourcePool("AudioArtwork",2)
        fun sourceExecutor(entry:ResourceEntry):java.util.concurrent.Executor = when {
            AppsUri.isAppUri(entry.uri) -> appSources
            entry.metadata.isDirectory -> directorySources
            com.infinifolder.preview.AudioIconFormats.isAudio(com.infinifolder.mime.MimeRegistry.effective(entry.metadata.name,entry.metadata.mimeType)) -> audioSources
            com.infinifolder.preview.ImageFormats.isImage(entry.metadata) ||
                com.infinifolder.preview.ImageFormats.hasDosTextPreview(entry.metadata) ||
                entry.metadata.name.endsWith(".apk",ignoreCase=true) ||
                entry.metadata.mimeType=="application/vnd.android.package-archive" -> contentSources
            else -> iconSources
        }
        val reads = java.util.concurrent.Executors.newFixedThreadPool(2) { task -> Thread(task, "ArtworkCacheRead").apply { isDaemon = true } }
        val appSources = java.util.concurrent.Executors.newFixedThreadPool(2) { task -> Thread(task, "ApplicationArtwork").apply { isDaemon = true } }
        private val pending = ConcurrentHashMap.newKeySet<String>()
        private val persistence = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(32),
            java.util.concurrent.ThreadFactory { task -> Thread(task, "ArtworkCacheWrite").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
        )
        private val memory = object : android.util.LruCache<String, Saved>(8 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Saved) = value.bitmap.byteCount
        }
        private fun key(entry: ResourceEntry, size: Int) = "${entry.uri}:$size"
        private fun stamp(entry: ResourceEntry?) = entry?.let { "${it.uri}:${it.metadata.sizeBytes}:${it.metadata.modifiedAtMillis}" }
        private fun digest(bytes: ByteArray): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = "0123456789abcdef"
            return CharArray(hash.size * 2).also { output ->
                hash.forEachIndexed { index, byte ->
                    val value = byte.toInt() and 255
                    output[index * 2] = hex[value ushr 4]
                    output[index * 2 + 1] = hex[value and 15]
                }
            }.concatToString()
        }
        fun iconName(entry: ResourceEntry) = ".icon-${entry.metadata.name}.png"
        fun peekSaved(entry: ResourceEntry, size: Int): Saved? = memory.get(key(entry, size))
        fun peek(entry: ResourceEntry, size: Int): Bitmap? = peekSaved(entry, size)?.bitmap
        fun invalidateResources(uris: Set<Uri>) {
            val prefixes = uris.map { "$it:" }
            memory.snapshot().keys.filter { key -> prefixes.any(key::startsWith) }.forEach { memory.remove(it) }
        }
        fun fresh(saved: Saved?, signature: String, minimumPixels: Int = 0): Boolean = saved != null &&
            saved.sourcePixels >= minimumPixels && saved.signature == signature &&
            System.currentTimeMillis() - saved.fetched in 0 until 60 * 60 * 1000L
    }
}

/** Listing-time exact-name index: no additional directory scan for icon discovery. */
object ResourceIconSidecars {
    private val invalidationListeners = java.util.concurrent.CopyOnWriteArrayList<(Set<Uri>) -> Unit>()
    fun addInvalidationListener(listener: (Set<Uri>) -> Unit): AutoCloseable {
        invalidationListeners += listener
        return AutoCloseable { invalidationListeners -= listener }
    }
    private fun notifyInvalidated(targets: Set<Uri>) {
        if (targets.isEmpty()) return
        invalidationListeners.forEach { listener -> runCatching { listener(targets) } }
    }
    private val observed = android.util.LruCache<String, Boolean>(4096)
    @Synchronized fun hasObserved(entry: ResourceEntry): Boolean = hasObserved(entry.uri)
    @Synchronized fun hasObserved(uri: Uri): Boolean {
        if (observed.get(uri.toString()) == true) return true
        if (com.infinifolder.archive.ArchiveUri.isArchiveUri(uri) &&
            com.infinifolder.archive.ArchiveUri.getEntryPath(uri).isEmpty()) {
            val sourceUri = com.infinifolder.archive.ArchiveUri.getSourceUri(uri)
            if (sourceUri != null && observed.get(sourceUri.toString()) == true) return true
        }
        return false
    }
    @Synchronized fun markObserved(uri: Uri) {
        observed.put(uri.toString(), true)
    }
    private val sidecars = android.util.LruCache<String, ResourceEntry>(4096)
    @Synchronized fun find(entry: ResourceEntry): ResourceEntry? = find(entry.uri)
    @Synchronized fun find(uri: Uri): ResourceEntry? {
        sidecars.get(uri.toString())?.let { return it }
        if (com.infinifolder.archive.ArchiveUri.isArchiveUri(uri) &&
            com.infinifolder.archive.ArchiveUri.getEntryPath(uri).isEmpty()) {
            com.infinifolder.archive.ArchiveUri.getSourceUri(uri)?.let { sourceUri ->
                return sidecars.get(sourceUri.toString())
            }
        }
        return null
    }
    private val parents = android.util.LruCache<String, Uri>(4096)
    @Synchronized fun parent(entry: ResourceEntry): Uri? = parent(entry.uri)
    @Synchronized fun parent(uri: Uri): Uri? {
        parents.get(uri.toString())?.let { return it }
        if (com.infinifolder.archive.ArchiveUri.isArchiveUri(uri) &&
            com.infinifolder.archive.ArchiveUri.getEntryPath(uri).isEmpty()) {
            com.infinifolder.archive.ArchiveUri.getSourceUri(uri)?.let { sourceUri ->
                return parents.get(sourceUri.toString())
            }
        }
        return null
    }
    @Synchronized fun record(entry: ResourceEntry, icon: ResourceEntry) = record(entry.uri, icon)
    @Synchronized fun record(uri: Uri, icon: ResourceEntry) {
        observed.put(uri.toString(), true)
        sidecars.put(uri.toString(), icon)
        if (com.infinifolder.archive.ArchiveUri.isArchiveUri(uri) &&
            com.infinifolder.archive.ArchiveUri.getEntryPath(uri).isEmpty()) {
            com.infinifolder.archive.ArchiveUri.getSourceUri(uri)?.let { sourceUri ->
                observed.put(sourceUri.toString(), true)
                sidecars.put(sourceUri.toString(), icon)
            }
        }
    }
    data class DirectoryArtwork(
        val entry: ResourceEntry?,
        val observedAt: Long,
        val candidates: List<ResourceEntry> = emptyList(),
        val complete: Boolean = true,
        val audioTargets: Set<Uri> = emptySet(),
    )
    private val directoryArtwork = android.util.LruCache<String, DirectoryArtwork>(1024)
    private val directoryRevisions = android.util.LruCache<String, Long>(4096)
    private val coverGraphicRevisions = android.util.LruCache<String, Long>(4096)
    @Synchronized fun directory(entry: ResourceEntry): DirectoryArtwork? = directory(entry.uri)
    @Synchronized fun directory(uri: Uri): DirectoryArtwork? = directoryArtwork.get(uri.toString())
    @Synchronized fun directoryRevision(uri: Uri): Long = directoryRevisions.get(uri.toString()) ?: 0L
    @Synchronized private fun advanceDirectoryRevision(uri: Uri) {
        val old = directoryRevisions.get(uri.toString()) ?: 0L
        directoryRevisions.put(uri.toString(), if (old == Long.MAX_VALUE) 0L else old + 1L)
    }
    @Synchronized fun coverGraphicRevision(uri: Uri): Long = coverGraphicRevisions.get(uri.toString()) ?: 0L
    @Synchronized private fun advanceCoverGraphicRevision(uri: Uri) {
        val old = coverGraphicRevisions.get(uri.toString()) ?: 0L
        coverGraphicRevisions.put(uri.toString(), if (old == Long.MAX_VALUE) 0L else old + 1L)
    }
    @Synchronized fun invalidateDirectory(uri: Uri) {
        val affected = linkedSetOf(uri)
        advanceDirectoryRevision(uri)
        directoryArtwork.remove(uri.toString())
        affected += com.infinifolder.preview.AuthoritativeIconCache.markForRescan(
            listOf(uri), com.infinifolder.preview.IconAuthority.EXPLICIT_OVERRIDE)
        if (com.infinifolder.archive.ArchiveUri.isArchiveUri(uri) &&
            com.infinifolder.archive.ArchiveUri.getEntryPath(uri).isEmpty()) {
            com.infinifolder.archive.ArchiveUri.getSourceUri(uri)?.let { sourceUri ->
                advanceDirectoryRevision(sourceUri)
                directoryArtwork.remove(sourceUri.toString())
                affected += com.infinifolder.preview.AuthoritativeIconCache.markForRescan(
                    listOf(sourceUri), com.infinifolder.preview.IconAuthority.EXPLICIT_OVERRIDE)
            }
        }
        notifyInvalidated(affected)
    }
    @Synchronized fun invalidateResources(uris: Set<Uri>): Set<Uri> {
        val affected = linkedSetOf<Uri>()
        fun forgetTarget(target: Uri) {
            sidecars.remove(target.toString())
            observed.remove(target.toString())
            parents.remove(target.toString())
        }
        uris.forEach { uri ->
            affected += uri
            val parent = parents.get(uri.toString())
            val directory = parent?.let { directoryArtwork.get(it.toString()) }
            val isCoverGraphic = directory?.candidates?.any { candidate ->
                candidate.uri == uri && !com.infinifolder.preview.DirectoryIconResolver
                    .isExplicitIconFileName(candidate.metadata.name)
            } == true
            forgetTarget(uri)
            com.infinifolder.preview.AuthoritativeIconCache.invalidateTarget(uri)
            if (isCoverGraphic && parent != null && directory != null) {
                advanceCoverGraphicRevision(uri)
                val targets = linkedSetOf(parent).apply { addAll(directory.audioTargets) }
                affected += com.infinifolder.preview.AuthoritativeIconCache.invalidateSource(
                    uri, com.infinifolder.preview.IconAuthority.DIRECTORY_COVER)
                affected += com.infinifolder.preview.AuthoritativeIconCache.invalidateTargetsAtAuthority(
                    targets, com.infinifolder.preview.IconAuthority.DIRECTORY_COVER)
                affected += com.infinifolder.preview.AuthoritativeIconCache.markForRescan(
                    targets, com.infinifolder.preview.IconAuthority.DIRECTORY_COVER)
            } else {
                affected += com.infinifolder.preview.AuthoritativeIconCache.invalidateSource(uri)
            }
        }
        notifyInvalidated(affected)
        return affected
    }
    @Synchronized fun observe(entries: List<ResourceEntry>, parent: Uri? = null, complete:Boolean=true,fresh:Boolean=false) {
        val invalidatedTargets = linkedSetOf<Uri>()
        com.infinifolder.viewer.RawMediaConfigStore.observe(entries,complete,fresh)
        val previousDirectory = parent?.let { directoryArtwork.get(it.toString()) }
        val currentCandidates = if (parent != null)
            com.infinifolder.preview.DirectoryIconResolver.candidates(entries) else emptyList()
        if (parent != null) {
            val audioTargets = entries.asSequence().filter { entry ->
                !entry.metadata.isDirectory && com.infinifolder.preview.AudioIconFormats.isAudio(
                    com.infinifolder.mime.MimeRegistry.effective(entry.metadata.name, entry.metadata.mimeType))
            }.map { it.uri }.toSet()
            val artwork = DirectoryArtwork(
                com.infinifolder.preview.DirectoryIconResolver.findBestIcon(entries),
                System.currentTimeMillis(), currentCandidates, complete, audioTargets
            )
            directoryArtwork.put(parent.toString(), artwork)
            if (com.infinifolder.archive.ArchiveUri.isArchiveUri(parent) &&
                com.infinifolder.archive.ArchiveUri.getEntryPath(parent).isEmpty()) {
                com.infinifolder.archive.ArchiveUri.getSourceUri(parent)?.let { sourceUri ->
                    directoryArtwork.put(sourceUri.toString(), artwork)
                }
            }
        }
        if (parent != null && complete && previousDirectory != null &&
            iconCandidateSignature(previousDirectory.candidates) != iconCandidateSignature(currentCandidates)) {
            val oldByUri = previousDirectory.candidates.associateBy { it.uri }
            val newByUri = currentCandidates.associateBy { it.uri }
            val changedSources = (oldByUri.keys + newByUri.keys).filter { source ->
                oldByUri[source]?.let(::iconSourceSignature) != newByUri[source]?.let(::iconSourceSignature)
            }
            changedSources.forEach { source ->
                val candidate = newByUri[source] ?: oldByUri[source] ?: return@forEach
                val isExplicitIcon = com.infinifolder.preview.DirectoryIconResolver
                    .isExplicitIconFileName(candidate.metadata.name)
                val authority = if (isExplicitIcon) com.infinifolder.preview.IconAuthority.EXPLICIT_OVERRIDE
                    else com.infinifolder.preview.IconAuthority.DIRECTORY_COVER
                val affected = linkedSetOf(parent)
                if (authority == com.infinifolder.preview.IconAuthority.DIRECTORY_COVER) {
                    advanceCoverGraphicRevision(source)
                    entries.asSequence().filter { entry ->
                        !entry.metadata.isDirectory && com.infinifolder.preview.AudioIconFormats.isAudio(
                            com.infinifolder.mime.MimeRegistry.effective(entry.metadata.name, entry.metadata.mimeType))
                    }.forEach { affected += it.uri }
                    invalidatedTargets += com.infinifolder.preview.AuthoritativeIconCache.invalidateSource(source, authority)
                    invalidatedTargets += com.infinifolder.preview.AuthoritativeIconCache.invalidateTargetsAtAuthority(affected, authority)
                } else {
                    invalidatedTargets += com.infinifolder.preview.AuthoritativeIconCache.invalidateSource(source)
                }
                invalidatedTargets += com.infinifolder.preview.AuthoritativeIconCache.markForRescan(affected, authority)
            }
        }
        val named = entries.associateBy { it.metadata.name }
        entries.forEach { entry ->
            if (parent != null) parents.put(entry.uri.toString(), parent)
            com.infinifolder.preview.AuthoritativeIconCache.ensureUnassigned(entry.uri)
            val oldSidecar = sidecars.get(entry.uri.toString())
            val associated = entries.asSequence().filter { candidate ->
                !candidate.metadata.isDirectory &&
                    com.infinifolder.preview.DirectoryIconResolver.isAssociatedOverrideFileName(
                        candidate.metadata.name,entry.metadata.name)
            }.sortedWith(compareBy<ResourceEntry> { it.metadata.name.lowercase(java.util.Locale.ROOT) }
                .thenBy { it.metadata.name }).firstOrNull()
            val sidecar = associated ?: named[ResourceArtworkCache.iconName(entry)]?.takeUnless { it.metadata.isDirectory }
            if (oldSidecar?.let(::iconSourceSignature) != sidecar?.let(::iconSourceSignature)) {
                oldSidecar?.let {
                    invalidatedTargets += com.infinifolder.preview.AuthoritativeIconCache.invalidateSource(it.uri)
                }
                com.infinifolder.preview.AuthoritativeIconCache.invalidateTarget(entry.uri)
                invalidatedTargets += entry.uri
            }
            if(complete || sidecar!=null)observed.put(entry.uri.toString(), true)
            else observed.remove(entry.uri.toString())
            if (sidecar == null) {
                if (parent != null && complete) sidecars.remove(entry.uri.toString())
            } else {
                sidecars.put(entry.uri.toString(), sidecar)
            }
        }
        notifyInvalidated(invalidatedTargets)
    }

    private fun iconSourceSignature(entry: ResourceEntry) =
        "${entry.uri}:${entry.metadata.sizeBytes}:${entry.metadata.modifiedAtMillis}:${entry.metadata.mimeType}"
    private fun iconCandidateSignature(entries: List<ResourceEntry>) =
        entries.map(::iconSourceSignature).sorted().joinToString("|")

}
