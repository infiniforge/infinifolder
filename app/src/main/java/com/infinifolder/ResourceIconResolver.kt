package com.infinifolder

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.infinifolder.apps.AppsUri
import com.infinifolder.archive.ArchiveFormats
import com.infinifolder.archive.ArchiveUri
import com.infinifolder.mime.MimeRegistry
import com.infinifolder.model.*
import com.infinifolder.preview.*
import com.infinifolder.preview.AuthoritativeIconCache
import com.infinifolder.preview.IconAuthority
import com.infinifolder.shortcut.ShortcutInfo
import com.infinifolder.storage.*
import com.infinifolder.theme.IconThemeManager
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The single listing/tree/search/overlay icon service. Call resolve from a worker. */
class ResourceIconResolver(context: Context) {
    private val appContext = context.applicationContext
    private val artworkCache = ResourceArtworkCache(context)
    private val runtime = StorageRuntime.get(context)
    private val icons = CustomIconStore(context.filesDir)
    private val registry = IconRegistry.at(context.filesDir)
    private val identityResolver = IconIdentityResolver(registry)
    private val theme = IconThemeManager(context.applicationContext)
    private val storagePlaces = StoragePlaceIcons(context)
    fun storagePlaceId(volume: android.os.storage.StorageVolume): String = storagePlaces.volume(volume)
    fun storagePlaceId(uri: Uri): String? = storagePlaces.forUri(uri)
    fun placeTheme(placeId: String, name: String, size: Int) = Icon(
        theme.resolvePlaceIcon(placeId, size) ?: FileTypeIcons.folder(size), "📁", name, true, source = "place-theme")
    /** A device card may navigate to a granted subfolder; its device role replaces only the folder baseline. */
    fun withPlaceTheme(icon: Icon, placeId: String?, size: Int): Icon =
        if (placeId != null && icon.source == "directory-theme")
            icon.copy(bitmap = theme.resolvePlaceIcon(placeId,size) ?: icon.bitmap, source = "place-theme") else icon
    val archives = ArchiveIconCapabilities(context)
    @Volatile var onArtworkChanged: ((Uri) -> Unit)? = null
    private val decoder = ThumbnailDecoder(context.contentResolver) { uri ->
        runtime.provider.refForUri(uri)?.let { (runtime.provider.openRead(it) as? ProviderResult.Success)?.value }
    }
    private val audioArtwork=AudioArtworkResolver(context,runtime,decoder) { uri -> notifyChanged(uri) }
    private val bookArtwork=BookArtworkResolver(context,runtime)
    data class Icon(val bitmap: Bitmap?, val fallback: String, val label: String, val directory: Boolean,
        val program: Boolean = false, val source: String = "fallback", val mimeType: String = "", val pending: Boolean = false,
        val authority: Int = IconAuthority.MIME_DEFAULT, val authoritativeUri: Uri? = null,
        val sourceRevision: String = "", val targetRevision: String = "")
    data class AuthorityDescriptor(val authority: Int, val sourceUri: Uri?, val sourceRevision: String)
    private data class Cached(val icon: Icon, val expires: Long)
    private val rendered = object : android.util.LruCache<String, Cached>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Cached) = value.icon.bitmap?.allocationByteCount ?: 1
    }
    private data class IdentityCache(val identity:IconIdentity,val expires:Long)
    private val identities = android.util.LruCache<String, IdentityCache>(512)
    private val linkInfo = android.util.LruCache<String, ShortcutInfo>(128)
    private val apkIcons = android.util.LruCache<String, Bitmap>(64)
    private val failedApkIcons = android.util.LruCache<String, Boolean>(128)
    private val retryCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val retries = Executors.newSingleThreadScheduledExecutor()
    private val sidecarInvalidationRegistration = ResourceIconSidecars.addInvalidationListener { targets ->
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            targets.forEach { target -> onArtworkChanged?.invoke(target) }
        }
    }
    private val mutationRegistration = com.infinifolder.ops.StorageMutationEvents.addListener { change ->
        ResourceIconSidecars.invalidateResources(change.resources)
        // Link JSON is cached separately from rendered artwork. Invalidate both
        // when a link file is rewritten, even if its backend reuses size/mtime.
        invalidateLinks(change.resources)
        change.directories.forEach(ResourceIconSidecars::invalidateDirectory)
    }
    fun revision(): String {
        val themeRevision = theme.revision()
        val capabilities = io.github.gretchycat.infinistream.RuntimeCapabilities.installed()
        return "${registry.revision}:$themeRevision:${icons.revision}:" +
            "${com.infinifolder.viewer.RawMediaConfigStore.savedRevision}:${ThumbnailDecoder.CONTENT_REVISION}:" +
            "${capabilities.fingerprint()}:${capabilities.revision}"
    }
    /** Discovery revisions trigger a target's normal ranked resolver pass on next use. */
    private fun discoveryRevision(): String {
        val capabilities = io.github.gretchycat.infinistream.RuntimeCapabilities.installed()
        // A newly bundled or selected theme can add a more-specific stamped
        // icon for a target that previously settled on a generated MIME base.
        // Include that revision so the authority cache reruns discovery and lets
        // the more-specific theme artwork replace the older generic result.
        return "icon-discovery-v2:${registry.revision}:${icons.revision}:${theme.revision()}:" +
            "${com.infinifolder.viewer.RawMediaConfigStore.savedRevision}:${ThumbnailDecoder.CONTENT_REVISION}:" +
            "${capabilities.revision}:${capabilities.fingerprint()}"
    }
    fun close() {
        onArtworkChanged = null
        sidecarInvalidationRegistration.close()
        mutationRegistration.close()
        retries.shutdownNow()
    }
    /** Keep selected pixels visible and rerun discovery for only the requested targets. */
    fun rescanTargets(targetUris: Collection<Uri>, candidateAuthority: Int = IconAuthority.EXPLICIT_OVERRIDE) {
        if (targetUris.isEmpty()) return
        AuthoritativeIconCache.markForRescan(targetUris.distinct(), candidateAuthority)
    }
    /** Renumbered links can exchange paths even when size and timestamp match. */
    fun invalidateLinks(uris: Set<Uri>) {
        val prefixes = uris.map { "$it:" }
        fun matches(key: String) = prefixes.any { key.startsWith(it) || key.contains(":$it") }
        rendered.snapshot().keys.filter(::matches).forEach { rendered.remove(it) }
        identities.snapshot().keys.filter(::matches).forEach { identities.remove(it) }
        linkInfo.snapshot().keys.filter(::matches).forEach { linkInfo.remove(it) }
        ResourceArtworkCache.invalidateResources(uris)
        AuthoritativeIconCache.invalidateTargets(uris)
        NetworkIconTargets.forget(uris)
    }
    private fun linkKey(entry: ResourceEntry) = "${entry.uri}:${entry.metadata.modifiedAtMillis}:${entry.metadata.sizeBytes}"
    private fun identityCacheKey(entry:ResourceEntry) =
        "${linkKey(entry)}:${entry.metadata.name}:${entry.metadata.mimeType}:${registry.revision}:${io.github.gretchycat.infinistream.RuntimeCapabilities.installed().revision}"
    private fun rememberIdentity(entry:ResourceEntry,identity:IconIdentity) {
        identities.put(identityCacheKey(entry),IdentityCache(identity,System.currentTimeMillis()+30000))
    }
    fun peekShortcut(entry: ResourceEntry): ShortcutInfo? = linkInfo.get(linkKey(entry))
    /** Worker-only metadata access shared by listing and pinned-link presentation. */
    fun shortcutInfo(entry: ResourceEntry): ShortcutInfo? = (peekShortcut(entry)
        ?: IconWork.bounded(lane="metadata:${entry.ref.providerId}") { readShortcut(entry) })
        ?.also { NetworkIconTargets.remember(entry, it.targetUri) }
    fun sidecar(entry: ResourceEntry): ResourceEntry? = artworkCache.sidecar(entry)
    fun sidecar(uri: Uri, name: String = ""): ResourceEntry? = artworkCache.sidecar(uri, name)
    private fun signature(entry: ResourceEntry,iconRevision:String=revision()): String {
        val sidecar = ResourceIconSidecars.find(entry)
        val covers=if(entry.metadata.isDirectory)ResourceIconSidecars.directory(entry)?.candidates.orEmpty().joinToString {
            "${it.uri}:${it.metadata.modifiedAtMillis}:${it.metadata.sizeBytes}"
        } else ""
        val audioCover=if(AudioIconFormats.isAudio(MimeRegistry.effective(entry.metadata.name,entry.metadata.mimeType)))
            AudioArtworkResolver.coverRevision(entry) else ""
        return "icons-v13:${entry.uri}:${entry.metadata.name}:${entry.metadata.mimeType}:${entry.metadata.sizeBytes}:${entry.metadata.modifiedAtMillis}:$iconRevision:" +
            "${sidecar?.uri}:${sidecar?.metadata?.modifiedAtMillis}:${sidecar?.metadata?.sizeBytes}:$covers:$audioCover:${com.infinifolder.viewer.RawMediaConfigStore.revision(entry)}"
    }
    private fun targetRevision(entry: ResourceEntry): String =
        "icon-target-v1:${entry.uri}:${entry.metadata.name}:${entry.metadata.mimeType}:${entry.metadata.sizeBytes}:" +
            "${entry.metadata.modifiedAtMillis}:${entry.metadata.isDirectory}:${com.infinifolder.viewer.RawMediaConfigStore.revision(entry)}:" +
            DirectoryIconPresentation.revision(entry.uri) +
            if (ShortcutInfo.isShortcut(entry.metadata.name, entry.metadata.mimeType)) ":directory-link-artwork-v3" else ""
    private fun authorityPolicyRevision() = "icon-authority-v1"

    /** Snapshot only: do not trigger discovery, theme extraction, or decoding during a dump. */
    fun debugFolderState(entries: List<ResourceEntry>): String = buildString {
        append(theme.debugFolderState())
        entries.filter { it.metadata.isDirectory || ShortcutInfo.isShortcut(it.metadata.name, it.metadata.mimeType) }.take(64).forEach { entry ->
            val record = AuthoritativeIconCache.get(entry.uri, targetRevision(entry), authorityPolicyRevision())
            append("\nfolderCache name=${entry.metadata.name} uri=${entry.uri} source=${record?.sourceKind}")
            peekShortcut(entry)?.let { append(" linkTarget=${it.targetUri} directoryArtwork=${DirectoryIconPresentation.revision(entry.uri)}") }
            append(" authority=${record?.authority} sourceUri=${record?.sourceUri} sourceRevision=${record?.sourceRevision}")
            append(" renderKey=${record?.renderedKey} pixels=${record?.let(AuthoritativeIconCache::bitmap)?.let { "${it.width}x${it.height} bitmap=${it.generationId}" }}")
        }
    }

    private fun renderedCacheHit(entry: ResourceEntry,size: Int,iconRevision: String,allowRescan: Boolean): Icon? {
        val policy = authorityPolicyRevision()
        val target = targetRevision(entry)
        val record = AuthoritativeIconCache.get(entry.uri,target,policy) ?: return null
        if (record.authority == IconAuthority.UNASSIGNED || (!allowRescan && AuthoritativeIconCache.needsRescan(entry.uri)))
            return null
        val cached = rendered.get("${signature(entry,iconRevision)}:$size")
            ?.takeIf { System.currentTimeMillis() < it.expires }?.icon ?: return null
        return cached.takeIf {
            it.authority == record.authority && it.authoritativeUri == record.sourceUri &&
                it.sourceRevision == record.sourceRevision
        }
    }
    fun cached(entry: ResourceEntry, size: Int): Icon? {
        val policy = authorityPolicyRevision()
        val target = targetRevision(entry)
        AuthoritativeIconCache.ensure(entry.uri,target,policy,discoveryRevision())
        if (AuthoritativeIconCache.needsRescan(entry.uri)) return null
        val icon = authoritativeCacheHit(entry,size,target,policy) ?: return null
        val iconRevision = revision()
        rendered.put("${signature(entry,iconRevision)}:$size",Cached(icon,Long.MAX_VALUE))
        return icon
    }
    fun needsResolution(entry: ResourceEntry): Boolean {
        val policy = authorityPolicyRevision()
        val target = targetRevision(entry)
        val record = AuthoritativeIconCache.ensure(entry.uri,target,policy,discoveryRevision())
        return record.authority == IconAuthority.UNASSIGNED || AuthoritativeIconCache.needsRescan(entry.uri)
    }
    /** Returns only the current in-memory authority decision; it never rediscovers an icon. */
    fun authoritativeDescriptor(entry: ResourceEntry): AuthorityDescriptor {
        val policyRevision = authorityPolicyRevision()
        val targetRevision = targetRevision(entry)
        AuthoritativeIconCache.ensure(entry.uri, targetRevision, policyRevision, discoveryRevision())
        val record = AuthoritativeIconCache.get(entry.uri, targetRevision, policyRevision)
            ?: return AuthorityDescriptor(IconAuthority.UNASSIGNED, null, "")
        return AuthorityDescriptor(record.authority, record.sourceUri, record.sourceRevision)
    }
    /** First-frame lookup of the current authority and its already-rendered pixels. No discovery or I/O. */
    fun peekCached(entry:ResourceEntry,size:Int):Icon? {
        val target=targetRevision(entry)
        val policy=authorityPolicyRevision()
        val record=AuthoritativeIconCache.ensure(entry.uri,target,policy,discoveryRevision())
        val accessed=AuthoritativeIconCache.recordView(entry.uri) ?: record
        if(accessed.authority==IconAuthority.UNASSIGNED)return null
        val discoveryPending = AuthoritativeIconCache.needsRescan(entry.uri)
        val replaceStalePlainIcon = discoveryPending && accessed.authority <= IconAuthority.THEME_DEFAULT &&
            FileTypeIcons.hasStampedFileOverride(entry.metadata,
                accessed.mimeType.ifBlank { MimeRegistry.effective(entry.metadata.name,entry.metadata.mimeType) })
        val bitmap = if (replaceStalePlainIcon)
            FileTypeIcons.bitmap(entry.metadata,size,accessed.mimeType.takeIf { it.isNotBlank() })
        else AuthoritativeIconCache.bitmap(accessed)
        return Icon(bitmap,accessed.fallback,accessed.label,accessed.directory,
            accessed.program,accessed.sourceKind,accessed.mimeType,accessed.pending || discoveryPending,accessed.authority,
            accessed.sourceUri,accessed.sourceRevision,accessed.targetRevision)
    }
    fun identity(entry: ResourceEntry): IconIdentity {
        val key=identityCacheKey(entry)
        identities.get(key)?.takeIf {System.currentTimeMillis()<it.expires}?.let { return it.identity }
        val probeStarted = android.os.SystemClock.uptimeMillis()
        DiagnosticLog.record("artwork.identity.start",
            "name=${entry.metadata.name} provider=${entry.ref.providerId} mime=${entry.metadata.mimeType} size=${entry.metadata.sizeBytes}")
        val identity=identityResolver.resolve(entry.metadata.name,entry.metadata.mimeType) {
            val extensionMime = MimeRegistry.guess(entry.metadata.name)
            if (entry.metadata.sizeBytes == 0L && MimeRegistry.isTextBased(extensionMime)) extensionMime
            else if (entry.metadata.sizeBytes == 0L && AudioIconFormats.isAudio(extensionMime)) "application/octet-stream"
            else IconWork.bounded(lane="metadata:${entry.ref.providerId}") {
                if (FileMagicDetector.requiresPositionalProbe(entry.metadata.name, extensionMime)) {
                    FileMagicDetector.detectFromSource(entry.metadata.name, extensionMime,
                        ProviderStreams.resource(runtime.provider, entry.ref, entry.metadata, positional = true))
                } else {
                    FileMagicDetector.detectFromStream(
                        fileNameHint = entry.metadata.name,
                        expectedMimeType = extensionMime,
                        resourceLength = entry.metadata.sizeBytes
                    ) {
                        (runtime.provider.openRead(entry.ref) as? ProviderResult.Success)?.value ?: error("Cannot probe source")
                    }
                }
            }?.mimeType
        }
        identities.put(key,IdentityCache(identity,System.currentTimeMillis()+30000))
        DiagnosticLog.record("artwork.identity.complete",
            "name=${entry.metadata.name} provider=${entry.ref.providerId} candidates=${registry.candidates(entry.metadata.name).sorted()} associated=${identity.associated} ambiguous=${identity.ambiguous} detected=${identity.mimeType} magic=${identity.magicMime} elapsedMs=${android.os.SystemClock.uptimeMillis() - probeStarted}")
        return identity
    }
    fun resolve(entry: ResourceEntry, size: Int, deferCacheWrite: Boolean = false): Icon {
        require(size>0)
        // Never acquire a physical disk merely to identify its artwork.
        if (com.infinifolder.storage.UsbDriveProvider.owns(entry.uri))
            return fallback(entry, size).copy(bitmap = theme.resolvePlaceIcon("usb_storage", size),
                fallback = "🔌", source = "place-theme")
        if(Thread.currentThread().isInterrupted) return fallback(entry,size)
        // Link badges follow the destination even when explicit artwork/cache wins.
        if (!entry.metadata.isDirectory && ShortcutInfo.isShortcut(entry.metadata.name, entry.metadata.mimeType)) shortcutInfo(entry)
        val requestRevision = revision()
        val authorityPolicy = authorityPolicyRevision()
        val targetRevision = targetRevision(entry)
        AuthoritativeIconCache.ensure(entry.uri, targetRevision, authorityPolicy, discoveryRevision())
        if (!AuthoritativeIconCache.needsRescan(entry.uri))
            authoritativeCacheHit(entry, size, targetRevision, authorityPolicy)?.let { return it }
        val started=System.nanoTime()
        DiagnosticLog.record("artwork.resolve.start",
            "name=${entry.metadata.name} provider=${entry.ref.providerId} mime=${entry.metadata.mimeType} size=${entry.metadata.sizeBytes} iconPx=$size")
        var resolutionFailed = false
        val result=runCatching { resolve(entry,size,mutableSetOf()) }.getOrElse {
            resolutionFailed = true
            DiagnosticLog.record("artwork.resolve.failed",
                "name=${entry.metadata.name} provider=${entry.ref.providerId} mime=${entry.metadata.mimeType}", it)
            fallback(entry,size)
        }
        // A cancelled first-install wait or a theme switch must not cache old
        // artwork/fallback as a completed result for the current theme.
        if (Thread.currentThread().isInterrupted || revision() != requestRevision) return result
        val finalResult = cacheResolved(entry,size,result,requestRevision)
        if (!resolutionFailed) AuthoritativeIconCache.markResolved(
            entry.uri, targetRevision, authorityPolicy, discoveryRevision())
        val elapsed=(System.nanoTime()-started)/1_000_000
        if(elapsed>=100)DiagnosticLog.record("artwork.resolve.slow",
            "name=${entry.metadata.name} provider=${entry.ref.providerId} source=${finalResult.source} elapsedMs=$elapsed")
        DiagnosticLog.record("artwork.resolve.complete",
            "name=${entry.metadata.name} provider=${entry.ref.providerId} result=${finalResult.source} mime=${finalResult.mimeType} authority=${finalResult.authority} elapsedMs=$elapsed")
        return finalResult
    }

    private fun authorityRenderedKey(
        sourceUri: Uri,
        sourceRevision: String,
        size: Int,
        sourceKind: String,
        targetUri: Uri,
        targetRevision: String,
    ): String = ResourceIconRenderKey.build(
        sourceUri.toString(), sourceRevision, size, sourceKind, targetUri.toString(), targetRevision,
    )

    private fun authoritativeCacheHit(entry:ResourceEntry,size:Int,targetRevision:String,policyRevision:String):Icon? {
        val cached = AuthoritativeIconCache.get(entry.uri,targetRevision,policyRevision) ?: return null
        if (cached.authority == IconAuthority.UNASSIGNED) return null
        val updatedThemeRevision = currentThemeSourceRevision(cached)
        val themeChanged = updatedThemeRevision != null && updatedThemeRevision != cached.sourceRevision
        var selected = cached
        var bitmap = if (themeChanged) renderKnownAuthority(entry, cached, size)
            else AuthoritativeIconCache.bitmap(cached) ?: renderKnownAuthority(entry,cached,size)
        if (themeChanged && bitmap != null) {
            val source = cached.sourceUri
            if (source != null) {
                val refreshed = cached.copy(
                    sourceRevision = requireNotNull(updatedThemeRevision),
                    renderedKey = authorityRenderedKey(
                        source, requireNotNull(updatedThemeRevision), size, cached.sourceKind,
                        entry.uri, cached.targetRevision,
                    ),
                )
                selected = AuthoritativeIconCache.offer(refreshed, bitmap)
                if (selected.sourceKind != cached.sourceKind || selected.sourceUri != source ||
                    selected.authority != cached.authority) {
                    bitmap = AuthoritativeIconCache.bitmap(selected) ?: renderKnownAuthority(entry, selected, size)
                }
            }
        }
        // A bitmap miss does not invalidate the authority decision. Keep the
        // winning source selected until a target/source change explicitly
        // invalidates it; drawing a lower candidate here would be a downgrade.
        if (bitmap != null) AuthoritativeIconCache.putBitmap(selected,bitmap)
        return Icon(bitmap,selected.fallback,selected.label,selected.directory,selected.program,selected.sourceKind,
            selected.mimeType,selected.pending,selected.authority,selected.sourceUri,selected.sourceRevision,selected.targetRevision)
    }

    private fun currentThemeSourceRevision(entry: AuthoritativeIconCache.Entry): String? {
        if (entry.sourceKind !in setOf(
                "theme_mime", "archive_folder", "theme_category", "directory-theme", "container-theme",
                "place-theme", "browser-location", "installed-applications", "application-public", "scheme",
                "raw-audio-metadata", "raw-image-fallback", "target-metadata"
            )) return null
        return if (entry.sourceRevision.startsWith("target-theme:"))
            "target-theme:${theme.revision()}"
        else revision() + if (entry.sourceKind == "directory-theme")
            ":directory-artwork=${DirectoryIconPresentation.revision(entry.targetUri)}" else ""
    }

    private fun renderKnownAuthority(entry:ResourceEntry,cached:AuthoritativeIconCache.Entry,size:Int):Bitmap? {
        if (cached.authority == IconAuthority.EXPLICIT_OVERRIDE) {
            if (cached.sourceKind == "link-override")
                return shortcutInfo(entry)?.iconBase64?.let { CustomIconStore.decodeBase64Bitmap(it) }
            return cached.sourceUri?.let { decoder.decode(it,size) }
        }
        if (cached.authority == IconAuthority.DIRECTORY_COVER)
            return cached.sourceUri?.let { decoder.decode(it,size) }
        if (cached.sourceKind == "audio-embedded-art") return audioArtwork.renderEmbedded(entry,size)
        if (cached.authority == IconAuthority.CONTENT_THUMBNAIL) {
            if (cached.sourceKind == "content-provider-thumbnail")
                return cached.sourceUri?.let { documentThumbnail(it, size) }
            if (cached.sourceKind == "raw-image-thumbnail") {
                val raw=com.infinifolder.viewer.RawMediaConfigStore.load(appContext,entry,discover=false)
                if (raw?.kind=="image") return com.infinifolder.viewer.RawMediaRendering.thumbnail(appContext,entry,raw,size)
            }
            if (cached.sourceKind == "thumbnail") {
                val ref=runtime.provider.refForUri(entry.uri) ?: return null
                return com.infinifolder.preview.LibraryThumbnails.render(appContext.contentResolver,
                    com.infinifolder.storage.ProviderStreams.resource(runtime.provider,ref,entry.metadata.copy(mimeType=cached.mimeType)),size)
                    ?: decoder.decode(entry.uri,size,registry.rendererExtension(cached.mimeType,entry.metadata.name),cached.mimeType)
            }
            return cached.sourceUri?.let { decoder.decode(it,size) }
        }
        if (cached.sourceKind == "directory-theme" || cached.sourceKind == "container-theme") {
            // The cache belongs to the displayed link, but these pixels belong
            // to its directory target. Rendering the .iflink as a file instead
            // selects the generic package/archive icon.
            val target = if (ShortcutInfo.isShortcut(entry.metadata.name, entry.metadata.mimeType)) {
                val info = shortcutInfo(entry) ?: return null
                val uri = runCatching { Uri.parse(info.targetUri) }.getOrNull() ?: return null
                DirectoryLinkArtwork.targetEntry(entry, uri,
                    info.targetIsDirectory || cached.directory, info.targetMimeType)
            } else entry
            return directoryTheme(target, size, entry.uri).bitmap
        }
        if (cached.sourceKind == "place-theme") {
            val placeId = storagePlaces.forUri(entry.uri)
            return placeId?.let { theme.resolvePlaceIcon(it,size) } ?: directoryTheme(entry,size).bitmap
        }
        if (cached.sourceKind == "raw-audio-metadata")
            return theme.resolveLogicalIcon("audio-x-generic",size)
                ?: FileTypeIcons.bitmap(entry.metadata.copy(mimeType="audio/pcm"),size,"audio/pcm")
        if (cached.sourceKind == "raw-image-fallback")
            return theme.resolveLogicalIcon("image-x-generic",size)
                ?: FileTypeIcons.bitmap(entry.metadata.copy(mimeType="image/x-infinifolder-raw"),size,"image/x-infinifolder-raw")
        if (cached.sourceKind == "theme_mime") {
            val record = registry.mime(cached.mimeType)
            return if (AudioIconFormats.isAudio(cached.mimeType)) theme.resolveAudioIcon(
                entry.metadata.copy(mimeType=cached.mimeType),size,record.iconName)
            else theme.resolveMimeSpecific(cached.mimeType,size,record.iconName,entry.metadata.name)
        }
        if (cached.sourceKind == "archive_folder")
            return if (archives.inspect(entry.copy(metadata=entry.metadata.copy(mimeType=cached.mimeType))).browsable)
                theme.resolveLogicalIcon("folder-archive",size)
                    ?: FileTypeIcons.bitmap(entry.metadata.copy(mimeType=cached.mimeType),size,cached.mimeType)
            else null
        if (cached.sourceKind == "theme_category")
            return theme.resolveMimeDefaults(cached.mimeType,size) ?: theme.resolveMimeCategory(cached.mimeType,size)
        if (cached.sourceKind == "uri-rule")
            return cached.sourceUri?.let { uriRule(it.toString(), size) }
        if (cached.sourceKind == "target-metadata" && ShortcutInfo.isShortcut(entry.metadata.name, entry.metadata.mimeType))
            shortcutInfo(entry)?.let { playSystemIcon(it,size) }?.let { return it }
        if (cached.sourceKind == "browser-location") {
            val location = BrowserLocations.find(entry.uri) ?: return null
            return if (location.key in setOf("network", "saf_locations", "pin_board"))
                theme.resolveFolderIcon(location.title, size) ?: theme.resolveLogicalIcon("folder", size) ?: FileTypeIcons.folder(size)
            else theme.resolveLogicalIcon(location.iconName, size) ?: FileTypeIcons.folder(size)
        }
        if (cached.sourceKind == "scheme") {
            val target = cached.sourceUri ?: entry.uri
            val scheme = target.scheme.orEmpty().lowercase()
            val protocol = when {
                scheme in setOf("http", "https") -> "WEB"
                LinkIcons.isMagnet(target) -> "MAGNET"
                ContainerUris.networkType(target) != null -> LinkIcons.networkProtocol(target, runtime.connections.list())
                else -> scheme
            }
            return theme.resolveSchemeIcon(scheme,size) ?: LinkIcons.protocol(protocol,size)
        }
        if (cached.sourceKind == "installed-applications")
            return theme.resolvePlaceIcon("installed_apps",size) ?: FileTypeIcons.installedApplications(size)
        if (cached.sourceKind == "application-public")
            return theme.resolvePlaceIcon("application_public",size) ?: FileTypeIcons.installedApplications(size)
        if (cached.sourceKind == "provider-category") return null
        if (cached.sourceKind == "provider-app") {
            val sourceUri = cached.sourceUri ?: entry.uri
            return AppsUri.getPackageName(sourceUri)?.let { runtime.apps.getAppIconBitmap(it,size,useDiskCache=false) }
        }
        if (cached.sourceKind == "provider-app-storage") {
            val authority = (cached.sourceUri ?: entry.uri).authority.orEmpty()
            return AppDocumentSources.getProgramPackage(appContext,authority)
                ?.let { runtime.apps.getAppIconBitmap(it,size,useDiskCache=false) }
        }
        val record=registry.mime(cached.mimeType)
        return overrideBitmap(record.overrideIcon,cached.mimeType,size)
            ?: theme.resolveMimeSpecific(cached.mimeType,size,record.iconName,entry.metadata.name)
            ?: theme.resolveMimeCategory(cached.mimeType,size)
            ?: FileTypeIcons.bitmap(entry.metadata.copy(mimeType=cached.mimeType),size,cached.mimeType)
    }

    private fun cacheResolved(entry:ResourceEntry,size:Int,result:Icon,requestRevision:String):Icon {
        if(Thread.currentThread().isInterrupted || revision()!=requestRevision)return result
        val targetRevision=targetRevision(entry)
        val authorityPolicy=authorityPolicyRevision()
        val typed=withAuthority(entry,result,targetRevision,requestRevision,size)
        // Theme artwork also depends on the target's name and storage role.
        // A shared directory MIME source must never share pixels between a
        // plain folder and a named folder with an overlay.
        val renderedKey = typed.authoritativeUri?.let { source ->
            authorityRenderedKey(
                source, typed.sourceRevision, size, typed.source, entry.uri, targetRevision,
            )
        }
        val record=AuthoritativeIconCache.Entry(
            targetUri=entry.uri, authority=typed.authority, sourceUri=typed.authoritativeUri,
            sourceRevision=typed.sourceRevision, targetRevision=targetRevision, policyRevision=authorityPolicy,
            renderedKey=renderedKey,
            sourceKind=typed.source, mimeType=typed.mimeType, fallback=typed.fallback, label=typed.label,
            directory=typed.directory, program=typed.program, pending=typed.pending,
            discoveryRevision=discoveryRevision())
        val selected=AuthoritativeIconCache.offer(record,typed.bitmap)
        val finalIcon=if(selected.authority==typed.authority && selected.sourceUri==typed.authoritativeUri &&
            selected.sourceKind==typed.source && selected.sourceRevision==typed.sourceRevision) typed
            else authoritativeCacheHit(entry,size,targetRevision,authorityPolicy) ?: typed
        val expires=if(finalIcon.pending)System.currentTimeMillis()+500L else Long.MAX_VALUE
        rendered.put("${signature(entry,requestRevision)}:$size",Cached(finalIcon,expires))
        return finalIcon
    }

    private fun withAuthority(entry:ResourceEntry,icon:Icon,targetRevision:String,policyRevision:String,size:Int):Icon {
        val authority=IconAuthority.forSource(icon.source)
        val source=icon.authoritativeUri ?: when (icon.source) {
            "file-override" -> artworkCache.sidecar(entry)?.uri ?: entry.uri
            "directory-cover", "audio-directory-cover" -> ResourceIconSidecars.directory(entry)?.candidates
                ?.firstOrNull { !DirectoryIconResolver.isExplicitIconFileName(it.metadata.name) }?.uri ?: entry.uri
            "directory-icon" -> ResourceIconSidecars.directory(entry)?.candidates
                ?.firstOrNull { DirectoryIconResolver.isExplicitIconFileName(it.metadata.name) }?.uri ?: entry.uri
            "uri-rule" -> icon.authoritativeUri ?: linkedTargetUri(entry) ?: entry.uri
            "scheme" -> icon.authoritativeUri ?: linkedTargetUri(entry) ?: entry.uri
            else -> if (authority == IconAuthority.MIME_DEFAULT)
                Uri.parse("infiniforge-icon://mime/${Uri.encode(icon.mimeType.ifBlank { entry.metadata.mimeType })}/${Uri.encode(icon.source)}")
            else entry.uri
        }
        val sourceRevision=icon.sourceRevision.ifBlank {
            val sourceEntry=when {
                source==entry.uri -> entry
                else -> ResourceIconSidecars.find(entry)?.takeIf { it.uri==source }
                    ?: ResourceIconSidecars.directory(entry)?.candidates?.firstOrNull { it.uri==source }
            }
            if (icon.source == "directory-theme")
                "$policyRevision:directory-artwork=${DirectoryIconPresentation.revision(entry.uri)}"
            else sourceEntry?.let { "${it.uri}:${it.metadata.sizeBytes}:${it.metadata.modifiedAtMillis}" } ?: policyRevision
        }
        return icon.copy(authority=authority,authoritativeUri=source,sourceRevision=sourceRevision,targetRevision=targetRevision)
    }
    /** Keeps the old caller contract; normal icon cache writes stay in memory/app cache. */
    fun cacheDisplayed(entry: ResourceEntry, size: Int, icon: Icon) {
        cacheResolved(entry,size,icon,revision())
    }
    private fun fallback(entry: ResourceEntry, size: Int): Icon = Icon(
        if(AppsUri.isRoot(entry.uri))FileTypeIcons.installedApplications(size)
        else if(entry.metadata.isDirectory)FileTypeIcons.folder(size) else FileTypeIcons.bitmap(
            entry.metadata.copy(mimeType=MimeRegistry.guess(entry.metadata.name)), size, MimeRegistry.guess(entry.metadata.name)),
        if(AppsUri.isRoot(entry.uri))"▦" else FileIconView.fallback(entry.metadata),entry.metadata.name,entry.metadata.isDirectory)
    private fun notifyChanged(uri: Uri) {
        val prefix = "icons-v13:$uri:"
        rendered.snapshot().keys.filter { it.startsWith(prefix) }.forEach { rendered.remove(it) }
        AuthoritativeIconCache.invalidateTarget(uri)
        val dependents = AuthoritativeIconCache.invalidateSource(uri)
        onArtworkChanged?.invoke(uri)
        dependents.forEach { target -> onArtworkChanged?.invoke(target) }
    }
    private fun overrideBitmap(value:String?,mime:String?,size:Int):Bitmap? =
        IconOverrideAssets.decode(appContext.filesDir,icons,decoder,value,mime,size)
    private fun uriRule(raw: String,size: Int): Bitmap? {
        val rule=registry.matchUri(raw) ?: return null
        return overrideBitmap(rule.overrideIcon,null,size) ?: theme.resolveLogicalIcon(rule.iconName,size)
    }
    private fun documentThumbnail(uri: Uri, size: Int): Bitmap? = IconWork.bounded(lane="thumbnail:content") {
        io.github.gretchycat.infiniselect.DocumentAccess.thumbnail(appContext, uri, size)
    }
    private fun linkedTargetUri(entry: ResourceEntry): Uri? = shortcutInfo(entry)?.targetUri
        ?.let { runCatching { Uri.parse(IconRegistry.normalizeUri(it)) }.getOrNull() }
    private fun sourceRevision(uri: Uri): String {
        val ref=runtime.provider.refForUri(uri) ?: return uri.toString()
        val entry=(IconWork.bounded(lane="metadata:${ref.providerId}") {
            runtime.provider.stat(ref)
        } as? ProviderResult.Success)?.value ?: return uri.toString()
        return "${entry.uri}:${entry.metadata.sizeBytes}:${entry.metadata.modifiedAtMillis}:${entry.metadata.mimeType}"
    }
    private fun applicationIcon(uri: Uri, name: String, size: Int): Icon? {
        if (!AppsUri.isAppUri(uri)) return null
        val packageName = AppsUri.getPackageName(uri) ?: return null
        val bitmap = runtime.apps.getAppIconBitmap(packageName, size, useDiskCache = false) ?: return null
        val updatedAt = runtime.apps.getAppItem(packageName)?.lastUpdateTime ?: 0L
        return Icon(bitmap, "🔗", name, false, source = "provider-app",
            mimeType = "application/vnd.android.package-archive", authoritativeUri = uri,
            sourceRevision = "app:$packageName:$updatedAt")
    }
    private fun resolve(entry: ResourceEntry,size: Int,seen: MutableSet<ResourceRef>, presentationUri: Uri = entry.uri): Icon {
        val base=fallback(entry,size)
        browserLocation(entry.uri,entry.metadata.name,size)?.let { return it }
        if(!seen.add(entry.ref) || seen.size>16)return base.copy(bitmap=LinkIcons.protocol("BROKEN",size),source="broken-link")
        if(ShortcutInfo.isShortcut(entry.metadata.name,entry.metadata.mimeType))return link(entry,size,seen)
        if(LinkIcons.isMagnet(entry.uri))return base.copy(bitmap=theme.resolveSchemeIcon("magnet",size) ?: LinkIcons.protocol("MAGNET",size),source="scheme")
        if(entry.metadata.isSymbolicLink) {
            val target=(IconWork.bounded(lane="metadata:${entry.ref.providerId}") { LinkResolver.resolve(runtime.provider,entry) } as? ProviderResult.Success)?.value?.entry
            if(target!=null)return resolve(target,size,seen).copy(label=entry.metadata.name)
            return base.copy(bitmap=LinkIcons.protocol("BROKEN",size),source="broken-link")
        }
        if(AppsUri.isRoot(entry.uri))return installedApplications(entry.metadata.name,size)
        if(AppsUri.isAppUri(entry.uri))return applicationIcon(entry.uri,entry.metadata.name,size)
            ?: base.copy(source="missing-app-fallback",authoritativeUri=entry.uri,sourceRevision=sourceRevision(entry.uri))
        if(AppsUri.isCategoryUri(entry.uri)) {
            val category = AppsUri.getCategoryName(entry.uri).orEmpty()
            return base.copy(bitmap=theme.resolveAppCategoryIcon(category,size),
                fallback=runtime.apps.getCategoryIcon(category),source="provider-category")
        }
        if(entry.metadata.isDirectory) {
            val sidecar=IconWork.bounded(lane="metadata:${entry.ref.providerId}") { artworkCache.load(entry,size,false) }
            if(sidecar!=null && !sidecar.generated && IconBitmapUsability.visible(sidecar.bitmap))
                return base.copy(bitmap=sidecar.bitmap,source="file-override",authoritativeUri=artworkCache.sidecar(entry)?.uri)
            return directory(entry,size,seen,presentationUri)
        }
        // Pass 2: validate the suffix-selected identity before metadata or
        // thumbnail work. Identity results are cached independently per source.
        val id=identity(entry)
        var resolvedIdentity=id
        var parserValidatedImage:Bitmap?=null
        // A successful image parser/decode can verify a weak or provider-blocked
        // signature probe. This is still validation, before the content phase.
        if(MimeRegistry.isUnspecified(id.mimeType)) {
            val imageCandidate=registry.candidates(entry.metadata.name).singleOrNull()?.let(MimeRegistry::normalize)
                ?.takeIf { it.startsWith("image/") || it in ImageFormats.animationMimeTypes }
            val extension=imageCandidate?.let { registry.rendererExtension(it,entry.metadata.name) }
            if(imageCandidate!=null && extension!=null) {
                parserValidatedImage=IconWork.bounded(2500,lane="thumbnail:${entry.ref.providerId}") {
                    decoder.decode(entry.uri,size,extension,imageCandidate)
                }
                if(parserValidatedImage!=null) {
                    resolvedIdentity=id.copy(mimeType=imageCandidate,associated=true,magicMime=imageCandidate)
                    rememberIdentity(entry,resolvedIdentity)
                    DiagnosticLog.record("artwork.identity.image-parser-validated",
                        "name=${entry.metadata.name} candidate=$imageCandidate extension=$extension")
                }
            }
        }
        // Pass 3 starts here: content metadata and artwork are consulted only
        // after extension and parser/signature identity have settled.
        // Explicit artwork is resolved only after the file identity pass.
        if(ResourceIconSidecars.find(entry)!=null || !ResourceIconSidecars.hasObserved(entry)) {
            val saved=IconWork.bounded(lane="metadata:${entry.ref.providerId}") {artworkCache.load(entry,size,false)}
            if(saved!=null && !saved.generated && IconBitmapUsability.visible(saved.bitmap))return base.copy(bitmap=saved.bitmap,source="file-override",authoritativeUri=artworkCache.sidecar(entry)?.uri)
        }
        val rawMetadata=if(com.infinifolder.viewer.RawMediaConfigStore.mightHave(entry))
            IconWork.bounded(lane="metadata:${entry.ref.providerId}") {
                com.infinifolder.viewer.RawMediaConfigStore.load(appContext,entry,discover=!ResourceIconSidecars.hasObserved(entry))
            } else null
        rawMetadata?.let {raw->
            if(raw.kind=="image"){
                val image=IconWork.bounded(3000,lane="thumbnail:${entry.ref.providerId}") {
                    com.infinifolder.viewer.RawMediaRendering.thumbnail(appContext,entry,raw,size)
                }
                return base.copy(bitmap=image ?: theme.resolveLogicalIcon("image-x-generic",size)
                    ?: FileTypeIcons.bitmap(entry.metadata.copy(mimeType="image/x-infinifolder-raw"),size),
                    source=if(image!=null)"raw-image-thumbnail" else "raw-image-fallback",mimeType="image/x-infinifolder-raw")
            }
            if(raw.kind=="audio")return base.copy(bitmap=theme.resolveLogicalIcon("audio-x-generic",size)
                ?:FileTypeIcons.bitmap(entry.metadata.copy(mimeType="audio/pcm"),size),source="raw-audio-metadata",mimeType="audio/pcm")
        }
        val meta=entry.metadata.copy(mimeType=resolvedIdentity.mimeType)
        val storedRecord=registry.mime(resolvedIdentity.mimeType)
        // User MIME presentation settings must not turn an image into a type
        // glyph. Once identity validation says this is a renderable image or
        // animation, always prefer its actual content thumbnail; a failed
        // render still falls through to the effective MIME icon below.
        val modelThumbnail=CompanionViewerDefaults.isMeshType(meta.name,resolvedIdentity.mimeType)
        val record=if(ImageFormats.isRenderableMime(resolvedIdentity.mimeType) || modelThumbnail)
            storedRecord.copy(isImage=true,overrideImageIcon=false) else storedRecord
        var artworkPending=false
        if(AudioIconFormats.isAudio(resolvedIdentity.mimeType) && !ArchiveFormats.isPlaylist(meta.name,resolvedIdentity.mimeType)) {
            val audio=audioArtwork.resolve(entry.copy(metadata=meta),size)
            artworkPending=audio.pending
            retryPending(entry,audio.pending)
            audio.artwork?.let {
                return base.copy(bitmap=it.bitmap,source=it.source,mimeType=resolvedIdentity.mimeType,
                    authoritativeUri=it.sourceUri,sourceRevision=it.sourceRevision,pending=artworkPending)
            }
        }
        val genericArchive=ArchiveFormats.isDefaultBrowsableArchive("",resolvedIdentity.mimeType)
        for(step in IconPolicy.steps(record,genericArchive)) {
            if(Thread.currentThread().isInterrupted)break
            val bitmap:Bitmap?=when(step) {
                IconPolicy.Step.THUMBNAIL -> parserValidatedImage ?: (if(modelThumbnail)
                    IconWork.bounded(2000,lane="thumbnail:${entry.ref.providerId}") {
                        com.infinifolder.preview.LibraryThumbnails.render(appContext.contentResolver,
                            com.infinifolder.storage.ProviderStreams.resource(runtime.provider,entry.ref,meta),size)
                    } else com.infinifolder.preview.LibraryThumbnails.render(appContext.contentResolver,
                        com.infinifolder.storage.ProviderStreams.resource(runtime.provider,entry.ref,meta),size))
                    ?: if(resolvedIdentity.mimeType in BookArtworkResolver.MIME_TYPES)
                    bookArtwork.resolve(entry.copy(metadata=meta),size)
                else IconWork.bounded(2000,lane="thumbnail:${entry.ref.providerId}") {
                    if(resolvedIdentity.mimeType=="application/vnd.android.package-archive")resolveApkIcon(entry,size)
                    else if(ImageFormats.hasDosTextPreview(meta))decoder.decodeTextPreview(entry.uri,size,true)
                    else decoder.decode(entry.uri,size,registry.rendererExtension(resolvedIdentity.mimeType,entry.metadata.name),resolvedIdentity.mimeType)
                }
                IconPolicy.Step.MIME_OVERRIDE -> overrideBitmap(record.overrideIcon,resolvedIdentity.mimeType,size)
                IconPolicy.Step.THEME_MIME -> if(AudioIconFormats.isAudio(resolvedIdentity.mimeType))theme.resolveAudioIcon(meta,size,record.iconName)
                    else theme.resolveMimeSpecific(resolvedIdentity.mimeType,size,record.iconName,meta.name)
                IconPolicy.Step.ARCHIVE_FOLDER -> if(archives.inspect(entry.copy(metadata=meta)).browsable)
                    theme.resolveLogicalIcon("folder-archive",size) ?: FileTypeIcons.bitmap(meta,size,resolvedIdentity.mimeType) else null
                IconPolicy.Step.GENERATED_TYPE -> FileTypeIcons.bitmap(meta,size,resolvedIdentity.mimeType)
                IconPolicy.Step.THEME_CATEGORY -> theme.resolveMimeDefaults(resolvedIdentity.mimeType,size) ?: theme.resolveMimeCategory(resolvedIdentity.mimeType,size)
                IconPolicy.Step.GENERIC -> FileTypeIcons.bitmap(meta,size,resolvedIdentity.mimeType)
            }
            if(bitmap!=null && IconBitmapUsability.visible(bitmap))return base.copy(bitmap=bitmap,source=step.name.lowercase(),mimeType=resolvedIdentity.mimeType,pending=artworkPending)
        }
        return base.copy(mimeType=resolvedIdentity.mimeType,pending=artworkPending)
    }
    /** Shared folder/device baseline. Bounded Android root metadata only, no directory listing. Worker-only. */
    fun directoryTheme(entry:ResourceEntry,size:Int,presentationUri:Uri=entry.uri):Icon {
        if(AppsUri.isRoot(entry.uri))return installedApplications(entry.metadata.name,size)
        val original=fallback(entry,size)
        val metadata=directoryIconMetadata(entry)
        if(!metadata.isDirectory) {
            val id=identityResolver.resolve(metadata.name,metadata.mimeType) {null}
            val record=registry.mime(id.mimeType)
            val artwork=overrideBitmap(record.overrideIcon,id.mimeType,size)
                ?: theme.resolveMimeSpecific(id.mimeType,size,record.iconName,metadata.name)
                ?: theme.resolveLogicalIcon("package-x-generic",size)
                ?: FileTypeIcons.bitmap(metadata.copy(mimeType=id.mimeType),size,id.mimeType)
            return original.copy(bitmap=artwork,source="container-theme",mimeType=id.mimeType)
        }
        if (DirectoryIconPresentation.categories(presentationUri)) {
            theme.resolveAppCategoryIcon(entry.metadata.name, size)?.let { category ->
                return original.copy(bitmap=category, source="directory-theme")
            }
        }
        val place = storagePlaces.forUri(entry.uri)
        val placeBitmap = place?.let { theme.resolvePlaceIcon(it,size) }
        val folderBitmap = if (placeBitmap == null) theme.resolveFolderIcon(entry.metadata.name,size) else null
        DiagnosticLog.record("artwork.directory-theme",
            "name=${entry.metadata.name} uri=${entry.uri} place=$place placeHit=${placeBitmap!=null} folderHit=${folderBitmap!=null} fallback=${placeBitmap==null && folderBitmap==null} theme=${theme.revision()}")
        return original.copy(bitmap=placeBitmap ?: folderBitmap ?: original.bitmap,source="directory-theme")
    }
    /** A mounted container is navigable like a directory, but keeps its file identity.
     * Internal archive directories continue to use normal folder artwork. No I/O. */
    fun directoryIconMetadata(entry:ResourceEntry):ResourceMetadata {
        if(!ArchiveUri.isArchiveUri(entry.uri) || ArchiveUri.getEntryPath(entry.uri).isNotEmpty())return entry.metadata
        val source=ArchiveUri.getSourceUri(entry.uri)
        val sourceName=if(ArchiveUri.isArchiveUri(source))ArchiveUri.getEntryPath(source).substringAfterLast('/')
            else source.lastPathSegment?.substringAfterLast('/').orEmpty()
        val name=entry.metadata.name.takeIf {MimeRegistry.guess(it)!="application/octet-stream"}
            ?: sourceName.ifBlank {entry.metadata.name}
        return entry.metadata.copy(name=name,mimeType=MimeRegistry.guess(name),isDirectory=false)
    }
    private fun installedApplications(name:String,size:Int)=Icon(
        theme.resolvePlaceIcon("installed_apps",size) ?: FileTypeIcons.installedApplications(size),
        "▦",name,true,source="installed-applications")

    fun resolveApplicationPublic(name:String,size:Int)=Icon(
        theme.resolvePlaceIcon("application_public",size) ?: FileTypeIcons.installedApplications(size),
        "▦",name,true,source="application-public")

    private fun browserLocation(uri: Uri, name: String, size: Int): Icon? {
        val location = BrowserLocations.find(uri) ?: return null
        return when (location.key) {
            "installed_apps" -> installedApplications(name, size)
            "application_public" -> resolveApplicationPublic(name, size)
            "network", "saf_locations" -> Icon(theme.resolveFolderIcon(name, size) ?: theme.resolveLogicalIcon("folder", size),
                location.fallback, name, true, source="browser-location")
            "pin_board" -> (if (runtime.local.hasAccess()) resolveTarget(
                runtime.local.uriFor(File(runtime.local.store.root,PinBoardDirectory.RELATIVE_PATH)),
                name,true,null,size,mutableSetOf()) else null)
                ?: Icon(theme.resolveFolderIcon(name, size) ?: theme.resolveLogicalIcon("folder", size),location.fallback,name,true,source="browser-location")
            else -> Icon((if(location.key == "internal_shared") theme.resolvePlaceIcon(location.key, size) else null)
                ?: theme.resolveLogicalIcon(location.iconName, size), location.fallback, name, true, source="browser-location")
        }
    }

    /** Provider ownership and package artwork do not require a document-tree grant. */
    fun resolveAppStorage(authority:String,name:String,size:Int):Icon {
        val owner=AppDocumentSources.getProgramPackage(appContext,authority)
        val bitmap=owner?.let {runtime.apps.getAppIconBitmap(it,size)}
        return if(bitmap!=null)Icon(bitmap,"▦",name,true,source="provider-app-storage")
            else resolveApplicationPublic(name,size)
    }

    /** Discovery seeds the authority cache; this first-frame lookup never queries PackageManager. */
    fun peekAppStorageIcon(authority:String,size:Int):Bitmap? =
        AppDocumentSources.getProgramPackage(null,authority)?.let {runtime.apps.getCachedAppIconBitmap(it,size)}
    private fun retryPending(entry:ResourceEntry,pending:Boolean) {
        if(pending && retryCounts.merge(entry.uri.toString(),1,Int::plus)!!<=8)
            retries.schedule({notifyChanged(entry.uri)},500,TimeUnit.MILLISECONDS)
        if(!pending)retryCounts.remove(entry.uri.toString())
    }
    private fun directory(entry: ResourceEntry,size: Int,seen:MutableSet<ResourceRef>,presentationUri:Uri): Icon {
        val base=directoryTheme(entry,size,presentationUri)
        fun sourceIcon(pending:Boolean):Icon {
            // Mounting changes navigation capability, not the source file's icon.
            // This also shares EPUB/PDF cover and per-file override behavior with
            // the ordinary listing; explicit inner directory covers still win.
            if(ArchiveUri.isArchiveUri(entry.uri) && ArchiveUri.getEntryPath(entry.uri).isEmpty()) {
                val uri=ArchiveUri.getSourceUri(entry.uri)
                val source=runtime.provider.refForUri(uri)?.let {ref ->
                    (IconWork.bounded(lane="metadata:${ref.providerId}") {runtime.provider.stat(ref)} as? ProviderResult.Success)?.value
                }
                if(source!=null && !source.metadata.isDirectory)
                    return resolve(source,size,seen).copy(label=entry.metadata.name,directory=true,pending=pending)
            }
            return base.copy(pending=pending)
        }
        val observed=ResourceIconSidecars.directory(entry)?.takeIf {
            it.complete && System.currentTimeMillis()-it.observedAt in 0..5000
        }
        val success=if(observed==null)IconWork.bounded(lane="directory:${entry.ref.providerId}") {
            runtime.provider.list(entry.ref)
        } as? ProviderResult.Success else null
        val items=success?.value.orEmpty()
        val pending=success?.isLoading==true
        retryPending(entry,pending)
        if(success!=null)ResourceIconSidecars.observe(items,entry.uri,complete=!pending)
        val possible=observed?.candidates ?: DirectoryIconResolver.candidates(items)
        if(possible.isEmpty())return sourceIcon(pending)
        val caseSensitive=(IconWork.bounded(300,lane="directory:${entry.ref.providerId}") {
            (runtime.provider.fileSystemInfo(entry.ref) as? ProviderResult.Success)?.value?.caseSensitive
        }) ?: (entry.ref.providerId!="smb")
        val candidates=DirectoryIconResolver.candidates(possible,caseSensitive)
        val started=System.currentTimeMillis()
        for(candidate in candidates) {
            if(Thread.currentThread().isInterrupted || System.currentTimeMillis()-started>3000)break
            val bitmap=IconWork.bounded(1500,lane="thumbnail:${candidate.ref.providerId}") { if(ImageFormats.hasDosTextPreview(candidate.metadata))decoder.decodeTextPreview(candidate.uri,size,true) else decoder.decode(candidate.uri,size) }
            if(bitmap!=null && IconBitmapUsability.visible(bitmap))return base.copy(bitmap=bitmap,
                source=if(DirectoryIconResolver.isExplicitIconFileName(candidate.metadata.name))"directory-icon" else "directory-cover",
                authoritativeUri=candidate.uri,
                sourceRevision="${candidate.uri}:${candidate.metadata.sizeBytes}:${candidate.metadata.modifiedAtMillis}",pending=pending)
        }
        return sourceIcon(pending)
    }
    fun resolveLocation(uri:Uri,name:String,size:Int):Icon {
        val rule=runCatching {uriRule(uri.toString(),size)}.getOrNull()
        if(rule!=null)return Icon(rule,"🔗",name,true,source="uri-rule")
        browserLocation(uri,name,size)?.let { return it }
        if(AppsUri.isRoot(uri))return installedApplications(name,size)
        val scheme=uri.scheme.orEmpty().lowercase()
        resolveTarget(uri,name,true,null,size,mutableSetOf())?.let { return it.copy(label=name) }
        if(scheme in setOf("magnet","torrent")) {
            return Icon(theme.resolveSchemeIcon(scheme,size) ?: LinkIcons.protocol(LinkIcons.networkProtocol(uri,runtime.connections.list()),size),
                "🔗",name,true,source="scheme")
        }
        val ref=runtime.provider.refForUri(uri)
        return if(ref!=null)resolve(ResourceEntry(ref,ResourceMetadata(name,"vnd.android.document/directory",null,null,true),uri),size)
            else Icon(theme.resolveSchemeIcon(scheme,size) ?: LinkIcons.protocol(scheme,size),"🔗",name,true,source="scheme")
    }
    /** Use the owning provider for every storage target, including bound remote URIs.
     * An idle/offline connection needs no new login or network request just to draw a link. */
    private fun resolveTarget(target:Uri,name:String,directory:Boolean,mime:String?,size:Int,seen:MutableSet<ResourceRef>,presentationUri:Uri?=null):Icon? {
        if(target.scheme?.lowercase() in setOf("magnet","torrent"))return null
        val ref=runtime.provider.refForUri(target) ?: return null
        val resource=NetworkIconTargets.resource(appContext,target)
        val connection=resource?.key
        if(resource==null || NetworkConnectionStatus.state(resource)==NetworkConnectionStatus.State.CONNECTED) {
            val entry=(IconWork.bounded(lane="metadata:${ref.providerId}") {runtime.provider.stat(ref)} as? ProviderResult.Success)?.value
            if(entry!=null) {
                // A folder link uses its containing directory's presentation.
                // Keep that baseline in the link cache, not the target's cache,
                // so browsing the target elsewhere cannot change these pixels.
                if (entry.metadata.isDirectory && presentationUri != null)
                    return resolve(entry, size, seen, presentationUri)
                // Reuse the actual target's icon cache; nested links still need cycle checks.
                val cacheable=entry.ref !in seen && LinkResolver.kind(entry.metadata)==null
                if(cacheable && !needsResolution(entry)) cached(entry,size)?.let {return it}
                val requestRevision=revision()
                if (!cacheable) return resolve(entry,size,seen)
                val policy=authorityPolicyRevision()
                val target=targetRevision(entry)
                AuthoritativeIconCache.ensure(entry.uri,target,policy,discoveryRevision())
                if (!AuthoritativeIconCache.needsRescan(entry.uri))
                    authoritativeCacheHit(entry,size,target,policy)?.let { return it }
                val resolved=resolve(entry,size,seen)
                val final=cacheResolved(entry,size,resolved,requestRevision)
                AuthoritativeIconCache.markResolved(entry.uri, target, policy, discoveryRevision())
                return final
            }
        }
        if(connection==null)return null
        // Recorded link metadata is only a fallback until the connection is usable.
        val targetName=target.lastPathSegment?.takeIf {it.isNotBlank()} ?: name
        val metadata=ResourceMetadata(targetName,if(directory)"vnd.android.document/directory" else
            MimeRegistry.effective(targetName,mime),null,null,directory)
        val entry=ResourceEntry(ref,metadata,target)
        if(directory)return directoryTheme(entry,size,presentationUri ?: entry.uri)
        val identity=identityResolver.resolve(metadata.name,metadata.mimeType) {null}
        val record=registry.mime(identity.mimeType)
        val override = overrideBitmap(record.overrideIcon, identity.mimeType, size)
        if (override != null) return fallback(entry,size).copy(
            bitmap=override, source="mime_override", mimeType=identity.mimeType,
            authoritativeUri=target, sourceRevision="mime-override:${registry.revision}:${record.overrideIcon}")
        val specific = theme.resolveMimeSpecific(identity.mimeType,size,record.iconName,metadata.name)
        if (specific != null) return fallback(entry,size).copy(
            bitmap=specific, source="theme_mime", mimeType=identity.mimeType,
            authoritativeUri=target, sourceRevision="target-theme:${theme.revision()}")
        val category = theme.resolveMimeCategory(identity.mimeType,size)
        if (category != null) return fallback(entry,size).copy(
            bitmap=category, source="theme_category", mimeType=identity.mimeType,
            authoritativeUri=target, sourceRevision="target-theme:${theme.revision()}")
        return fallback(entry,size).copy(bitmap=FileTypeIcons.bitmap(metadata,size,identity.mimeType),
            source="generated_type",mimeType=identity.mimeType,authoritativeUri=target)
    }
    private fun playSystemIcon(info: ShortcutInfo, size: Int): Bitmap? {
        val system = info.infiniPlaySystem ?: return null
        val place = when (system) {
            "THREEDO" -> "3do"; "THREEDS" -> "3ds"; "JAGUAR" -> "atarijaguar"
            "LYNX" -> "atarilynx"; "GB" -> "gameboy"; "GBC" -> "gbc"; "GBA" -> "gba"
            "MEGADRIVE" -> "genesis"; "PSX" -> "ps1"; "DS" -> "dsi"
            "PCE" -> "pcengine"; "PCECD" -> "pcenginecd"; "FDS" -> "fds"
            "NGP" -> "ngp"; "NGPC" -> "ngpc"; "CHIP8", "SUPERCHIP", "XOCHIP" -> "console"
            else -> system.lowercase(java.util.Locale.ROOT)
        }
        return theme.resolveAppCategoryIcon(place, size) ?: theme.resolveAppCategoryIcon("console", size)
    }

    private fun link(entry: ResourceEntry,size: Int,seen: MutableSet<ResourceRef>): Icon {
        val info=shortcutInfo(entry) ?: return fallback(entry,size).copy(bitmap=LinkIcons.protocol("BROKEN",size),source="broken-link")
        val label=info.displayNameOverride?.takeIf { it.isNotBlank() } ?: entry.metadata.name.substringBeforeLast('.')
        val target=runCatching { Uri.parse(IconRegistry.normalizeUri(info.targetUri)) }.getOrNull()
            ?: return fallback(entry,size).copy(bitmap=LinkIcons.protocol("BROKEN",size),label=label,source="broken-link")
        val base=Icon(null,"🔗",label,info.targetIsDirectory)
        CustomIconStore.decodeBase64Bitmap(info.iconBase64)?.let { return base.copy(bitmap=it,source="link-override") }
        uriRule(info.targetUri,size)?.let { return base.copy(bitmap=it,source="uri-rule",
            authoritativeUri=target,sourceRevision=sourceRevision(target)) }
        playSystemIcon(info,size)?.let { return base.copy(bitmap=it,source="target-metadata") }
        applicationIcon(target,label,size)?.let { return it }
        browserLocation(target,label,size)?.let { return it.copy(label=label) }
        val scheme=target.scheme.orEmpty().lowercase()
        resolveTarget(target,label,info.targetIsDirectory,info.targetMimeType,size,seen,entry.uri)?.let {return it.copy(label=label)}
        if(scheme=="content") {
            val thumbnail=documentThumbnail(target,size)
            if(thumbnail!=null)return base.copy(bitmap=thumbnail,source="content-provider-thumbnail",
                authoritativeUri=target,sourceRevision=sourceRevision(target))
        }
        if(scheme in setOf("http","https")) {
            val favicon=WebLinkIcons.request(appContext,info.targetUri) { notifyChanged(entry.uri) }
            if(favicon!=null)return base.copy(bitmap=favicon,source="favicon")
            return base.copy(bitmap=theme.resolveSchemeIcon(scheme,size) ?: LinkIcons.protocol("WEB",size),
                source="scheme",authoritativeUri=target,sourceRevision=sourceRevision(target),pending=WebLinkIcons.pending(info.targetUri))
        }
        if(TermuxCommandLink.owns(target)) {
            val appUri = AppsUri.appUri("com.termux", "")
            applicationIcon(appUri,label,size)?.let { return it }
            return base.copy(bitmap=LinkIcons.protocol("SSH",size),source="scheme",
                authoritativeUri=appUri,sourceRevision="app:com.termux:${runtime.apps.getAppItem("com.termux")?.lastUpdateTime ?: 0L}")
        }
        if(scheme=="content") {
            val providerIcon=IconWork.bounded(lane="metadata:content") { val drawable=appContext.packageManager.resolveContentProvider(target.authority.orEmpty(),0)?.loadIcon(appContext.packageManager)
                drawable?.let { android.graphics.Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888).also { image -> it.setBounds(0,0,size,size);it.draw(android.graphics.Canvas(image)) } } }
            if(providerIcon!=null)return base.copy(bitmap=providerIcon,source="content-provider")
        }
        if(scheme in setOf("file","content"))return base.copy(bitmap=FileTypeIcons.bitmap(
            ResourceMetadata(target.lastPathSegment ?: "Document","application/octet-stream",null,null,false),size),source="provider-document-fallback")
        val protocol=if(ContainerUris.networkType(target)!=null)LinkIcons.networkProtocol(target,runtime.connections.list()) else scheme
        return base.copy(bitmap=theme.resolveSchemeIcon(scheme,size) ?: LinkIcons.protocol(protocol,size),
            source="scheme",authoritativeUri=target,sourceRevision=sourceRevision(target))
    }
    private fun resolveApkIcon(entry: ResourceEntry, size: Int): Bitmap? {
        if (runtime.local.owns(entry.uri)) {
            return runtime.apps.getApkFileIconBitmap(runtime.local.fileFor(entry.uri).absolutePath, size)
        }
        val cacheKey = "${entry.uri}:${entry.metadata.modifiedAtMillis}:${entry.metadata.sizeBytes}:$size"
        apkIcons.get(cacheKey)?.let { return it }
        if (failedApkIcons.get(cacheKey) == true) return null
        val maxApkStageBytes = 256L * 1024L * 1024L
        if ((entry.metadata.sizeBytes ?: 0L) > maxApkStageBytes) return null
        val stageDir = java.io.File(appContext.cacheDir, "apk_icon_stage").apply { mkdirs() }
        val tempFile = runCatching { java.io.File.createTempFile("apk_", ".apk", stageDir) }.getOrNull() ?: return null
        return try {
            val stream = (runtime.provider.openRead(entry.ref) as? ProviderResult.Success)?.value ?: return null
            stream.use { input ->
                tempFile.outputStream().use { output ->
                    io.github.gretchycat.infinistream.copy(input, output,
                        bufferSize = 16 * 1024, maxBytes = maxApkStageBytes)
                    output.flush()
                }
            }
            val bitmap = runtime.apps.getApkFileIconBitmap(tempFile.absolutePath, size)
            if (bitmap != null) {
                apkIcons.put(cacheKey, bitmap)
            } else {
                failedApkIcons.put(cacheKey, true)
            }
            bitmap
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun readShortcut(entry: ResourceEntry): ShortcutInfo? {
        peekShortcut(entry)?.let { return it }
        return runCatching {
        val stream = (runtime.provider.openRead(entry.ref) as? ProviderResult.Success)?.value ?: return null
        stream.use { input ->
            val bytes = io.github.gretchycat.infinistream.readBytes(input, 1024 * 1024)
            ShortcutInfo.fromJson(bytes.toString(Charsets.UTF_8))?.also { linkInfo.put(linkKey(entry), it) }
        }
        }.getOrNull()
    }
}
